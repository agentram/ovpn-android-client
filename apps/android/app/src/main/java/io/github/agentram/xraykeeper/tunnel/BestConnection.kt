package io.github.agentram.xraykeeper.tunnel

import android.os.SystemClock
import io.github.agentram.xraykeeper.androidbridge.Androidbridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** One connection, whatever happens with it, takes at most this long. */
internal const val PROFILE_CHECK_MS = 10_000L

internal enum class Speed { Fast, Normal, Slow }

internal sealed interface CheckState {
    data object Waiting : CheckState
    data object Checking : CheckState
    data class Works(val delayMs: Long) : CheckState {
        val speed get() = when {
            delayMs < 300 -> Speed.Fast
            delayMs < 800 -> Speed.Normal
            else -> Speed.Slow
        }
    }
    data object Failed : CheckState
    /** Unencrypted: a check would show the access key to the network, so the app never runs it. */
    data object NotChecked : CheckState
}

/** [number] is the place in the list of the provider: people see "Connection 2", not a protocol. */
internal data class CheckRow(val number: Int, val profile: Profile, val state: CheckState = CheckState.Waiting)

/**
 * The result of "Find the best connection". It only informs: the user picks a row.
 * [rows] are the encrypted connections, [plain] the others.
 */
internal data class BestConnection(
    val rows: List<CheckRow>,
    val plain: List<CheckRow> = emptyList(),
    val running: Boolean = true,
    /** The network or the VPN changed during the check, so it says nothing about the rest. */
    val interrupted: Boolean = false,
) {
    /** Unencrypted connections to offer: only after every encrypted one was checked and none works. */
    val lastResort: List<CheckRow>
        get() = if (!running && !interrupted && rows.all { it.state == CheckState.Failed }) plain else emptyList()

    val done get() = rows.count { it.state is CheckState.Works || it.state == CheckState.Failed }
    val best: CheckRow? get() = if (running) null else rows.firstOrNull { it.state is CheckState.Works }

    fun with(id: String, state: CheckState) = copy(rows = rows.map { if (it.profile.id == id) it.copy(state = state) else it })

    /** Working rows go first, the fastest on top. Rows that were not reached stay before the failed ones. */
    fun finished() = copy(rows = rows.sortedWith(compareBy<CheckRow> {
        when (it.state) {
            is CheckState.Works -> 0
            CheckState.Failed -> 2
            else -> 1
        }
    }.thenBy { (it.state as? CheckState.Works)?.delayMs ?: 0 }.thenBy { it.number }).map {
        if (it.state == CheckState.Checking) it.copy(state = CheckState.Waiting) else it
    }, running = false)

    companion object {
        fun of(profiles: List<Profile>): BestConnection {
            val (plain, encrypted) = profiles.mapIndexed { index, profile -> CheckRow(index + 1, profile) }
                .partition { it.profile.unencrypted }
            return BestConnection(encrypted, plain.map { it.copy(state = CheckState.NotChecked) })
        }
    }
}

/** The connections of the server or subscription in use. Profiles added one by one form one list. */
internal val Library.alternatives: List<Profile>
    get() = subscriptions.firstOrNull { source -> source.profiles.any { it.id == selected } }?.profiles
        ?: (manual + cachedAccess).ifEmpty { subscriptions.firstOrNull { it.profiles.isNotEmpty() }?.profiles.orEmpty() }

/** Whether there is a choice to check: something encrypted, and more than one connection. */
internal val Library.canFindBest get() = alternatives.let { list -> list.size > 1 && list.any { !it.unencrypted } }

/** Checks the encrypted connections one after another. [check] returns the delay, or null if sites do not open. */
internal suspend fun findBest(profiles: List<Profile>, publish: (BestConnection) -> Unit, check: suspend (Profile) -> Long?) {
    var state = BestConnection.of(profiles)
    try {
        for (profile in state.rows.map { it.profile }) {
            state = state.with(profile.id, CheckState.Checking).also(publish)
            val delay = check(profile)
            state = state.with(profile.id, if (delay == null) CheckState.Failed else CheckState.Works(delay)).also(publish)
        }
    } finally {
        // Also after a cancel: what is already known stays on the screen.
        publish(state.finished())
    }
}

/** The running VPN for a check: its profile, and whether it is neither starting nor reconnecting. */
internal data class VpnUse(val profileId: String?, val settled: Boolean)

internal val TunnelState.use get() = VpnUse(profileId, phase.settled)

internal val Phase.settled
    get() = this == Phase.Idle || this == Phase.Connected || this == Phase.Unverified || this == Phase.Error

/**
 * Runs one search at a time, only while [vpn] is settled. The search ends when [vpn] changes or when
 * a check fails and [network] is no longer the one it started on.
 */
internal class ConnectionSearch<N : Any>(
    private val scope: CoroutineScope,
    private val vpn: StateFlow<VpnUse>,
    private val network: () -> N?,
    private val check: suspend (Profile, N) -> Long?,
) {
    private val mutable = MutableStateFlow<BestConnection?>(null)
    val state = mutable.asStateFlow()
    private var job: Job? = null

    fun start(profiles: List<Profile>) {
        val old = job
        if (old?.isActive == true) return
        val before = vpn.value
        if (!before.settled) return
        val used = network()
        // Undispatched: the first state is there as soon as the page opens.
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val search = coroutineContext.job
            var interrupted = false
            fun interrupt() {
                interrupted = true
                search.cancel()
            }
            val watch = launch(start = CoroutineStart.UNDISPATCHED) {
                vpn.first { it != before }
                interrupt()
            }
            // A stopped search still has to publish its end; it must not replace the results of this one.
            old?.join()
            findBest(profiles, { mutable.value = it.copy(interrupted = interrupted) }) { profile ->
                val delay = used?.let { check(profile, it) }
                if (delay == null && (used == null || network() != used)) interrupt()
                ensureActive()
                delay
            }
            watch.cancel()
        }
    }

    fun stop() { job?.cancel() }
}

/** Opens a test page through [profile] without a VPN. Returns the delay, or null. */
internal suspend fun checkProfile(carrier: Carrier, profile: Profile): Long? {
    val started = SystemClock.elapsedRealtime()
    // A server can have an IPv6 address that this network does not reach.
    val endpoints = resolveEndpoint(carrier.network, profile.host).take(2)
    endpoints.forEachIndexed { index, endpoint ->
        val left = PROFILE_CHECK_MS - (SystemClock.elapsedRealtime() - started)
        val check = Androidbridge.newProfileCheck(profile.link, endpoint) { carrier.protect(it) }
        val result = withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { result ->
                result.invokeOnCancellation { check.cancel() }
                result.resume(check.run(left / (endpoints.size - index)))
            }
        }
        result.toLongOrNull()?.let { return it }
    }
    return null
}
