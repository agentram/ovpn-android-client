package io.github.agentram.xraykeeper.tunnel

import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** A network under the VPN. [allow] keeps a socket out of the VPN of this app. */
internal class Carrier(val network: Network, private val allow: (Int) -> Boolean) {
    override fun equals(other: Any?) = other is Carrier && other.network == network
    override fun hashCode() = network.hashCode()

    fun protect(socket: Int): Boolean = runCatching {
        allow(socket) && ParcelFileDescriptor.fromFd(socket).use {
            network.bindSocket(it.fileDescriptor)
            true
        }
    }.getOrDefault(false)
}

internal suspend fun resolveEndpoint(network: Network, host: String): List<String> {
    if (InetAddresses.isNumericAddress(host)) return listOf(host)
    return withTimeoutOrNull(6000) {
        suspendCancellableCoroutine { result ->
            val cancel = CancellationSignal()
            result.invokeOnCancellation { cancel.cancel() }
            DnsResolver.getInstance().query(
                network, host, DnsResolver.FLAG_EMPTY, Executor { it.run() }, cancel,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                        result.resume(
                            answer.filterNot { it.isAnyLocalAddress || it.isMulticastAddress || it.isLinkLocalAddress }
                                .mapNotNull { it.hostAddress }.distinct(),
                        )
                    }

                    override fun onError(error: DnsResolver.DnsException) = result.resume(emptyList())
                },
            )
        }
    } ?: emptyList()
}

internal fun vpnLinkProperties(cm: ConnectivityManager, vpn: Network, interfaceName: String): LinkProperties? {
    if (cm.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return null
    return cm.getLinkProperties(vpn)?.takeIf { it.interfaceName == interfaceName }
}

internal suspend fun vpnNetwork(cm: ConnectivityManager, interfaceName: String): Network? = withTimeoutOrNull(3000) {
    while (true) {
        @Suppress("DEPRECATION") // Select our TUN by its actual interface, never by the default route.
        val network = cm.allNetworks.firstOrNull {
            vpnLinkProperties(cm, it, interfaceName) != null
        }
        if (network != null) return@withTimeoutOrNull network
        delay(100)
    }
    @Suppress("UNREACHABLE_CODE")
    null
}

internal const val PRIMARY_PROBE_URL = "https://www.gstatic.com/generate_204"

internal suspend fun checkTunnel(vpn: Network): List<ProbeResult> {
    // Use VPN-bound DNS and sockets for both destinations. A vanished VPN fails the
    // checks rather than routing them through Android's default network.
    val http = vpnHttpBuilder(vpn)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    return try {
        coroutineScope {
            listOf(
                async { checkHTTPS(http, ProbeTarget.Primary, PRIMARY_PROBE_URL) },
                async { checkHTTPS(http, ProbeTarget.Secondary, "https://cp.cloudflare.com/generate_204") },
            ).awaitAll()
        }
    } finally {
        closeProbeConnections(http.connectionPool)
    }
}

internal suspend fun closeProbeConnections(pool: ConnectionPool) {
    // Closing an idle TLS socket can perform network I/O on Android.
    withContext(NonCancellable + Dispatchers.IO) { pool.evictAll() }
}

private suspend fun checkHTTPS(http: OkHttpClient, target: ProbeTarget, url: String): ProbeResult =
    suspendCancellableCoroutine { result ->
        val started = SystemClock.elapsedRealtime()
        val call = http.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build())
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val outcome = probeOutcome(e)
                result.resume(ProbeResult(target, outcome, SystemClock.elapsedRealtime() - started,
                    certificate = if (outcome == ProbeOutcome.Tls) certificateIssue(e) else null))
            }

            override fun onResponse(call: Call, response: Response) {
                val probe = response.use {
                    val outcome = if (it.code == 204) ProbeOutcome.Passed else ProbeOutcome.Http
                    ProbeResult(target, outcome, SystemClock.elapsedRealtime() - started, it.code, reportProtocol(it.protocol))
                }
                result.resume(probe)
            }
        })
    }

internal fun reportProtocol(protocol: Protocol): ProbeProtocol? = when (protocol) {
    Protocol.HTTP_1_0, Protocol.HTTP_1_1 -> ProbeProtocol.Http1
    Protocol.HTTP_2, Protocol.H2_PRIOR_KNOWLEDGE -> ProbeProtocol.Http2
    else -> null
}

internal fun vpnHttpBuilder(vpn: Network): OkHttpClient.Builder = OkHttpClient.Builder()
    .socketFactory(vpn.socketFactory)
    .dns(object : Dns {
        override fun lookup(hostname: String) = vpn.getAllByName(hostname).toList()
    })
