package io.github.agentram.xraykeeper.tunnel

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionPresentationTest {
    @Test
    fun confirmedConnectionBecomesStaleForHomeAndHelpAtSameTime() {
        val connected = TunnelState(Phase.Connected, profileId = "profile", checkedAt = 1000, checkPassed = true)
        val deadline = 1000 + ConnectionPolicy.CHECK_STALE_MS
        val fresh = connectionPresentation(connected, "profile", stopping = false, now = deadline - 1)
        assertEquals(R.string.connected, fresh.label)
        assertEquals(R.string.check_ok, fresh.checkLabel)
        val stale = connectionPresentation(connected, "profile", stopping = false, now = deadline)
        assertEquals(R.string.check_stale, stale.label)
        assertEquals(R.string.check_result_stale, stale.checkLabel)
    }

    @Test
    fun staleFailureDoesNotLookLikeAFreshFailureOrHideProfileSwitching() {
        val failed = TunnelState(Phase.Unverified, profileId = "old", checkedAt = 1000, checkPassed = false)
        val deadline = 1000 + ConnectionPolicy.CHECK_STALE_MS
        assertEquals(R.string.check_failed, connectionPresentation(failed, "old", false, deadline - 1).checkLabel)
        val switching = connectionPresentation(failed, "new", false, deadline)
        assertEquals(Phase.Switching, switching.phase)
        assertEquals(R.string.check_result_stale, switching.checkLabel)
    }

    @Test
    fun screenOpenedDuringConnectOrReconnectShowsTheRunningVpn() {
        // The service and the screen share one process: a screen opened while the
        // service connects or reconnects reads its state, never a default "VPN is off".
        val cases = listOf(
            TunnelState(Phase.Connecting, profileId = "profile") to R.string.connecting,
            TunnelState(Phase.Connecting, profileId = "profile", issue = "network_missing") to R.string.connecting,
            TunnelState(Phase.Reconnecting, profileId = "profile") to R.string.reconnecting,
            TunnelState(Phase.Reconnecting, profileId = "profile", issue = "network_missing",
                checkPassed = true, checkedAt = 1000) to R.string.reconnecting,
        )
        try {
            for ((state, label) in cases) {
                TunnelRuntime.publish(state)
                val opened = TunnelRuntime.state.value
                val presentation = connectionPresentation(opened, "profile", stopping = false, now = 2000)
                assertEquals(state.phase, presentation.phase)
                assertEquals(label, presentation.label)
                assertEquals(Look.Busy, look(presentation.phase))
                assertEquals("profile", opened.profileId)
            }
        } finally {
            TunnelRuntime.publish(TunnelState())
        }
    }
}
