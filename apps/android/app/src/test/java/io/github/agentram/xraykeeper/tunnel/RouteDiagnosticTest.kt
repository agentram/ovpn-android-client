package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

class RouteDiagnosticTest {
    @Test fun successfulHttpsReportsFourPhasesAndStatus() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(TEST_HOST).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(503))
            val client = client().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
            val url = server.url("/private-fixture").newBuilder().host(TEST_HOST).build().toString()
            val result = measureHttps(client, url, clock())
            assertEquals(DiagnosticStage.entries.toList(), result.steps.map { it.stage })
            assertTrue(result.steps.all { it.outcome == ProbeOutcome.Passed && it.durationMs > 0 })
            assertEquals(204, result.status)
            assertNotNull(result.protocol)
            val rejected = measureHttps(client.build().newBuilder(), url, clock())
            assertEquals(503, rejected.status)
            assertEquals(ProbeOutcome.Http, rejected.steps.last().outcome)
        }
    }

    @Test fun failedDnsAndTlsStopAtTheirOwnPhase() = runBlocking {
        val cannotResolve = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException("private detail")
        })
        val dns = measureHttps(cannotResolve, "https://$TEST_HOST/fixture", clock())
        assertEquals(listOf(DiagnosticStage.Dns to ProbeOutcome.Dns), dns.steps.map { it.stage to it.outcome })
        assertNull(dns.status)
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(TEST_HOST).build()
        MockWebServer().use { server ->
            server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
            val url = server.url("/fixture").newBuilder().host(TEST_HOST).build().toString()
            val tls = measureHttps(client(), url, clock())
            assertEquals(listOf(
                DiagnosticStage.Dns to ProbeOutcome.Passed,
                DiagnosticStage.Tcp to ProbeOutcome.Passed,
                DiagnosticStage.Tls to ProbeOutcome.Tls,
            ), tls.steps.map { it.stage to it.outcome })
            assertNull(tls.status)
        }
    }

    @Test fun replacementCancelsInFlightCheckEvenOnSameInterfaceAndAttempt() = runBlocking {
        withTimeout(3000) {
            val first = DiagnosticRoute("fixture-tun", 1, 1, ReportIp.IPv4)
            val next = DiagnosticRoute("fixture-tun", 1, 2, ReportIp.IPv4)
            val routes = MutableStateFlow<DiagnosticRoute?>(first)
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val result = async {
                whileRouteCurrent(routes, first) {
                    started.complete(Unit)
                    try { awaitCancellation() }
                    finally { cancelled.complete(Unit) }
                }
            }
            started.await()
            routes.value = next
            assertNull(result.await())
            cancelled.await()
            assertNull(whileRouteCurrent(routes, first) { error("stale route started") })
            assertEquals(204, whileRouteCurrent(routes, next) { 204 })
            val prior = DiagnosticProgress(outcome = DiagnosticOutcome.Passed, route = first)
            assertEquals(DiagnosticOutcome.Passed, prior.outcomeFor(first))
            assertNull(prior.outcomeFor(next))
            assertEquals(DiagnosticOutcome.RouteChanged,
                prior.copy(outcome = DiagnosticOutcome.RouteChanged).outcomeFor(next))
        }
    }

    @Test fun reportRetainsThreeManualChecksWithoutExportingProfileIdentifiers() {
        val history = ConnectionHistory()
        val identifiers = listOf("secret-profile", "vless://key@192.0.2.10", "private-name.example")
        val diagnostic = RouteDiagnostic(
            Instant.EPOCH, ReportTransport.Tls, 2, true, DiagnosticOutcome.Passed,
            DiagnosticLink(true, true, 1280, PrivateDnsState.StrictInactive, true, false),
            DiagnosticTrace(DiagnosticStage.entries.map { DiagnosticStep(it, ProbeOutcome.Passed, 42) }, 204,
                ProbeProtocol.Http2),
            network = ConnectionNetwork.Mobile, phase = Phase.Unverified, engineRun = 17,
            endpointFamily = ReportIp.IPv6,
        )
        history.recordDiagnostic(null, diagnostic.copy(
            transport = ReportTransport.Unknown, attempt = null, engineRunning = false,
            outcome = DiagnosticOutcome.Unavailable, link = null, trace = DiagnosticTrace(),
            network = ConnectionNetwork.Unknown, phase = Phase.Idle, engineRun = null, endpointFamily = null,
        ))
        val failed = diagnostic.copy(
            outcome = DiagnosticOutcome.Failed,
            trace = DiagnosticTrace(listOf(DiagnosticStep(DiagnosticStage.Dns, ProbeOutcome.Dns, 6014))),
            dnsRetry = DnsRetry(DnsResult.NoAnswer, 107),
        )
        identifiers.forEachIndexed { index, id ->
            val check = if (index == identifiers.lastIndex) failed else diagnostic
            history.recordDiagnostic(id, check.copy(time = Instant.EPOCH.plusSeconds(index + 1L)))
        }
        repeat(25) { index ->
            history.record(identifiers.last(), ReportEvent(
                Instant.EPOCH.plusSeconds(index + 4L), Phase.Connected, ConnectionNetwork.Wifi,
                ReportTransport.Tls, identifiers.last(), ReportDetail(ReportStage.Https, check = index + 1, engineRun = 17),
            ))
        }
        val report = connectionReport("0.1.0", "26.7.28", 37, history.events, build = 8,
            recentProfiles = history.recentProfiles(), diagnosticWithoutProfile = history.diagnosticWithoutProfile)
        assertEquals(4, report.lineSequence().count { "Latest manual check" in it })
        assertTrue(report.contains("HTTP/3 was not measured"))
        assertTrue(report.contains("engine at start: stopped · VPN route unconfirmed"))
        assertTrue(report.contains("IPv4 default: true · IPv6 default: true · MTU: 1280"))
        assertTrue(report.contains("HTTP Passed · 42 ms · HTTP 204 · h2"))
        assertTrue(report.contains("Unverified · Mobile · attempt 2 · engine run 17 · endpoint family IPv6"))
        assertTrue(report.contains("check 25 · engine run 17"))
        assertTrue(report.contains("IPv4 server: true · IPv6 server: false · Private DNS: StrictInactive"))
        assertTrue(report.contains("DNS Dns · 6014 ms"))
        assertTrue(report.contains("Uncached VPN DNS retry: NoAnswer · 107 ms"))
        identifiers.forEach { assertFalse(report.contains(it)) }
        assertFalse(report.contains("192.0.2.10"))
        assertFalse(report.contains(TEST_HOST))
        assertTrue(report.toByteArray(Charsets.UTF_8).size < REPORT_MAX_BYTES)
    }

    @Test fun dnsResponseCodesAndPrivateDnsStateStayDistinct() {
        assertEquals(DnsResult.Answered, dnsAnswer(true, 0))
        assertEquals(DnsResult.NoAnswer, dnsAnswer(false, 0))
        assertEquals(DnsResult.NoAnswer, dnsAnswer(false, 3))
        assertEquals(DnsResult.ResolverError, dnsAnswer(false, 2))
        assertEquals(PrivateDnsState.StrictActive, privateDnsState(strict = true, active = true))
        assertEquals(PrivateDnsState.StrictInactive, privateDnsState(strict = true, active = false))
        assertEquals(PrivateDnsState.OpportunisticActive, privateDnsState(strict = false, active = true))
        assertEquals(PrivateDnsState.InactiveOrOff, privateDnsState(strict = false, active = false))
    }

    private fun client() = OkHttpClient.Builder().dns(object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
    })

    private fun clock(): () -> Long = AtomicLong()::incrementAndGet

    private companion object {
        const val TEST_HOST = "diagnostic.example.test"
    }
}
