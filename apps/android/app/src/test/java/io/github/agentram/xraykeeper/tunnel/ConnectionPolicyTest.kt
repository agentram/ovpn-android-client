package io.github.agentram.xraykeeper.tunnel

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
        assertEquals("server_unreachable", probeFailure(diag("""{"opened":1}"""), false))
        assertEquals("probe_failed",
            probeFailure("""{"sessions":[{"carrierDials":{"opened":1},"firstResponseMs":40}]}""", false))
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

    @Test
    fun unencryptedProfilesAreOfferedLast() {
        val plain = Profile("p", "Fallback", "h", "xhttp", "vless://p?encryption=none&type=xhttp")
        val encrypted = Profile("e", "Encrypted", "h", "xhttp", "vless://e?encryption=mlkem768x25519plus&type=xhttp")
        val primary = Profile("a", "Primary", "h", "reality", "vless://a")
        assertEquals("e", nextProfile(listOf(primary, plain, encrypted), "a")?.id)
        assertEquals("p", nextProfile(listOf(primary, plain), "a")?.id)
        val reality = Profile("r", "Reality", "h", "xhttp-reality", "vless://r?encryption=none&security=reality&type=xhttp")
        val hysteria = Profile("y", "Quick", "h", "hysteria2", "hysteria2://y@h:443/?sni=h&alpn=h3")
        assertEquals("r", nextProfile(listOf(primary, plain, reality), "a")?.id)
        assertFalse(reality.unencrypted)
        assertFalse(hysteria.unencrypted)
        assertEquals(ReportTransport.XhttpReality, reportTransport(reality.transport, reality.link))
        assertEquals(ReportTransport.Hysteria2, reportTransport(hysteria.transport, hysteria.link))
        assertTrue(plain.unencrypted)
        assertFalse(encrypted.unencrypted)
    }

    @Test
    fun withdrawnAccessStopsOnlyItsOwnProfiles() {
        val profile = Profile("p", "Primary", "example.test", "tls", "fixture-link")
        val library = Library().import(ImportPreview(listOf(PreviewRow(profile.name, profile.host, profile.transport, null, profile)),
            "https://subscriptions.example.test/sub/fixture"))
        val source = library.subscriptions.single()
        val running = library.selected
        assertNull(withdrawnIssue(library, running))
        val quota = library.noteAccess(source, SubscriptionDownload(null, null, null, 1, AccessStatus(state = ACCESS_QUOTA)))
        assertEquals("access_quota", withdrawnIssue(quota, running))
        assertNull(withdrawnIssue(quota, "manual-profile"))
        val dated = library.noteAccess(source, SubscriptionDownload(null, null, null, 1, AccessStatus(expiresAt = 1)))
        assertNull(withdrawnIssue(dated, running))
        assertEquals(library.subscriptions.single().updatedAt, quota.subscriptions.single().updatedAt)
    }
}
