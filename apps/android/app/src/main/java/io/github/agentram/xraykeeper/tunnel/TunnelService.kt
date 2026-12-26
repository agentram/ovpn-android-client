package io.github.agentram.xraykeeper.tunnel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import io.github.agentram.xraykeeper.androidbridge.Androidbridge
import io.github.agentram.xraykeeper.androidbridge.SocketProtector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

internal const val IPV4_ONLY_SETTING = "ipv4_only"

internal enum class Phase { Idle, Connecting, Verifying, Connected, Unverified, Reconnecting, Switching, Disconnecting, Error }

internal data class TunnelState(
    val phase: Phase = Phase.Idle,
    val profileId: String? = null,
    val issue: String? = null,
    val checkPassed: Boolean? = null,
    val checkedAt: Long? = null,
    val checkedProfile: String? = null,
    val vpnInterface: String = "",
    val transport: ReportTransport = ReportTransport.Unknown,
    val network: ConnectionNetwork = ConnectionNetwork.Unknown,
)

internal object TunnelRuntime {
    const val CHECK_INTERVAL = ConnectionPolicy.CHECK_INTERVAL_MS
    private val mutable = MutableStateFlow(TunnelState())
    val state = mutable.asStateFlow()
    val reports = ConnectionHistory()
    private val mutableRoute = MutableStateFlow<DiagnosticRoute?>(null)
    val diagnosticRoute = mutableRoute.asStateFlow()
    private val mutableDirectApps = MutableStateFlow<Map<String, Int>?>(null)
    /** The apps that the running VPN leaves out, with their user IDs; null without a VPN. */
    val directApps = mutableDirectApps.asStateFlow()
    private var engineRun = 0
    // Read by the report on another thread; written by the service and import flows.
    @Volatile var alwaysOn: Boolean? = null
    @Volatile var lockdown: Boolean? = null
    /** Where a check of other profiles goes while the VPN is on; null without a VPN or a network. */
    @Volatile var carrier: Carrier? = null
    @Volatile var importRejected: List<RejectedProfile> = emptyList()

    fun nextEngineRun(): Int = ++engineRun

    fun setDirectApps(apps: Map<String, Int>?) { mutableDirectApps.value = apps }

    fun setDiagnosticRoute(route: DiagnosticRoute?) { mutableRoute.value = route }

    fun publish(state: TunnelState) {
        val profileId = state.profileId ?: mutable.value.profileId
        mutable.value = state
        reports.record(profileId, reportEvent(state, state.issue))
    }

    fun record(issue: String? = null, detail: ReportDetail? = null) {
        val current = mutable.value
        reports.record(current.profileId, reportEvent(current, issue, detail))
    }

    fun recordProbes(detail: ReportDetail, probes: List<ProbeResult>) {
        val current = mutable.value
        reports.record(current.profileId, *probes.map {
            reportEvent(current, detail = detail.copy(probe = it))
        }.toTypedArray())
    }

    private fun reportEvent(state: TunnelState, issue: String? = null, detail: ReportDetail? = null) =
        ReportEvent(Instant.now(), state.phase, state.network, state.transport, issue, detail)
}

