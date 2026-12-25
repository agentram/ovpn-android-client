package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

class TunnelNetworkTest {
    @Test fun reportOnlyNamesHttp1AndHttp2ForTheEmbeddedProbe() {
        assertEquals(ProbeProtocol.Http1, reportProtocol(Protocol.HTTP_1_1))
        assertEquals(ProbeProtocol.Http2, reportProtocol(Protocol.HTTP_2))
        assertNull(reportProtocol(Protocol.QUIC))
    }

    @Test fun closingProbeConnectionsDoesNotCloseSocketsOnTheCaller() {
        val caller = Thread.currentThread()
        val closedBy = AtomicReference<Thread>()
        val socket = object : Socket() {
            override fun close() {
                closedBy.compareAndSet(null, Thread.currentThread())
                super.close()
            }
        }
        val client = OkHttpClient.Builder().socketFactory(object : SocketFactory() {
            override fun createSocket(): Socket = socket
            override fun createSocket(host: String, port: Int): Socket = error("unexpected connected socket")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("unexpected connected socket")
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
                error("unexpected connected socket")
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
                error("unexpected connected socket")
        }).build()
        MockWebServer().use { server ->
            val host = "127.0.0.1"
            server.start(InetAddress.getByName(host), 0)
            server.enqueue(MockResponse().setResponseCode(204))
            val url = server.url("/generate_204").newBuilder().host(host).build()
            client.newCall(Request.Builder().url(url).build()).execute().use {
                assertEquals(204, it.code)
            }
            assertEquals(1, client.connectionPool.idleConnectionCount())
            runBlocking { closeProbeConnections(client.connectionPool) }
            assertEquals(0, client.connectionPool.connectionCount())
            assertNotNull(closedBy.get())
            assertNotSame(caller, closedBy.get())
        }
    }
}
