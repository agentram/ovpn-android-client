package io.github.agentram.ovpn.tunnel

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
}
