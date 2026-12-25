package io.github.agentram.xraykeeper.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import javax.net.ssl.SSLHandshakeException

class ConnectionReportTest {
    @Test fun backgroundRefreshFailuresReportTimeAndSafeCodeWithoutAccessDetails() {
        val url = "https://delivery.example.test/device/private-receipt"
        val source = Subscription("local-id", url, emptyList(), attemptedAt = 1_000L, refreshIssue = "subscription_tls")
        val report = connectionReport("test", "test", 36, emptyList(),
            listOf(source, source.copy(attemptedAt = 2_000L, refreshIssue = url)))
        assertTrue(report.contains("1970-01-01T00:00:01Z · subscription_tls"))
        assertTrue(report.contains("1970-01-01T00:00:02Z · unknown"))
        assertFalse(report.contains("private-receipt"))
        assertFalse(report.contains("local-id"))
    }

    @Test fun probeEvidenceCanDistinguishFailuresWithoutLeakingInputs() {
        val secret = "https://private.example.test/secret-path"
        val failures = listOf(
            UnknownHostException(secret) to ProbeOutcome.Dns,
            SSLHandshakeException(secret) to ProbeOutcome.Tls,
            SocketTimeoutException(secret) to ProbeOutcome.Timeout,
            SocketException(secret) to ProbeOutcome.Socket,
            IOException(secret) to ProbeOutcome.Io,
        )
        val events = failures.mapIndexed { check, (error, expected) ->
            val outcome = probeOutcome(error)
            assertEquals(expected, outcome)
            ReportEvent(Instant.EPOCH, Phase.Verifying, ConnectionNetwork.Mobile, ReportTransport.XhttpEncrypted,
                secret, ReportDetail(ReportStage.Https, 2, ReportIp.IPv6, check + 1,
                    ProbeResult(ProbeTarget.Secondary, outcome, 42)))
        } + ReportEvent(Instant.EPOCH, Phase.Connected, ConnectionNetwork.Wifi, ReportTransport.Tls, null,
            ReportDetail(ReportStage.Https, 1, ReportIp.IPv4, 1, ProbeResult(ProbeTarget.Primary, ProbeOutcome.Passed, 30, 204)))
        val source = Subscription("private-local-id", secret, emptyList(), supportId = "a".repeat(32),
            revision = "b".repeat(16))
        val report = connectionReport("0.1.0", secret, 36, events, listOf(source), issue = secret, build = 6)
        assertTrue(report.contains("App: 0.1.0 (build 6) · Engine: unknown"))
        assertTrue(report.contains("attempt 1 · IPv4 · check 1 · Primary Passed HTTP 204 · 30 ms"))
        for ((_, outcome) in failures) assertTrue(report.contains("Secondary ${outcome.name} · 42 ms"))
        assertTrue(report.contains("XhttpEncrypted · unknown · Https · attempt 2 · IPv6 · check 5"))
        assertTrue(report.contains("Support ID: ${"a".repeat(32)}"))
        assertTrue(report.contains("Profile revision: ${"b".repeat(16)}"))
        assertFalse(report.contains("private.example.test"))
        assertFalse(report.contains("secret-path"))
        assertFalse(report.contains("private-local-id"))
        assertTrue(report.toByteArray(Charsets.UTF_8).size < REPORT_MAX_BYTES)
        assertEquals(ReportTransport.XhttpPlain, reportTransport("xhttp", "vless://fixture?encryption=none#Label"))
        assertEquals(ReportTransport.XhttpEncrypted, reportTransport("xhttp", "vless://fixture?encryption=encrypted"))
    }


