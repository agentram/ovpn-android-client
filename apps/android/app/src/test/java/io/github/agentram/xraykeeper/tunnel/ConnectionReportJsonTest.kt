package io.github.agentram.xraykeeper.tunnel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import java.security.cert.CertificateExpiredException

class ConnectionReportJsonTest {
    @Test fun boundedSchemaKeepsDnsTraceAndTypedFailuresWithoutAccessData() {
        val secret = "vless://private-key@192.0.2.23/private"
        val history = ConnectionHistory()
        for (i in 1..47) {
            history.record(secret, ReportEvent(Instant.EPOCH.plusMillis(i.toLong()), Phase.Verifying,
                ConnectionNetwork.Wifi, ReportTransport.Tls, secret,
                ReportDetail(ReportStage.Engine, attempt = i, engineRun = i, durationMs = 12)))
        }
        val tls = SSLHandshakeException(secret).apply { initCause(CertificateExpiredException(secret)) }
        assertEquals(CertificateIssue.Expired, certificateIssue(tls))
        assertNull(certificateIssue(SSLPeerUnverifiedException(secret)))
        history.recordDiagnostic(secret, RouteDiagnostic(
            Instant.EPOCH, ReportTransport.Tls, 2, true, DiagnosticOutcome.Failed,
            trace = DiagnosticTrace(listOf(DiagnosticStep(DiagnosticStage.Dns, ProbeOutcome.Dns, 6014))),
            engineRun = 17, dnsRetry = DnsRetry(DnsResult.NoAnswer, 18),
        ))
        history.record(secret, ReportEvent(Instant.EPOCH.plusMillis(50), Phase.Reconnecting, ConnectionNetwork.Wifi,
            ReportTransport.Tls, null, ReportDetail(ReportStage.Restart,
                restartReason = RestartReason.NetworkChanged, previousNetwork = ConnectionNetwork.Mobile)))
        val probe = ProbeResult(ProbeTarget.Primary, ProbeOutcome.Tls, 5, certificate = certificateIssue(tls))
        history.record(secret, ReportEvent(Instant.EPOCH.plusSeconds(1), Phase.Verifying, ConnectionNetwork.Wifi,
            ReportTransport.Tls, null, ReportDetail(ReportStage.Https, probe = probe, engineRun = 17)))
        val native = """{"observedPackets":8192,"droppedPackets":240,"truncated":true,
            "closuresWithoutObservedDownData":[{"stage":"tun","direction":"down","code":"rst","family":6,"atMs":12}],
            "carrierErrors":[{"stage":"carrier_tcp","direction":"up","code":"socket_protection","atMs":9,"durationMs":7}],"flows":[]}"""
        history.trafficTrace = TrafficTraceReport(Instant.EPOCH, 17, TrafficTraceEnd.Manual, native, 2, 43600, ConnectionNetwork.Mobile, ReportIp.IPv4)
        val report = connectionReportJson(secret, "26.7.28", 37, 12, history,
            listOf(Subscription(secret, secret, emptyList(), attemptedAt = 1, refreshIssue = secret)), secret)
        val root = JSONObject(report)
        assertEquals(1, root.getInt("schemaVersion"))
        assertEquals("unknown", root.getJSONObject("build").getString("appVersion"))
        assertEquals("unavailable", root.getJSONObject("browser").getString("tlsHttpQuic"))
        assertEquals(9, root.getJSONObject("limits").getInt("historyEventsEvicted"))
        val trace = root.getJSONObject("trace")
        assertEquals(17, trace.getInt("engineRun"))
        assertEquals(2, trace.getInt("attempt"))
        assertEquals(43600, trace.getInt("durationMs"))
        assertEquals("Manual", trace.getString("end"))
        assertEquals("Mobile", trace.getString("underlyingNetwork"))
        assertEquals("IPv4", trace.getString("endpointFamily"))
        val restart = root.getJSONArray("events").getJSONObject(1)
        assertEquals("NetworkChanged", restart.getString("restartReason"))
        assertEquals("Mobile", restart.getString("previousNetwork"))
        assertEquals("Wifi", restart.getString("network"))
        assertEquals(240, trace.getJSONObject("tun").getInt("droppedPackets"))
        val closure = trace.getJSONObject("tun").getJSONArray("closuresWithoutObservedDownData").getJSONObject(0)
        assertEquals("rst", closure.getString("code"))
        val manual = root.getJSONArray("recentProfiles").getJSONObject(0).getJSONObject("manualCheck")
        assertEquals("Dns", manual.getJSONArray("steps").getJSONObject(0).getString("outcome"))
        assertEquals("NoAnswer", manual.getJSONObject("dnsRetry").getString("outcome"))
        assertEquals("Expired", root.getJSONArray("events").getJSONObject(0).getJSONObject("probe")
            .getString("tlsCertificate"))
        assertFalse(report.contains("private-key"))
        assertFalse(report.contains("192.0.2.23"))
        assertTrue(report.toByteArray(Charsets.UTF_8).size <= REPORT_JSON_MAX_BYTES)
    }
}
