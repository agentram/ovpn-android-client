package io.github.agentram.xraykeeper.tunnel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.agentram.xraykeeper.androidbridge.Androidbridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.time.TimeSource

internal data class WorkState(
    val working: Boolean = false,
    val preview: ImportPreview? = null,
    val issue: String? = null,
    val refreshed: Boolean = false,
    val recognizedQr: Boolean = false,
)

internal data class DiagnosticProgress(
    val running: Boolean = false,
    val outcome: DiagnosticOutcome? = null,
    val route: DiagnosticRoute? = null,
) {
    fun outcomeFor(current: DiagnosticRoute?) =
        outcome.takeIf { route === current || it == DiagnosticOutcome.RouteChanged }
}

/** The chosen apps on the phone and their user IDs, and whether the running VPN does not know about a change yet. */
internal data class AppChoice(val count: Int = 0, val uids: Set<Int> = emptySet(), val reconnect: Boolean = false)

internal enum class CollectStep { Idle, Checking, Recording, Building, Ready }

internal data class CollectState(
    val step: CollectStep = CollectStep.Idle,
    val secondsLeft: Int = 0,
    val report: String? = null,
    val end: CollectionEnd? = null,
) {
    val busy get() = step == CollectStep.Checking || step == CollectStep.Recording || step == CollectStep.Building
}

internal const val COLLECT_SECONDS = 60

internal class TunnelViewModel(application: Application) : AndroidViewModel(application) {
    private val store = application.profiles
    private val updater = (application as TunnelApp).subscriptionRefresh
    val library = store.state
    val tunnel = TunnelRuntime.state
    private val mutable = MutableStateFlow(WorkState())
    val work = mutable.asStateFlow()
    private val mutableDiagnostic = MutableStateFlow(DiagnosticProgress())
    val diagnostic = mutableDiagnostic.asStateFlow()
    val diagnosticRoute = TunnelRuntime.diagnosticRoute
    private val mutableTrafficTrace = MutableStateFlow(TrafficTraceState.Idle)
    val trafficTrace = mutableTrafficTrace.asStateFlow()
    private val traceStopRequested = MutableStateFlow(false)
    private val mutableCollect = MutableStateFlow(CollectState())
    val collect = mutableCollect.asStateFlow()
    private val collectFinish = MutableStateFlow(false)

    private val vpnUse = tunnel.map { it.use }.stateIn(viewModelScope, SharingStarted.Eagerly, tunnel.value.use)
    private val search = ConnectionSearch(viewModelScope, vpnUse, ::carrier) { profile, carrier -> checkProfile(carrier, profile) }
    val best = search.state
    private val offers = LinkOffers(viewModelScope, mutable)
    val offer = offers.state

    private val direct = application.directApps
    private val mutableApps = MutableStateFlow<List<InstalledApp>?>(null)
    /** Every app that can go around the VPN; null until the list has been read. */
    val apps = mutableApps.asStateFlow()
    private val appsSeen = MutableStateFlow(0)
    val appChoice = combine(direct.chosen, TunnelRuntime.directApps, appsSeen) { chosen, applied, _ ->
        val installed = direct.installedUids()
        AppChoice(installed.size, installed.values.toSet(), needsReconnect(applied, chosen, installed))
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.Eagerly, AppChoice())

    /** Apps can be installed or removed while this one is in the background. */
    fun checkApps() { appsSeen.value++ }

    fun loadApps() {
        viewModelScope.launch { mutableApps.value = withContext(Dispatchers.IO) {
            launcherApps(getApplication()).inOrder(direct.chosen.value)
        } }
    }

    fun chooseApp(app: InstalledApp, withoutVpn: Boolean) = direct.choose(app, apps.value.orEmpty(), withoutVpn)

    /** Checks the connections in use. A VPN that is on keeps running; if it or the network changes, the check ends. */
    fun findBest() = search.start(library.value?.alternatives.orEmpty())

    fun stopSearch() = search.stop()

    private fun carrier(): Carrier? {
        if (tunnel.value.profileId != null) return TunnelRuntime.carrier
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        return cm.activeNetwork?.let { network -> Carrier(network) { true } }
    }

    fun finishCollecting() { collectFinish.value = true }

