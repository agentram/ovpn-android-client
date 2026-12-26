package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.URLEncoder
import org.json.JSONObject

class SubscriptionsTest {
    @Test fun acceptsHttpsAndRejectsCredentialsFragmentsOrMalformedPorts() {
        assertEquals("example.test", subscriptionUrl("https://example.test/sub/token")?.host)
        for (url in listOf(
            "http://example.test/sub/token", "https://user@example.test", "https://example.test#secret",
            "https://example.test:0", "https://example.test:70000", "https:/missing-host",
        )) assertNull(subscriptionUrl(url))
    }

    @Test fun readsTheLinkOfTheAccessPage() {
        fun offer(url: String) = offeredUrl("xraykeeper://add?url=" + URLEncoder.encode(url, "UTF-8"))
        val url = offer("https://example.test:8443/sub/token?a=1&b=%20")
        assertEquals("https://example.test:8443/sub/token?a=1&b=%20", url.toString())
        assertEquals("example.test:8443", url?.server)
        assertEquals("example.test", offer("https://example.test/sub/token")?.server)
        assertEquals("xn--e1afmkfd.example.test", offer("https://xn--e1afmkfd.example.test/sub")?.server)
        for (other in listOf(
            "http://example.test/sub/token", "https://user@example.test/", "https://example.test/#secret", "vless://fixture",
            "OT1:https://example.test#secret", "xraykeeper://add?url=https://example.test/", "file:///data", "", " https://example.test/",
        )) assertNull(other, offer(other))
        for (link in listOf(
            "xraykeeper://add", "xraykeeper://add?url=", "xraykeeper://other?url=https%3A%2F%2Fexample.test%2F",
            "xraykeeper://add?url=https%3A%2F%2Fexample.test%2F&url=https%3A%2F%2Fother.example.test%2F",
            "xraykeeper://add?url=https%3A%2F%2Fexample.test%2F#more", "xraykeeper://add?name=x&url=https%3A%2F%2Fexample.test%2F",
            "xraykeeper://add?url=%zz", "https://example.test/sub/token",
            "xraykeeper://add?url=https%3A%2F%2Fexample.test%2F" + "a".repeat(8192),
        )) assertNull(link, offeredUrl(link))
    }

    @Test fun readsACompleteHttpsSubscription() = https { server, url, client ->
        server.enqueue(MockResponse().setBody("fixture"))
        assertEquals("fixture", runBlocking { client.fetch(url) })
        assertEquals("text/plain; links=hysteria2", server.takeRequest().getHeader("Accept"))
    }

    @Test fun reportsRedirectWithoutFollowingIt() = https { server, url, client ->
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/redirected")))
        assertFailure("subscription_redirect") { client.fetch(url) }
        assertEquals(1, server.requestCount)
    }

    @Test fun reportsAnUnavailableSnapshot() = https { server, url, client ->
        server.enqueue(MockResponse().setResponseCode(404))
        assertFailure("subscription_unavailable") { client.fetch(url) }
    }

    @Test fun onlyAnExplicitManagedStateCanClearSavedProfiles() = https { server, url, client ->
        server.enqueue(MockResponse().setResponseCode(410))
        assertFailure("subscription_unavailable") { client.download(url).text ?: "" }
        server.enqueue(MockResponse().setResponseCode(410).setHeader("OVPN-Subscription-State", "disabled"))
        assertFailure("subscription_disabled") { client.download(url).text ?: "" }
        server.enqueue(MockResponse().setResponseCode(204).setHeader("OVPN-Subscription-State", "empty"))
        assertNull(runBlocking { client.download(url) }.text)
    }

    @Test fun readsWhyAManagedListIsEmptyAndWhatIsLeft() = https { server, url, client ->
        fun empty(reason: String?) = MockResponse().setResponseCode(204).setHeader("OVPN-Subscription-State", "empty")
            .apply { reason?.let { setHeader("OVPN-Subscription-Reason", it) } }
        for (reason in listOf(ACCESS_EXPIRED, ACCESS_QUOTA)) {
            server.enqueue(empty(reason))
            val download = runBlocking { client.download(url) }
            assertNull(download.text)
            assertEquals(reason, download.access?.state)
        }
        // Without a known reason the list is simply empty, as from an older server.
        for (reason in listOf(null, "other")) {
            server.enqueue(empty(reason))
            assertNull(runBlocking { client.download(url) }.access)
        }
        server.enqueue(MockResponse().setBody("fixture").setHeader("OVPN-Subscription-Reason", "expired")
            .setHeader("Subscription-Userinfo", "upload=0; download=40; total=100; expire=1800604800"))
        val active = runBlocking { client.download(url) }
        assertEquals("fixture", active.text)
        assertEquals(AccessStatus(null, 1_800_604_800_000L, 40, 100), active.access)
    }

    @Test fun rejectsOversizedStreamingResponseWithoutAContentLength() = https { server, url, client ->
        val content = "a".repeat(1024 * 1024 + 4096)
        server.enqueue(MockResponse().setChunkedBody(content, 64 * 1024))
        assertFailure("too_large") { client.fetch(url) }
    }

    @Test fun rejectsAnUntrustedPeer() = https { server, url, _ ->
        server.enqueue(MockResponse().setBody("not trusted"))
        assertFailure("subscription_tls") { SubscriptionClient().fetch(url) }
    }

    @Test fun activationUsesAnHttpsOriginAndPostsSecretsInTheBody() {
        val secret = newSession()
        val receipt = newSession()
        assertNull(inviteCode("OT1:http://example.test#$secret"))
        assertNull(inviteCode("OT1:https://example.test/path#$secret"))
        assertNull(inviteCode("OT1:https://example.test#short"))
        https { server, url, client ->
            val invite = checkNotNull(inviteCode("OT1:${url.newBuilder().encodedPath("/").build()}#$secret"))
            server.enqueue(MockResponse().setResponseCode(204))
            runBlocking { client.activate(invite, receipt) }
            val request = server.takeRequest()
            assertNull(request.getHeader("Authorization"))
            assertEquals("POST", request.method)
            assertEquals("/activate", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals(secret, body.getString("code"))
            assertEquals(receipt, body.getString("session"))
            assertTrue(invite.deviceUrl(receipt).encodedPath.startsWith("/device/"))
            assertEquals(receipt, invite.deviceUrl(receipt).pathSegments.last())
            server.enqueue(MockResponse().setResponseCode(404))
            assertFailure("code_unavailable") { client.activate(invite, receipt); "" }
        }
    }

    private fun https(block: (MockWebServer, HttpUrl, SubscriptionClient) -> Unit) {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        MockWebServer().use { server ->
            // Isolate each TLS exchange and keep streaming deterministic.
            server.protocols = listOf(Protocol.HTTP_1_1)
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)
            val url = server.url("/sub/fixture").newBuilder().host("127.0.0.1").build()
            val client = SubscriptionClient(OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build())
            block(server, url, client)
        }
    }

    private fun assertFailure(code: String, request: suspend () -> String) {
        val error = assertThrows(TunnelIssue::class.java) { runBlocking { request() } }
        assertEquals(code, error.code)
    }
}
