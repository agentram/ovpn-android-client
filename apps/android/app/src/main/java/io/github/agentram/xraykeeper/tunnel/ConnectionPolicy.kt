package io.github.agentram.xraykeeper.tunnel

import org.json.JSONObject

/** Timing of one connect and of the checks while connected. */
internal object ConnectionPolicy {
    /** A connect, profile switch or reconnect settles within this time. */
    const val CONNECT_BUDGET_MS = 25_000L
    const val CHECK_INTERVAL_MS = 60_000L
    /** A failed check is repeated once after this delay before anything changes. */
    const val RECHECK_DELAY_MS = 10_000L
    /** A check result older than this is shown as out of date. */
    const val CHECK_STALE_MS = CHECK_INTERVAL_MS + RECHECK_DELAY_MS + CONNECT_BUDGET_MS + 15_000L
    /** Do not begin an attempt that cannot resolve, start and check within the budget. */
    const val MIN_ATTEMPT_MS = 4_000L
    private val PAUSES = listOf(0L, 1_000L, 3_000L)
    private val PERMANENT = setOf("invalid_profile", "engine_config", "tun_failed")

    /** Pause before attempt [index] (from 0), or null when the connect must end now. */
    fun pauseBefore(index: Int, elapsedMs: Long, lastIssue: String?): Long? {
        if (index >= PAUSES.size || (index > 0 && lastIssue in PERMANENT)) return null
        val pause = PAUSES[index]
        return pause.takeIf { index == 0 || elapsedMs + pause + MIN_ATTEMPT_MS <= CONNECT_BUDGET_MS }
    }

    fun remaining(elapsedMs: Long): Long = (CONNECT_BUDGET_MS - elapsedMs).coerceAtLeast(0)

    fun permanent(issue: String?) = issue in PERMANENT
}

/**
 * Classifies a failed check of a running engine: the server never accepted a
 * connection, a phone setting blocked it, or the server answered but sites did
 * not open through it.
 */
internal fun probeFailure(engineDiagnostics: String?, blocked: Boolean): String {
    if (blocked) return "socket_protection"
    val session = runCatching {
        val sessions = JSONObject(engineDiagnostics.orEmpty()).getJSONArray("sessions")
        sessions.getJSONObject(sessions.length() - 1)
    }.getOrNull()
    val dials = session?.optJSONObject("carrierDials") ?: return "probe_failed"
    // Hysteria2 has no accepted connection to count: any answer shows that the server is there.
    if (dials.optInt("connected") > 0 || session.has("firstResponseMs")) return "probe_failed"
    if (dials.optInt("socket_protection") > 0) return "socket_protection"
    return "server_unreachable"
}

/** The one reason shown to the user for a detailed failure code. */
internal enum class FailureReason { NoInternet, ServerNotFound, ServerNotAnswering, SitesDoNotOpen, BlockedByPhone, OtherVpn, ProfileUnusable, Other }

internal fun failureReason(code: String?): FailureReason = when (code) {
    "network_missing" -> FailureReason.NoInternet
    "endpoint_dns" -> FailureReason.ServerNotFound
    "server_unreachable", "connect_timeout", "engine_start", "engine_busy" -> FailureReason.ServerNotAnswering
    "probe_failed" -> FailureReason.SitesDoNotOpen
    "socket_protection", "permission_denied", "foreground_failed" -> FailureReason.BlockedByPhone
    "permission_revoked" -> FailureReason.OtherVpn
    "invalid_profile", "engine_config", "profile_changed" -> FailureReason.ProfileUnusable
    else -> FailureReason.Other
}

/** Failures after which another profile may help. */
internal val FailureReason.suggestsAnotherProfile: Boolean
    get() = this == FailureReason.ServerNotFound || this == FailureReason.ServerNotAnswering ||
        this == FailureReason.SitesDoNotOpen || this == FailureReason.ProfileUnusable

/**
 * The next profile to offer after [failed], in list order, or null if there is no other.
 * Encrypted profiles come first; an unencrypted one is offered only when nothing else is left.
 */
internal fun nextProfile(profiles: List<Profile>, failed: String?): Profile? {
    if (profiles.size < 2) return null
    val index = profiles.indexOfFirst { it.id == failed }
    val order = (1..profiles.size).map { profiles[(index + it).mod(profiles.size)] }.filter { it.id != failed }
    return order.firstOrNull { !it.unencrypted } ?: order.firstOrNull()
}

internal val Profile.unencrypted get() = reportTransport(transport, link) == ReportTransport.XhttpPlain

/** Why a running profile must stop: its provider withdrew it because access ended or traffic ran out. */
internal fun withdrawnIssue(library: Library, profileId: String?): String? {
    val access = library.subscriptions.firstOrNull { source -> source.profiles.any { it.id == profileId } }?.access
    return when (access?.state) {
        ACCESS_EXPIRED -> "access_expired"
        ACCESS_QUOTA -> "access_quota"
        else -> null
    }
}
