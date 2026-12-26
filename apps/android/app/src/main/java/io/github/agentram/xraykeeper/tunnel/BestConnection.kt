package io.github.agentram.xraykeeper.tunnel

import android.os.SystemClock
import io.github.agentram.xraykeeper.androidbridge.Androidbridge
import kotlinx.coroutines.Dispatchers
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
}

/** [number] is the place in the list of the provider: people see "Connection 2", not a protocol. */
internal data class CheckRow(val number: Int, val profile: Profile, val state: CheckState = CheckState.Waiting)

/** The result of "Find the best connection". It only informs: the user picks a row. */
internal data class BestConnection(val rows: List<CheckRow>, val running: Boolean = true) {
    constructor(profiles: List<Profile>) : this(profiles.mapIndexed { index, profile -> CheckRow(index + 1, profile) })

    val done get() = rows.count { it.state is CheckState.Works || it.state == CheckState.Failed }
    val best: CheckRow? get() = if (running) null else rows.firstOrNull { it.state is CheckState.Works }

    fun with(id: String, state: CheckState) = copy(rows = rows.map { if (it.profile.id == id) it.copy(state = state) else it })

    /** Working rows go first: encrypted before unencrypted, then the fastest. Unchecked rows stay as they are. */
    fun finished() = BestConnection(rows.sortedWith(compareBy<CheckRow> {
        when (it.state) {
            is CheckState.Works -> if (it.profile.unencrypted) 1 else 0
            CheckState.Failed -> 3
            else -> 2
        }
    }.thenBy { (it.state as? CheckState.Works)?.delayMs ?: 0 }.thenBy { it.number }).map {
        if (it.state == CheckState.Checking) it.copy(state = CheckState.Waiting) else it
    }, running = false)
}

/** The connections of the server or subscription in use. Profiles added one by one form one list. */
internal val Library.alternatives: List<Profile>
    get() = subscriptions.firstOrNull { source -> source.profiles.any { it.id == selected } }?.profiles
        ?: (manual + cachedAccess).ifEmpty { subscriptions.firstOrNull { it.profiles.isNotEmpty() }?.profiles.orEmpty() }

/** Checks the connections one after another. [check] returns the delay, or null if sites do not open. */
internal suspend fun findBest(profiles: List<Profile>, publish: (BestConnection) -> Unit, check: suspend (Profile) -> Long?) {
    var state = BestConnection(profiles)
    try {
        for (profile in profiles) {
            state = state.with(profile.id, CheckState.Checking).also(publish)
            val delay = check(profile)
            state = state.with(profile.id, if (delay == null) CheckState.Failed else CheckState.Works(delay)).also(publish)
        }
    } finally {
        // Also after a cancel: what is already known stays on the screen.
        publish(state.finished())
    }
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
