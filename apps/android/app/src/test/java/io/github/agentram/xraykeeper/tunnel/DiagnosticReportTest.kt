package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

class DiagnosticReportTest {
    private val uuid = "389fa2c5-8d43-47fc-a223-1bd35ed2f02b"
    private val publicKey = "Q2hhbmdlTWVQbGVhc2VUaGlzSXNBVGVzdEtleTEyMzQ"
    private val shortId = "ab0123456789abcd"
    private val link = "vless://$uuid@vpn.fixture.test:443?type=tcp&security=reality&encryption=none" +
        "&flow=xtls-rprx-vision&sni=cover.fixture.test&fp=chrome&pbk=$publicKey&sid=$shortId#vpn.fixture.test%20Reality"
    private val subscription = "https://delivery.fixture.test/sub/0f1e2d3c4b5a69788796a5b4c3d2e1f0?token=fixture-private-marker"
    private val invite = "OT1:https://delivery.fixture.test/#AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val secrets = listOf(uuid, publicKey, shortId, "vpn.fixture.test", "cover.fixture.test", subscription,
        "delivery.fixture.test", "0f1e2d3c4b5a69788796a5b4c3d2e1f0", "fixture-private-marker", invite, "vless://")

    private fun library(): Library {
        val profile = Profile("reality", "vpn.fixture.test Reality", "vpn.fixture.test", "reality", link)
        val plain = Profile("plain", "Fallback", "vpn.fixture.test", "xhttp", link.replace("reality", "none"))
        return Library().import(ImportPreview(listOf(
            PreviewRow(profile.name, profile.host, profile.transport, null, profile),
            PreviewRow(plain.name, plain.host, plain.transport, null, plain),
            PreviewRow("Legacy gRPC", "vpn.fixture.test", "unsupported", "unsupported_profile", null),
        ), subscription, SubscriptionDownload(null, "0123456789abcdef0123456789abcdef", "0123456789abcdef", 1_700_000_000_000)))
            .let { it.copy(pending = PendingActivation(invite, "c2Vzc2lvbi1zZWNyZXQtdmFsdWUtMTIzNDU2Nzg5MA")) }
    }

    private fun describe(@Suppress("UNUSED_PARAMETER") link: String) =
        """{"network":"tcp","security":"reality","vlessEncryption":false,"encryption":"none","port":443}"""

    private fun parts(library: Library, engineLog: Int = 3): ReportParts {
        val log = JSONArray((1..engineLog).map {
            JSONObject().put("level", "warning").put("text", "dial vpn.fixture.test failed for $uuid attempt $it" + " filler".repeat(40))
        })
        val engine = JSONObject().put("schemaVersion", 1).put("log", log)
            .put("sessions", JSONArray().put(JSONObject().put("bytesDown", 2_500_000).put("bytesUp", 40_000)
                .put("connections", 12).put("failedConnections", 2).put("firstResponseMs", 310)))
        val sites = JSONObject().put("hosts", JSONArray()
            .put(JSONObject().put("host", "www.example.com").put("port", 443).put("failed", 0).put("outcomes", JSONObject().put("ok", 3)))
            .put(JSONObject().put("host", "blocked.example.net").put("port", 443).put("failed", 2)
                .put("outcomes", JSONObject().put("timeout", 2))))
            .put("connections", JSONArray())
        val history = ConnectionHistory()
        history.record("reality", ReportEvent(Instant.EPOCH, Phase.Reconnecting, ConnectionNetwork.Wifi, ReportTransport.Reality,
            "probe_failed", ReportDetail(ReportStage.Restart, restartReason = RestartReason.NetworkChanged)))
        val state = TunnelState(Phase.Connected, "reality", checkPassed = true, transport = ReportTransport.Reality,
            network = ConnectionNetwork.Wifi)
        return ReportParts(
            createdAt = Instant.parse("2026-12-08T10:00:00Z"),
            app = JSONObject().put("appVersion", "0.3.0").put("build", "debug").put("versionCode", 6)
                .put("coreCommit", "28015b54ce4049a37bbce34396978480e2b7caa6").put("engineVersion", "26.3.27"),
            device = JSONObject().put("manufacturer", "Google").put("model", "Pixel").put("androidVersion", "16")
                .put("androidApi", 36).put("locale", "en-US").put("powerSaver", false),
            network = JSONObject().put("ipMode", "ipv4_and_ipv6").put("underlying", JSONObject().put("transport", "wifi")
                .put("validated", true).put("ipv4DefaultRoute", true).put("ipv6DefaultRoute", false)
                .put("privateDns", JSONObject().put("mode", "off_or_inactive"))),
            profiles = profilesJson(library, listOf(RejectedProfile("Manual vpn.fixture.test", "unsupported", "invalid_profile")), ::describe),
            subscriptions = subscriptionsJson(library, 1_700_000_600_000),
            tunnel = tunnelJson(state, history, 2),
            connection = JSONObject(connectionReportJson("0.3.0", "26.3.27", 36, 6, history, library.subscriptions, null)),
            engine = engine,
            checks = JSONArray().put(targetCheckJson(TargetCheck("www.gstatic.com", "https", CheckPath.Vpn, ProbeOutcome.Passed, 420,
                dnsMs = 30, dnsIpv4 = 1, tcpMs = 80, family = ReportIp.IPv4, tlsMs = 150, tlsVersion = "TLSv1.3",
                waitMs = 90, status = 204, protocol = "h2"))),
            sites = sites,
            collection = collectionJson(CollectionEnd.Timer, 60_000),
        )
    }

    @Test fun reportKeepsTroubleshootingDataWithoutAccessSecrets() {
        val library = library()
        val text = diagnosticReport(parts(library), ReportRedactor.forLibrary(library))
        val report = JSONObject(text)
        assertEquals(DIAGNOSTIC_SCHEMA, report.getInt("schemaVersion"))
        for (secret in secrets) assertFalse("report keeps $secret", text.contains(secret, ignoreCase = true))
        val summary = report.getJSONArray("summary").join("\n")
        assertTrue(summary, summary.contains("Profile 1 of 2"))
        assertTrue(summary, summary.contains("tcp/reality"))
        assertTrue(summary, summary.contains("blocked.example.net:443 timeout x2"))
        assertTrue(summary, summary.contains("Check www.gstatic.com via Vpn: Passed HTTP 204"))
        assertTrue(summary, summary.contains("2.4 MB down"))
        assertTrue(summary, summary.contains("Rejected profiles"))
        val profiles = report.getJSONObject("profiles")
        assertEquals(1, profiles.getInt("selected"))
        assertFalse(profiles.getJSONArray("items").getJSONObject(0).has("label"))
        assertFalse(text, text.contains(" Reality\""))
        val rejected = profiles.getJSONArray("rejected")
        assertEquals(listOf("unsupported_profile", "invalid_profile"),
            (0 until rejected.length()).map { rejected.getJSONObject(it).getString("issue") })
        val source = report.getJSONArray("subscriptions").getJSONObject(0)
        assertEquals("ok", source.getString("lastResult"))
        assertEquals("0123456789abcdef0123456789abcdef", source.getString("supportId"))
        assertEquals("28015b54ce4049a37bbce34396978480e2b7caa6", report.getJSONObject("app").getString("coreCommit"))
        assertEquals(10, source.getInt("ageMinutes"))
        assertEquals(1, report.getJSONObject("tunnel").getInt("reconnects"))
        assertEquals(2, report.getJSONObject("tunnel").getInt("excludedApps"))
        assertTrue(summary, summary.contains("apps without VPN 2"))
        assertFalse(tunnelJson(TunnelState(), ConnectionHistory(), null).has("excludedApps"))
        assertEquals("Timer", report.getJSONObject("collection").getString("end"))
        assertEquals("TLSv1.3", report.getJSONArray("checks").getJSONObject(0).getJSONObject("tls").getString("version"))
        assertNotNull(report.getJSONObject("connection").getJSONArray("events"))
    }

    @Test fun oversizedReportDropsOldestEngineLogLinesFirst() {
        val library = library()
        val text = diagnosticReport(parts(library, engineLog = 4000), ReportRedactor.forLibrary(library))
        assertTrue(text.toByteArray().size <= DIAGNOSTIC_MAX_BYTES)
        val engine = JSONObject(text).getJSONObject("engine")
        assertTrue(engine.getBoolean("trimmedForSize"))
        val log = engine.getJSONArray("log")
        assertTrue(log.length() in 1 until 4000)
        assertTrue(log.getJSONObject(log.length() - 1).getString("text").contains("attempt 4000 "))
    }

    @Test fun redactorRemovesStoredAccessDataAndGenericSecrets() {
        val library = library()
        val redactor = ReportRedactor.forLibrary(library)
        val text = (secrets - "vless://").joinToString(" | ") + " | f81d4fae-7dec-11d0-a765-00a0c91e6bf6 | tcp/tls via www.example.com"
        val out = redactor.text(text)
        for (secret in secrets - "vless://" + "f81d4fae-7dec-11d0-a765-00a0c91e6bf6") {
            assertFalse("kept $secret in $out", out.contains(secret, ignoreCase = true))
        }
        assertTrue(out, out.endsWith("tcp/tls via www.example.com"))
        assertEquals("""{"a":"<url>","b":"<uuid>"}""",
            ReportRedactor(emptyList()).text("""{"a":"https://x.test/p?q=1","b":"$uuid"}"""))
        assertEquals("plain words and none stay", ReportRedactor(listOf("none", "ab")).text("plain words and none stay"))
        val escaped = """{"u":"${subscription.replace("/", "\\/")}","p":"\/sub\/path"}"""
        val unescaped = ReportRedactor.forLibrary(library()).json(escaped)
        assertFalse(unescaped, unescaped.contains("delivery.fixture.test") || unescaped.contains("fixture-private-marker"))
        assertEquals("/sub/path", JSONObject(unescaped).getString("p"))
        val named = ReportRedactor(ReportRedactor.linkSecrets("vless://$uuid@vpn.fixture.test:443?type=tcp&security=tls&sni=cover.fixture.online"))
        assertEquals("online shop.fixture.online", named.text("online shop.fixture.online"))
        val quick = ReportRedactor(ReportRedactor.linkSecrets("hysteria2://$uuid@quick.fixture.test:443/?alpn=h3&sni=cover.fixture.online#Quick"))
        assertEquals("<redacted> <redacted> <redacted> h3", quick.text("$uuid quick.fixture.test cover.fixture.online h3"))
        assertEquals("open <url>", ReportRedactor(emptyList()).text("open hy2://$uuid@quick.fixture.test:443/?alpn=h3"))
        val flagged = ReportRedactor(ReportRedactor.linkSecrets("vless://$uuid@vpn.fixture.test:443?security=reality&support-x25519mlkem768=true"))
        assertEquals("""{"vpn":true}""", flagged.text("""{"vpn":true}"""))
        assertEquals("28015b54ce4049a37bbce34396978480e2b7caa6",
            ReportRedactor(emptyList()).text("28015b54ce4049a37bbce34396978480e2b7caa6", setOf("28015b54ce4049a37bbce34396978480e2b7caa6")))
    }

    @Test fun harmlessLinkValuesKeepTheReportReadable() {
        val url = "https://delivery.fixture.test/sub/0f1e2d3c4b5a6978?raw=true&cache=false&limit=2500000&view=port&token=fixture-private-marker"
        val library = library().let { it.copy(subscriptions = it.subscriptions.map { source -> source.copy(url = url) }) }
        val text = diagnosticReport(parts(library), ReportRedactor.forLibrary(library))
        val report = JSONObject(text)
        val network = report.getJSONObject("network").getJSONObject("underlying")
        assertEquals(true, network.get("validated"))
        assertEquals(false, network.get("ipv6DefaultRoute"))
        assertEquals(2_500_000, report.getJSONObject("engine").getJSONArray("sessions").getJSONObject(0).getInt("bytesDown"))
        assertEquals(443, report.getJSONObject("sites").getJSONArray("hosts").getJSONObject(0).getInt("port"))
        val summary = report.getJSONArray("summary").join("\n")
        assertTrue(summary, summary.contains("IPv4 true · IPv6 false"))
        for (secret in secrets + "0f1e2d3c4b5a6978") assertFalse("report keeps $secret", text.contains(secret, ignoreCase = true))
    }

    @Test fun redactorCleansNestedAndEscapedValues() {
        val library = library().let { it.copy(subscriptions = it.subscriptions.map { source ->
            source.copy(url = "$subscription&key=pa%2Fss%22word") }) }
        val redactor = ReportRedactor.forLibrary(library)
        val inner = JSONObject().put("url", subscription).put("deep", JSONObject().put("id", uuid).toString()).toString()
        val unicode = "vpn.fixture.test".map { "\\u%04x".format(it.code) }.joinToString("")
        val input = JSONObject()
            .put("parts", JSONArray().put("https://").put(JSONObject().put("host", "delivery.fixture.test")
                .put("path", JSONArray().put("sub").put("0f1e2d3c4b5a69788796a5b4c3d2e1f0"))).put("token=fixture-private-marker"))
            .put("embedded", inner)
            .put("slashes", subscription.replace("/", "\\/"))
            .put("unicode", unicode)
            .put("quoted", "key pa/ss\"word")
            .put("line", "failed\\n$uuid")
            .put("errors", JSONObject().put("vpn.fixture.test", 1).put("cover.fixture.test", 2).put("probe_failed", 3))
            .put(shortId, JSONObject().put("kept", true))
        // The parser also resolves escapes in the report itself.
        val text = redactor.json(input.toString().replace("fixture-private", "\\u0066ixture-private"))
        val out = JSONObject(text)
        for (secret in secrets - "vless://" + listOf("pa/ss", "\\u0076", "\\/")) {
            assertFalse("kept $secret in $text", text.contains(secret, ignoreCase = true))
        }
        val errors = out.getJSONObject("errors")
        assertEquals(setOf("<redacted>", "<redacted> 2", "probe_failed"), errors.keys().asSequence().toSet())
        assertEquals(3, errors.getInt("<redacted>") + errors.getInt("<redacted> 2"))
        assertEquals("<redacted>", out.getString("unicode"))
        assertEquals("sub", out.getJSONArray("parts").getJSONObject(1).getJSONArray("path").getString(0))
        assertTrue(out.getJSONObject("<redacted>").getBoolean("kept"))
    }

    @Test fun unreadableReportIsCleanedAsText() {
        val out = ReportRedactor(listOf("2500000", "vpn.fixture.test"))
            .json("""{"bytes":2500000,"host":"vpn.fixture.test","id":"$uuid","url":"https:\/\/x.test\/p" """)
        assertEquals("""{"bytes":<redacted>,"host":"<redacted>","id":"<uuid>","url":"<url>" """, out)
    }

    @Test fun rejectedProfilesSurviveStorage() {
        val library = library()
        assertEquals(listOf(RejectedProfile("Legacy gRPC", "unsupported", "unsupported_profile")),
            library.subscriptions.single().rejected)
        assertEquals(library, decodeLibrary(library.encode()))
        val source = library.subscriptions.single()
        val cleared = library.replace(source, source.profiles.map { it.copy(id = it.id.substringAfter('/')) }, rejected = emptyList())
        assertTrue(cleared.subscriptions.single().rejected.isEmpty())
        val noted = library.noteRejected(source, listOf(RejectedProfile("A", "xhttp", "unsupported_profile")))
        assertEquals("A", noted.subscriptions.single().rejected.single().name)
        val legacy = JSONObject(String(library.encode())).apply {
            getJSONArray("subscriptions").getJSONObject(0).remove("rejected")
        }.toString().toByteArray()
        assertTrue(decodeLibrary(legacy).subscriptions.single().rejected.isEmpty())
    }

    @Test fun dnsServersHideUnknownPublicAddresses() {
        assertEquals("1.1.1.1 (Cloudflare)", dnsServerLabel(InetAddress.getByName("1.1.1.1")))
        assertEquals("192.168.1.1", dnsServerLabel(InetAddress.getByName("192.168.1.1")))
        assertEquals("other public IPv4", dnsServerLabel(InetAddress.getByName("203.0.113.53")))
        assertEquals("other public IPv6", dnsServerLabel(InetAddress.getByName("2001:db8::53")))
        assertEquals("carrier-grade NAT IPv4", dnsServerLabel(InetAddress.getByName("100.64.0.1")))
        assertEquals("unique-local IPv6", dnsServerLabel(InetAddress.getByName("fd00::1")))
        assertEquals("dns.google", privateDnsLabel("DNS.Google"))
        assertEquals("custom", privateDnsLabel("abc123.dns.nextdns.io"))
        assertNull(privateDnsLabel(null))
    }

    @Test fun targetChecksMeasureEachPhaseAndFamily() = runBlocking {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(TEST_HOST).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(503))
            val url = server.url("/check").newBuilder().host(TEST_HOST).build().toString()
            val closed = ServerSocket(0).use { it.localPort }
            val builder = {
                OkHttpClient.Builder().dns(object : Dns {
                    override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
                }).sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
            }
            val clock = AtomicLong()::incrementAndGet
            val passed = checkTarget(builder(), CheckTarget(url, 204), CheckPath.Vpn, clock)
            assertEquals(ProbeOutcome.Passed, passed.outcome)
            assertEquals(TEST_HOST, passed.host)
            assertEquals(ReportIp.IPv4, passed.family)
            assertEquals(1, passed.dnsIpv4)
            assertEquals(204, passed.status)
            assertNotNull(passed.tcpMs)
            assertNotNull(passed.tlsMs)
            assertNotNull(passed.tlsVersion)
            assertNotNull(passed.waitMs)
            val wrong = checkTarget(builder(), CheckTarget(url, 204), CheckPath.Vpn, clock)
            assertEquals(ProbeOutcome.Http, wrong.outcome)
            assertEquals(503, wrong.status)
            val refused = checkTarget(builder(), CheckTarget("https://$TEST_HOST:$closed/", 204), CheckPath.Direct, clock)
            assertEquals(ProbeOutcome.Socket, refused.outcome)
            assertEquals(1, refused.connectFailures)
            assertNull(refused.status)
            val json = targetCheckJson(passed).toString()
            assertFalse(json, json.contains("/check") || json.contains("127.0.0.1"))
        }
    }

    private companion object {
        const val TEST_HOST = "diagnostic.example.test"
    }
}
