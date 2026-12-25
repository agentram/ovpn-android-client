package io.github.agentram.xraykeeper.tunnel

internal data class ConnectionPresentation(
    val phase: Phase,
    val stale: Boolean,
    val checkLabel: Int,
) {
    val label: Int
        get() = if (stale && phase == Phase.Unverified) R.string.check_stale else phase.label
}

internal fun connectionPresentation(
    tunnel: TunnelState,
    selectedProfile: String?,
    stopping: Boolean,
    now: Long,
): ConnectionPresentation {
    val age = tunnel.checkedAt?.let { now - it }
    val stale = tunnel.checkPassed != null && (age == null || age !in 0 until ConnectionPolicy.CHECK_STALE_MS)
    val phase = when {
        stopping || tunnel.phase == Phase.Disconnecting -> Phase.Disconnecting
        tunnel.profileId != null && selectedProfile != null && tunnel.profileId != selectedProfile -> Phase.Switching
        stale && tunnel.phase == Phase.Connected -> Phase.Unverified
        else -> tunnel.phase
    }
    val checkLabel = when {
        stale -> R.string.check_result_stale
        tunnel.checkPassed == true -> R.string.check_ok
        tunnel.checkPassed == false -> R.string.check_failed
        else -> R.string.check_pending
    }
    return ConnectionPresentation(phase, stale, checkLabel)
}