    @Test fun recentProfileSummariesSurviveTimelineEvictionWithoutRevealingProfileIds() {
        val history = ConnectionHistory()
        val first = "https://private.example.test/first-id"
        val second = "private-profile-label"
        val third = "private-node-name"
        val privateDetail = "vless://private-credential@192.0.2.5"
        val time = Instant.EPOCH
        fun event(at: Long, transport: ReportTransport, issue: String? = null, detail: ReportDetail? = null,
                  phase: Phase = Phase.Verifying) =
            ReportEvent(time.plusSeconds(at), phase, ConnectionNetwork.Wifi, transport, issue, detail)

        history.record(first, event(1, ReportTransport.Tls, "engine_start", ReportDetail(ReportStage.Engine, 1)))
        history.record(first, event(2, ReportTransport.Tls, detail = ReportDetail(ReportStage.Engine, 2, ReportIp.IPv4)))
        val firstCheck = ReportDetail(ReportStage.Https, 2, ReportIp.IPv4, 1)
        history.record(first,
            event(3, ReportTransport.Tls, detail = firstCheck.copy(
                probe = ProbeResult(ProbeTarget.Primary, ProbeOutcome.Passed, 25, 204, ProbeProtocol.Http2))),
            event(3, ReportTransport.Tls, detail = firstCheck.copy(
                probe = ProbeResult(ProbeTarget.Secondary, ProbeOutcome.Passed, 32, 204, ProbeProtocol.Http1))))
        history.record(first, event(4, ReportTransport.Tls, phase = Phase.Connected))
        history.record(second, event(5, ReportTransport.Tls, privateDetail, ReportDetail(ReportStage.EndpointDns, 1)))
        history.record(third, event(6, ReportTransport.XhttpEncrypted, phase = Phase.Unverified))
        repeat(55) { index ->
            history.record(third, event(7L + index, ReportTransport.XhttpEncrypted, detail =
                ReportDetail(ReportStage.Https, 1, ReportIp.IPv6, index + 1,
                    ProbeResult(ProbeTarget.Primary, ProbeOutcome.Timeout, 194))))
        }

        assertEquals(40, history.events.size)
        assertTrue(history.events.all { it.transport == ReportTransport.XhttpEncrypted })
        val recent = history.recentProfiles()
        assertEquals(3, recent.size)
        assertEquals(55, recent[0].checks.single().detail?.check)
        assertEquals("unknown", recent[1].attempt?.issue)
        assertEquals(Phase.Connected, recent[2].state?.phase)
        assertEquals(2, recent[2].attempt?.detail?.attempt)
        assertEquals("engine_start", recent[2].engineFailure?.issue)
        assertEquals(listOf(ProbeProtocol.Http2, ProbeProtocol.Http1), recent[2].checks.map { it.detail?.probe?.protocol })

        val report = connectionReport("0.1.0", "26.7.28", 37, history.events, build = 7, recentProfiles = recent)
        assertTrue(report.contains("Android API: 37"))
        assertTrue(report.contains("Profile 3"))
        assertTrue(report.contains("Last engine failure:"))
        assertTrue(report.contains("IPv4 · check 1 · Primary Passed HTTP 204 · 25 ms · embedded probe protocol h2"))
        assertTrue(report.contains("Secondary Passed HTTP 204 · 32 ms · embedded probe protocol h1"))
        for (sensitive in listOf(first, second, third, privateDetail, "private-credential", "192.0.2.5")) {
            assertFalse(report.contains(sensitive))
        }
        assertTrue(report.toByteArray(Charsets.UTF_8).size < REPORT_MAX_BYTES)

        history.record("fourth", event(40, ReportTransport.Reality, phase = Phase.Connecting))
        val bounded = history.recentProfiles()
        assertEquals(3, bounded.size)
        assertTrue(bounded.none { it.engineFailure?.issue == "engine_start" })
        assertNotNull(bounded.last().attempt)
    }

    @Test fun reportOnlyIncludesKnownIssuesAndBoundsHistory() {
        val history = ConnectionHistory()
        for (i in 0..50) {
            history.record(null, ReportEvent(Instant.EPOCH.plusSeconds(i.toLong()),
                if (i % 2 == 0) Phase.Switching else Phase.Error,
                ConnectionNetwork.Wifi, ReportTransport.Reality, "https://example.test/private"))
        }
        val events = history.events
        assertEquals(40, events.size)
        val report = connectionReport("test", "test", 36, events)
        assertTrue(report.contains("Switching · Wifi · Reality · unknown"))
        assertFalse(report.contains("example.test"))
        history.record(null, ReportEvent(Instant.EPOCH.plusSeconds(51), Phase.Switching,
            ConnectionNetwork.Wifi, ReportTransport.Reality, "another unexpected value"))
        assertEquals(events, history.events)
    }
}
