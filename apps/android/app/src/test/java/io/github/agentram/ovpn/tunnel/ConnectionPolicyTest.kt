package io.github.agentram.ovpn.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionPolicyTest {
    @Test
    fun firstAttemptAlwaysStarts() {
        assertEquals(0L, ConnectionPolicy.pauseBefore(0, 0, null))
        assertEquals(0L, ConnectionPolicy.pauseBefore(0, 40_000, "invalid_profile"))
    }

    @Test
    fun retriesStayInsideTheBudget() {
        assertEquals(1_000L, ConnectionPolicy.pauseBefore(1, 9_000, "probe_failed"))
        assertEquals(3_000L, ConnectionPolicy.pauseBefore(2, 17_000, "probe_failed"))
        assertNull(ConnectionPolicy.pauseBefore(2, 18_500, "probe_failed"))
        assertNull(ConnectionPolicy.pauseBefore(1, 20_500, "server_unreachable"))
        assertNull(ConnectionPolicy.pauseBefore(3, 5_000, "probe_failed"))
    }

    @Test
    fun permanentFailuresAreNotRetried() {
        for (issue in listOf("invalid_profile", "engine_config", "tun_failed")) {
            assertNull(ConnectionPolicy.pauseBefore(1, 1_000, issue))
            assertTrue(ConnectionPolicy.permanent(issue))
        }
        assertFalse(ConnectionPolicy.permanent("probe_failed"))
    }

    @Test
    fun worstCaseConnectEndsWithinTheBudget() {
        // Each attempt uses every second it is given; the service cuts the last one at the budget.
        var elapsed = 0L
        var index = 0
        while (true) {
            val pause = ConnectionPolicy.pauseBefore(index, elapsed, "probe_failed") ?: break
            elapsed += pause
            elapsed += minOf(17_000L, ConnectionPolicy.remaining(elapsed))
            index++
        }
        assertTrue(elapsed <= ConnectionPolicy.CONNECT_BUDGET_MS)
        assertEquals(0L, ConnectionPolicy.remaining(elapsed + 1))
    }

    @Test
    fun staleCheckCoversRecheckAndReconnect() {
        assertTrue(ConnectionPolicy.CHECK_STALE_MS > ConnectionPolicy.CHECK_INTERVAL_MS +
            ConnectionPolicy.RECHECK_DELAY_MS + ConnectionPolicy.CONNECT_BUDGET_MS)
    }

    @Test
    fun failedCheckIsClassifiedFromCarrierDials() {
        fun diag(dials: String) = """{"sessions":[{"carrierDials":{"connected":3}},{"carrierDials":$dials}]}"""
        assertEquals("probe_failed", probeFailure(diag("""{"connected":1,"timeout":2}"""), false))
        assertEquals("server_unreachable", probeFailure(diag("""{"timeout":2}"""), false))
        assertEquals("server_unreachable", probeFailure(diag("{}"), false))
        assertEquals("socket_protection", probeFailure(diag("""{"socket_protection":1}"""), false))
        assertEquals("socket_protection", probeFailure(diag("""{"connected":1}"""), true))
        assertEquals("probe_failed", probeFailure("", false))
        assertEquals("probe_failed", probeFailure("""{"sessions":[]}""", false))
    }

    @Test
    fun everyFailureHasOneReason() {
        assertEquals(FailureReason.NoInternet, failureReason("network_missing"))
        assertEquals(FailureReason.ServerNotFound, failureReason("endpoint_dns"))
        assertEquals(FailureReason.ServerNotAnswering, failureReason("server_unreachable"))
        assertEquals(FailureReason.ServerNotAnswering, failureReason("connect_timeout"))
        assertEquals(FailureReason.SitesDoNotOpen, failureReason("probe_failed"))
        assertEquals(FailureReason.BlockedByPhone, failureReason("socket_protection"))
        assertEquals(FailureReason.OtherVpn, failureReason("permission_revoked"))
        assertEquals(FailureReason.ProfileUnusable, failureReason("engine_config"))
        assertEquals(FailureReason.Other, failureReason(null))
        assertTrue(FailureReason.SitesDoNotOpen.suggestsAnotherProfile)
        assertFalse(FailureReason.NoInternet.suggestsAnotherProfile)
        assertFalse(FailureReason.BlockedByPhone.suggestsAnotherProfile)
    }

    @Test
    fun nextProfileFollowsTheListAndWraps() {
        val list = listOf("a", "b", "c").map { Profile(it, it.uppercase(), "h", "tcp", "vless://$it") }
        assertEquals("b", nextProfile(list, "a")?.id)
        assertEquals("a", nextProfile(list, "c")?.id)
        assertEquals("a", nextProfile(list, "missing")?.id)
        assertNull(nextProfile(list.take(1), "a"))
    }
}