    /**
     * One flow for support: check the connection, record new connections while
     * the user opens the failing sites, then build one redacted report.
     */
    fun collectReport(seconds: Int = COLLECT_SECONDS) {
        if (collect.value.busy) return
        collectFinish.value = false
        viewModelScope.launch {
            mutableCollect.value = CollectState(CollectStep.Checking)
            val state = tunnel.value
            val route = diagnosticRoute.value
            val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
            val diagnostic = diagnoseRoute(cm, diagnosticRoute, route, state)
            TunnelRuntime.reports.recordDiagnostic(state.profileId, diagnostic)
            mutableDiagnostic.value = DiagnosticProgress(outcome = diagnostic.outcome, route = route)
            val vpn = route?.let { vpnNetwork(cm, it.interfaceName) }
            val checks = if (vpn != null) checkTargets({ vpnHttpBuilder(vpn) }, CheckPath.Vpn, SystemClock::elapsedRealtime)
                else checkTargets({ OkHttpClient.Builder() }, CheckPath.Direct, SystemClock::elapsedRealtime)
            var end = if (route == null) CollectionEnd.NotConnected else CollectionEnd.Unavailable
            var recordedMs: Long? = null
            var sites: String? = null
            if (route != null && diagnosticRoute.value === route) {
                val started = TimeSource.Monotonic.markNow()
                if (!Androidbridge.startSiteTrace()) {
                    Androidbridge.finishSiteTrace()
                    Androidbridge.startSiteTrace()
                }
                if (trafficTrace.value != TrafficTraceState.Recording) recordTraffic()
                end = recordFor(seconds, route)
                sites = Androidbridge.finishSiteTrace()
                stopTraffic()
                withTimeoutOrNull(3000) { trafficTrace.first { it != TrafficTraceState.Recording } }
                recordedMs = started.elapsedNow().inWholeMilliseconds
            }
            mutableCollect.value = CollectState(CollectStep.Building)
            val collection = collectionJson(end, recordedMs)
            val report = withContext(Dispatchers.IO) { buildReport(collection, checks, sites) }
            mutableCollect.value = CollectState(CollectStep.Ready, report = report, end = end)
        }
    }

    private suspend fun recordFor(seconds: Int, route: DiagnosticRoute): CollectionEnd {
        for (left in seconds downTo 1) {
            mutableCollect.value = CollectState(CollectStep.Recording, secondsLeft = left)
            val stop = withTimeoutOrNull(1000) {
                diagnosticRoute.combine(collectFinish) { current, finish ->
                    when {
                        current !== route -> CollectionEnd.RouteChanged
                        finish -> CollectionEnd.Manual
                        else -> null
                    }
                }.first { it != null }
            }
            if (stop != null) return stop
        }
        return CollectionEnd.Timer
    }

    /** Builds a report from what is already known, without a new check or recording. */
    fun shareNow(share: (String) -> Unit) {
        if (collect.value.busy) return
        // Always a fresh snapshot: a report collected earlier may describe another state.
        viewModelScope.launch {
            val report = withContext(Dispatchers.IO) {
                buildReport(collectionJson(CollectionEnd.SharedNow, null), emptyList(), null)
            }
            share(report)
        }
    }

    fun resetCollection() {
        if (!collect.value.busy) mutableCollect.value = CollectState()
    }