class TunnelService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val cm by lazy { getSystemService(ConnectivityManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val networks = mutableMapOf<Network, NetworkCapabilities>()
    private var selectedNetwork: Network? = null
    private var active: Profile? = null
    private var tun: ParcelFileDescriptor? = null
    private var interfaceName = ""
    private var worker: Job? = null
    private val nativeLock = Any()
    private var destroyed = false
    private var observing = false
    private var foreground = false
    private var lastStartId = 0
    // The profile whose check last passed in this session; null until a connect works.
    private var verifiedProfile: String? = null

    private enum class Mode(val phase: Phase) {
        Connect(Phase.Connecting), Switch(Phase.Switching), Reconnect(Phase.Reconnecting)
    }

    private sealed interface Command {
        data class Start(val id: String) : Command
        /** [from] is the worker that gave up; a later worker ignores it. */
        data class Stop(val issue: String? = null, val from: Job? = null) : Command
        data class Capabilities(val network: Network, val caps: NetworkCapabilities?) : Command
        data object LibraryChanged : Command
        data object Retry : Command
        data object Reconfigure : Command
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            commands.trySend(Command.Capabilities(network, caps))
        }

        override fun onLost(network: Network) { commands.trySend(Command.Capabilities(network, null)) }
    }

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            profiles.state.collect { commands.trySend(Command.LibraryChanged) }
        }
        scope.launch {
            for (command in commands) {
                try {
                    when (command) {
                        is Command.Start -> connect(command.id)
                        is Command.Stop -> if (command.from == null || command.from === worker) disconnect(command.issue)
                        is Command.Capabilities -> networkChanged(command)
                        Command.LibraryChanged -> libraryChanged()
                        Command.Retry -> if (active != null) restart(RestartReason.ManualRetry)
                        Command.Reconfigure -> reconfigure()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TunnelIssue) {
                    disconnect(e.code)
                } catch (_: Exception) {
                    disconnect("service_failed")
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            START -> {
                if (!foreground) {
                    try {
                        notifications.createNotificationChannel(
                            NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
                        )
                        ServiceCompat.startForeground(
                            this, NOTIFICATION_ID, notification(R.string.connecting),
                            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED else 0,
                        )
                        foreground = true
                    } catch (_: Exception) {
                        TunnelRuntime.publish(TunnelState(Phase.Error, issue = "foreground_failed"))
                        stopSelfResult(startId)
                        return START_NOT_STICKY
                    }
                }
                val id = intent.getStringExtra(PROFILE)
                commands.trySend(if (id == null) Command.Stop("invalid_profile") else Command.Start(id))
            }
            STOP -> commands.trySend(Command.Stop())
            RETRY -> commands.trySend(Command.Retry)
            RECONFIGURE -> if (foreground) commands.trySend(Command.Reconfigure) else stopSelfResult(startId)
            else -> stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun connect(id: String) {
        if (active != null) return
        val profile = withContext(Dispatchers.IO) {
            val library = profiles.load()
            library.profiles.firstOrNull { it.id == id }
        }
            ?: throw TunnelIssue("profile_changed")
        if (prepare(this) != null) throw TunnelIssue("permission_denied")
        active = profile
        verifiedProfile = null
        status(Phase.Connecting)
        tun = establishTun()
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
            networkCallback,
        )
        observing = true
        restart()
    }

    /** Builds the VPN interface for the current IP mode; replaces an existing one. */
    private fun establishTun(): ParcelFileDescriptor {
        // The person can change both in the settings of Android while the VPN is on.
        TunnelRuntime.alwaysOn = isAlwaysOn
        TunnelRuntime.lockdown = isLockdownEnabled
        val ipv4Only = getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean(IPV4_ONLY_SETTING, BuildConfig.DEFAULT_IPV4_ONLY)
        val builder = Builder().setSession(getString(R.string.app_name))
            .setMtu(1280)
            .addAddress("198.18.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
            .setMetered(false)
        // Android blocks an unconfigured address family. Do not allow IPv6
        // to fall through to the underlying network in compatibility mode.
        if (!ipv4Only) {
            builder.addAddress("fd6d:9b2a:4f00::1", 126).addRoute("::", 0)
        }
        val direct = excluded(directApps.installedUids()) { name ->
            try {
                builder.addDisallowedApplication(name)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
        val device = builder.establish() ?: run {
            TunnelRuntime.record("tun_failed", ReportDetail(ReportStage.Tun))
            throw TunnelIssue("tun_failed")
        }
        val name = Androidbridge.interfaceName(device.fd)
        if (name.isEmpty()) {
            runCatching { device.close() }
            TunnelRuntime.record("tun_failed", ReportDetail(ReportStage.Tun))
            throw TunnelIssue("tun_failed")
        }
        interfaceName = name
        TunnelRuntime.setDirectApps(direct)
        TunnelRuntime.record(detail = ReportDetail(ReportStage.Tun))
        return device
    }

    /** Applies a changed IP mode or list of apps to a running VPN. */
    private suspend fun reconfigure() {
        if (active == null) return
        stopEngine()
        val previous = tun
        tun = establishTun()
        runCatching { previous?.close() }
        restart(RestartReason.SettingsChanged)
    }

    private suspend fun libraryChanged() {
        val running = active ?: return
        val library = profiles.state.value ?: return
        // A withdrawn access cannot work: turn the VPN off with the reason instead of holding the route.
        withdrawnIssue(library, running.id)?.let { disconnect(it); return }
        if (library.profiles.none { it.id == running.id && it.connectionLink == running.connectionLink }) {
            val replacement = library.active
            if (replacement == null) {
                disconnect("profile_changed")
                return
            }
            // A refresh removed or changed the running profile: continue with the selected one.
            active = replacement
            restart(RestartReason.ProfileChanged)
            return
        }
        val selected = library.active ?: return
        if (selected.id == running.id) return
        active = selected
        restart(RestartReason.ProfileChanged)
    }

    private suspend fun networkChanged(change: Command.Capabilities) {
        if (active == null) return
        if (change.caps == null) networks.remove(change.network) else networks[change.network] = change.caps
        val best = networks.entries.maxWithOrNull(
            compareBy<Map.Entry<Network, NetworkCapabilities>> {
                it.value.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }.thenBy {
                it.value.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    it.value.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            }.thenBy { it.key == selectedNetwork },
        )?.key
        val previous = selectedNetwork
        if (best == previous) return
        val previousNetwork = TunnelRuntime.state.value.network
        selectedNetwork = best
        TunnelRuntime.carrier = best?.let { Carrier(it, ::protect) }
        val reason = when {
            previous == null -> RestartReason.NetworkSelected
            previous !in networks -> RestartReason.NetworkLost
            else -> RestartReason.NetworkChanged
        }
        restart(reason, previousNetwork)
    }

    /**
     * Starts the engine again for the active profile. Until a check has passed
     * every restart is part of the first connect; a profile other than the one
     * that last worked is a switch; the same profile is a reconnect.
     */
    private suspend fun restart(reason: RestartReason? = null, previousNetwork: ConnectionNetwork? = null) {
        val mode = when (verifiedProfile) {
            null -> Mode.Connect
            active?.id -> Mode.Reconnect
            else -> Mode.Switch
        }
        if (reason != null) {
            TunnelRuntime.record(detail = ReportDetail(ReportStage.Restart,
                restartReason = reason, previousNetwork = previousNetwork))
        }
        stopEngine()
        val profile = active ?: return
        val fd = tun?.fd ?: return
        val network = selectedNetwork
        if (network == null) {
            // Wait for a network: the connect budget starts once there is one.
            setUnderlyingNetworks(emptyArray())
            status(mode.phase, "network_missing")
            return
        }
        status(mode.phase)
        worker = scope.launch {
            val job = coroutineContext[Job]
            var current = mode
            try {
                if (!setUnderlyingNetworks(arrayOf(network))) {
                    fail(mode, "socket_protection", job)
                    if (mode == Mode.Reconnect) retryLater()
                    return@launch
                }
                runTunnel(profile, fd, network, mode) { current = it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                stopNative()
                fail(current, "service_failed", job)
                if (current == Mode.Reconnect) retryLater()
            }
        }
    }

    /** A VPN that already worked keeps its route and tries again later. */
    private suspend fun retryLater() {
        delay(ConnectionPolicy.CHECK_INTERVAL_MS)
        commands.trySend(Command.Retry)
    }

    /**
     * Ends a connect that did not work. A new connect or switch turns the VPN
     * off so the regular internet works again; a VPN that was already working
     * stays on and keeps trying quietly while the problem is shown.
     */
    private fun fail(mode: Mode, issue: String, from: Job?) {
        if (mode == Mode.Reconnect && !ConnectionPolicy.permanent(issue)) {
            status(Phase.Unverified, issue, checked = false)
        } else {
            commands.trySend(Command.Stop(issue, from))
        }
    }

    private suspend fun runTunnel(profile: Profile, fd: Int, network: Network, mode: Mode, track: (Mode) -> Unit) {
        val blocked = AtomicBoolean(false)
        val carrier = Carrier(network, ::protect)
        val protector = SocketProtector { socket -> carrier.protect(socket).also { if (!it) blocked.set(true) } }
        var current = mode
        var quiet = false
        while (true) {
            track(current)
            if (!quiet) status(current.phase)
            val result = attempts(profile, fd, network, protector, blocked, current, quiet)
            val route = result.route
            if (route != null) {
                verifiedProfile = profile.id
                monitor(route)
                // Two checks in a row failed: reconnect once before showing a problem.
                stopNative()
                TunnelRuntime.record("probe_failed", ReportDetail(ReportStage.Restart, restartReason = RestartReason.CheckFailed))
                current = Mode.Reconnect
                quiet = false
                continue
            }
            if (current != Mode.Reconnect || ConnectionPolicy.permanent(result.issue)) {
                fail(current, result.issue, currentCoroutineContext()[Job])
                return
            }
            status(Phase.Unverified, result.issue, checked = false)
            quiet = true
            delay(ConnectionPolicy.CHECK_INTERVAL_MS)
        }
    }

    private class Outcome(val route: DiagnosticRoute?, val issue: String)

    /** Tries the profile until a check passes or the connect budget is spent. */
    private suspend fun attempts(
        profile: Profile, fd: Int, network: Network, protector: SocketProtector, blocked: AtomicBoolean,
        mode: Mode, quiet: Boolean,
    ): Outcome {
        val started = SystemClock.elapsedRealtime()
        var issue = "connect_timeout"
        var index = 0
        while (true) {
            val elapsed = SystemClock.elapsedRealtime() - started
            val pause = ConnectionPolicy.pauseBefore(index, elapsed, issue) ?: return Outcome(null, issue)
            delay(pause)
            val number = ++index
            val stage = StageTracker("endpoint_dns")
            val left = ConnectionPolicy.remaining(SystemClock.elapsedRealtime() - started)
            val outcome = withTimeoutOrNull(left) {
                attempt(profile, fd, network, protector, blocked, number, mode, quiet, stage)
            }
            if (outcome?.route != null) return outcome
            stopNative()
            issue = outcome?.issue ?: if (stage.code == "probe") {
                classifyProbe(blocked.get())
            } else {
                stage.code
            }
            if (outcome == null) {
                TunnelRuntime.record(issue, ReportDetail(ReportStage.Engine, number,
                    durationMs = SystemClock.elapsedRealtime() - started))
                return Outcome(null, issue)
            }
        }
    }

    private class StageTracker(@Volatile var code: String)

    private suspend fun attempt(
        profile: Profile, fd: Int, network: Network, protector: SocketProtector, blocked: AtomicBoolean,
        number: Int, mode: Mode, quiet: Boolean, stage: StageTracker,
    ): Outcome {
        stage.code = "endpoint_dns"
        val dnsStarted = SystemClock.elapsedRealtime()
        val endpoints = resolveEndpoint(network, profile.host)
        val dnsDuration = SystemClock.elapsedRealtime() - dnsStarted
        if (endpoints.isEmpty()) {
            TunnelRuntime.record("endpoint_dns", ReportDetail(ReportStage.EndpointDns, number, durationMs = dnsDuration))
            return Outcome(null, "endpoint_dns")
        }
        val endpoint = endpoints[(number - 1) % endpoints.size]
        val family = if (':' in endpoint) ReportIp.IPv6 else ReportIp.IPv4
        TunnelRuntime.record(detail = ReportDetail(ReportStage.EndpointDns, number, family, durationMs = dnsDuration))
        stage.code = "engine_start"
        val engineRun = TunnelRuntime.nextEngineRun()
        blocked.set(false)
        val engineStarted = SystemClock.elapsedRealtime()
        val engineIssue = withContext(Dispatchers.IO) {
            synchronized(nativeLock) {
                if (destroyed) "service_failed" else Androidbridge.start(profile.link, endpoint, fd, protector)
            }
        }.ifEmpty { null }
        TunnelRuntime.record(engineIssue, ReportDetail(ReportStage.Engine, number, family, engineRun = engineRun,
            durationMs = SystemClock.elapsedRealtime() - engineStarted))
        if (engineIssue != null) return Outcome(null, engineIssue)
        stage.code = "probe"
        val route = DiagnosticRoute(interfaceName, number, engineRun, family)
        TunnelRuntime.setDiagnosticRoute(route)
        if (!quiet && mode == Mode.Connect) status(Phase.Verifying)
        return when (val failed = verify(route, 1)) {
            null -> Outcome(route, "")
            "probe" -> Outcome(null, classifyProbe(blocked.get()))
            else -> Outcome(null, failed)
        }
    }

    private suspend fun classifyProbe(blocked: Boolean) =
        withContext(Dispatchers.Default) { probeFailure(Androidbridge.engineDiagnostics(), blocked) }

    /** Checks the connection while it works; returns once two checks in a row have failed. */
    private suspend fun monitor(route: DiagnosticRoute) {
        var check = 2
        status(Phase.Connected, null, checked = true)
        while (true) {
            delay(ConnectionPolicy.CHECK_INTERVAL_MS)
            if (verify(route, check++.coerceAtMost(9999)) == null) {
                status(Phase.Connected, null, checked = true)
                continue
            }
            delay(ConnectionPolicy.RECHECK_DELAY_MS)
            if (verify(route, check++.coerceAtMost(9999)) == null) {
                status(Phase.Connected, null, checked = true)
                continue
            }
            return
        }
    }

    /**
     * Checks HTTPS through the VPN. Returns null when it works, "probe" when the
     * probes ran and failed, or the code of what stopped them from running.
     */
    private suspend fun verify(route: DiagnosticRoute, check: Int): String? {
        val detail = ReportDetail(ReportStage.Https, route.attempt, route.endpointFamily, check, engineRun = route.engineRun)
        if (Androidbridge.status() != "running") {
            TunnelRuntime.record("engine_start", detail)
            return "engine_start"
        }
        val network = vpnNetwork(cm, interfaceName)
        if (network == null) {
            TunnelRuntime.record("network_missing", detail)
            return "service_failed"
        }
        val probes = checkTunnel(network)
        TunnelRuntime.recordProbes(detail, probes)
        return if (probes.any { it.outcome == ProbeOutcome.Passed }) null else "probe"
    }

    private suspend fun stopEngine() {
        TunnelRuntime.setDiagnosticRoute(null)
        worker?.cancelAndJoin()
        worker = null
        stopNative()
    }

    private suspend fun stopNative() {
        TunnelRuntime.setDiagnosticRoute(null)
        withContext(Dispatchers.IO) { Androidbridge.stop() }
    }

    private suspend fun disconnect(issue: String?) {
        if (active != null && issue == null) status(Phase.Disconnecting)
        stopEngine()
        verifiedProfile = null
        releaseTun()
        TunnelRuntime.publish(TunnelRuntime.state.value.copy(
            phase = if (issue == null) Phase.Idle else Phase.Error, profileId = null, issue = issue, vpnInterface = "",
        ))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelfResult(lastStartId)
    }

    private fun releaseTun() {
        if (observing) {
            cm.unregisterNetworkCallback(networkCallback)
            observing = false
        }
        runCatching { tun?.close() }
        tun = null
        active = null
        TunnelRuntime.setDirectApps(null)
        networks.clear()
        selectedNetwork = null
        TunnelRuntime.carrier = null
    }

    private fun status(phase: Phase, issue: String? = null, checked: Boolean? = null) {
        val before = TunnelRuntime.state.value
        TunnelRuntime.publish(
            TunnelState(
                phase, active?.id, issue,
                checked ?: before.checkPassed,
                if (checked == null) before.checkedAt else SystemClock.elapsedRealtime(),
                if (checked == null) before.checkedProfile else active?.id,
                interfaceName,
                reportTransport(active?.transport, active?.link),
                connectionNetwork(),
            ),
        )
        if (foreground) notifications.notify(NOTIFICATION_ID, notification(phase.label))
    }

    private fun connectionNetwork(): ConnectionNetwork {
        val caps = networks[selectedNetwork] ?: return ConnectionNetwork.Unknown
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> ConnectionNetwork.Wifi
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> ConnectionNetwork.Mobile
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> ConnectionNetwork.Wired
            else -> ConnectionNetwork.Unknown
        }
    }

    private fun notification(label: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TunnelService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(getString(R.string.app_name)).setContentText(getString(label))
            .setContentIntent(open).setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true)
        // Whoever holds a locked phone must not turn the protection off. Before Android 12 a button cannot
        // ask to unlock the phone, so there a tap on the notification opens the app instead.
        if (Build.VERSION.SDK_INT >= 31) builder.addAction(Notification.Action.Builder(null, getString(R.string.disconnect), stop)
            .setAuthenticationRequired(true).build())
        return builder.build()
    }

    override fun onRevoke() { commands.trySend(Command.Stop("permission_revoked")) }

    override fun onDestroy() {
        TunnelRuntime.setDiagnosticRoute(null)
        scope.cancel()
        commands.close()
        // Native start/stop are serialized by the bridge. Close the TUN only
        // after the native duplicate and its packet stack have been stopped.
        synchronized(nativeLock) {
            destroyed = true
            Androidbridge.stop()
            releaseTun()
        }
        val state = TunnelRuntime.state.value
        if (state.profileId != null) TunnelRuntime.publish(state.copy(phase = Phase.Idle, profileId = null, issue = null, vpnInterface = ""))
        super.onDestroy()
    }

    companion object {
        private const val START = "start"
        private const val STOP = "stop"
        private const val RETRY = "retry"
        private const val RECONFIGURE = "reconfigure"
        private const val PROFILE = "profile"
        private const val CHANNEL = "xraykeeper_tunnel"
        private const val NOTIFICATION_ID = 1

        internal fun start(context: Context, id: String) {
            context.startForegroundService(Intent(context, TunnelService::class.java).setAction(START).putExtra(PROFILE, id))
        }

        internal fun stop(context: Context) {
            context.startService(Intent(context, TunnelService::class.java).setAction(STOP))
        }

        internal fun retry(context: Context) {
            context.startService(Intent(context, TunnelService::class.java).setAction(RETRY))
        }

        /** Applies changed connection settings when the VPN is on. */
        internal fun reconfigure(context: Context) {
            if (TunnelRuntime.state.value.profileId == null) return
            context.startService(Intent(context, TunnelService::class.java).setAction(RECONFIGURE))
        }
    }
}