    private fun buildReport(collection: JSONObject, checks: List<TargetCheck>, sites: String?): String {
        val app = getApplication<Application>()
        val library = store.state.value
        val state = tunnel.value
        val ipv4Only = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean(IPV4_ONLY_SETTING, BuildConfig.DEFAULT_IPV4_ONLY)
        val engine = Androidbridge.coreVersion()
        val parts = ReportParts(
            createdAt = Instant.now(),
            app = appSnapshot(app, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, BuildConfig.CORE_COMMIT, engine),
            device = deviceSnapshot(app),
            network = networkSnapshot(app, ipv4Only, state.vpnInterface),
            profiles = profilesJson(library, TunnelRuntime.importRejected, Androidbridge::describeLink),
            subscriptions = subscriptionsJson(library, System.currentTimeMillis()),
            tunnel = tunnelJson(state, TunnelRuntime.reports, TunnelRuntime.directApps.value?.size),
            connection = JSONObject(connectionReportJson(BuildConfig.VERSION_NAME, engine, Build.VERSION.SDK_INT,
                BuildConfig.VERSION_CODE, TunnelRuntime.reports, library?.subscriptions.orEmpty(), work.value.issue)),
            engine = runCatching { JSONObject(Androidbridge.engineDiagnostics()) }.getOrNull(),
            checks = JSONArray(checks.map(::targetCheckJson)),
            sites = sites?.takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it) }.getOrNull() },
            collection = collection,
        )
        return diagnosticReport(parts, ReportRedactor.forLibrary(library))
    }

    fun stopTraffic() {
        if (mutableTrafficTrace.value == TrafficTraceState.Recording) traceStopRequested.value = true
    }

    fun recordTraffic() {
        if (mutableTrafficTrace.value == TrafficTraceState.Recording) return
        val route = diagnosticRoute.value
        val startedAt = Instant.now()
        val elapsed = TimeSource.Monotonic.markNow()
        val network = tunnel.value.network
        if (route == null || !Androidbridge.startTrafficTrace()) {
            mutableTrafficTrace.value = TrafficTraceState.Unavailable
            return
        }
        traceStopRequested.value = false
        mutableTrafficTrace.value = TrafficTraceState.Recording
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            collectTrafficTrace(diagnosticRoute, route, traceStopRequested, Androidbridge::finishTrafficTrace, { end, summary ->
                TunnelRuntime.reports.trafficTrace = TrafficTraceReport(
                    startedAt, route.engineRun, end, summary, route.attempt,
                    elapsed.elapsedNow().inWholeMilliseconds, network, route.endpointFamily,
                )
                mutableTrafficTrace.value = TrafficTraceState.Ready
            })
        }
    }

    fun runDiagnostic() {
        if (mutableDiagnostic.value.running) return
        val state = tunnel.value
        val route = diagnosticRoute.value
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        mutableDiagnostic.value = DiagnosticProgress(running = true)
        viewModelScope.launch {
            val result = diagnoseRoute(cm, diagnosticRoute, route, state)
            TunnelRuntime.reports.recordDiagnostic(state.profileId, result)
            mutableDiagnostic.value = DiagnosticProgress(outcome = result.outcome, route = route)
        }
    }

    init {
        load()
        viewModelScope.launch { offers.follow(openedLinks) }
    }

    fun load() = operate("storage_failed") { store.load(); updater.schedule(); WorkState() }

    fun refreshSubscriptionsOnOpen() {
        viewModelScope.launch(Dispatchers.IO) {
            try { updater.refreshDue() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Manual refresh can report the error. */ }
        }
    }

    fun preview(input: String, fromQr: Boolean = false) = operate("invalid_import") {
        val raw = input.trim()
        if (raw.startsWith("OT1:")) {
            activate(raw)
            return@operate WorkState(recognizedQr = fromQr)
        }
        val url = if (raw.startsWith("https:", ignoreCase = true)) {
            subscriptionUrl(raw) ?: throw TunnelIssue("invalid_url")
        } else {
            if (raw.startsWith("http:", ignoreCase = true)) throw TunnelIssue("invalid_url")
            null
        }
        val download = url?.let { client().download(it) }
        val data = if (download == null) raw else download.text ?: throw emptyDownload(download)
        val preview = decodePreview(Androidbridge.inspect(data), url?.toString())
        TunnelRuntime.importRejected = preview.rejected
        WorkState(preview = preview.copy(download = download))
    }

    fun answerOffer(add: Boolean) {
        if (add && work.value.working) return
        val url = offers.take()
        if (add && url != null) preview(url.toString())
    }

    fun retrySetup() = operate("storage_failed") {
        val pending = store.load().pending ?: return@operate WorkState()
        activate(pending.code)
        WorkState()
    }

    private suspend fun activate(code: String) {
        val invite = inviteCode(code) ?: throw TunnelIssue("invalid_code")
        // Persist the request secret before exchange, so retries reuse the same receipt.
        val pending = store.update {
            if (it.pending?.code == code) it else it.copy(pending = PendingActivation(code, newSession()))
        }.pending ?: error("missing activation")
        val client = client()
        try {
            client.activate(invite, pending.session)
        } catch (e: TunnelIssue) {
            if (e.code == "code_unavailable") store.update { it.copy(pending = null) }
            throw e
        }
        val url = invite.deviceUrl(pending.session)
        val download = client.download(url)
        val text = download.text ?: throw emptyDownload(download)
        val preview = decodePreview(Androidbridge.inspect(text), url.toString()).copy(download = download)
        TunnelRuntime.importRejected = preview.rejected
        store.update { it.import(preview).copy(pending = null) }
        updater.schedule()
    }

    fun save() {
        val preview = work.value.preview ?: return
        operate("storage_failed") {
            store.update { it.import(preview) }
            updater.schedule()
            WorkState()
        }
    }

    fun refresh(source: Subscription) = operate("storage_failed") {
        updater.refresh(source)
        WorkState(refreshed = true)
    }

    private suspend fun client(): SubscriptionClient = updater.client()

    fun select(id: String) = operate("storage_failed") {
        store.update { library ->
            if (library.profiles.none { it.id == id }) throw TunnelIssue("profile_changed")
            library.copy(selected = id)
        }
        WorkState()
    }

    fun removeProfile(id: String) = operate("storage_failed") {
        store.update { it.removeProfile(id) }
        WorkState()
    }

    fun removeSubscription(id: String) = operate("storage_failed") {
        store.update { it.removeSubscription(id) }
        updater.schedule()
        WorkState()
    }

    fun dismiss() {
        if (!work.value.working) mutable.value = WorkState()
    }

    fun consumeQrNotice() {
        if (work.value.recognizedQr) mutable.value = work.value.copy(recognizedQr = false)
    }

    fun showIssue(code: String) { mutable.value = WorkState(issue = code) }

    private fun operate(fallback: String, block: suspend () -> WorkState) {
        if (work.value.working) return
        mutable.value = WorkState(working = true)
        viewModelScope.launch {
            mutable.value = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TunnelIssue) {
                WorkState(issue = e.code)
            } catch (_: Exception) {
                WorkState(issue = fallback)
            }
        }
    }
}

/** Why a subscription answered without profiles, as the user should hear it. */
internal fun emptyDownload(download: SubscriptionDownload) = TunnelIssue(when (download.access?.state) {
    ACCESS_EXPIRED -> "access_expired"
    ACCESS_QUOTA -> "access_quota"
    else -> "no_compatible"
})
