package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal data class CheckTarget(val url: String, val expectedStatus: Int)

/** Fixed public endpoints. Their names, not URLs, appear in the report. */
internal val DIAGNOSTIC_TARGETS = listOf(
    CheckTarget(PRIMARY_PROBE_URL, 204),
    CheckTarget("https://cp.cloudflare.com/generate_204", 204),
    CheckTarget("https://www.apple.com/library/test/success.html", 200),
)

internal enum class CheckPath { Vpn, Direct }

internal data class TargetCheck(
    val host: String,
    val scheme: String,
    val path: CheckPath,
    val outcome: ProbeOutcome,
    val totalMs: Long,
    val dnsMs: Long? = null,
    val dnsIpv4: Int = 0,
    val dnsIpv6: Int = 0,
    val tcpMs: Long? = null,
    val family: ReportIp? = null,
    val connectFailures: Int = 0,
    val tlsMs: Long? = null,
    val tlsVersion: String? = null,
    val waitMs: Long? = null,
    val status: Int? = null,
    val protocol: String? = null,
    val certificate: CertificateIssue? = null,
)

/** Runs every target on [builder]'s network. Each target gets its own connection. */
internal suspend fun checkTargets(
    builder: () -> OkHttpClient.Builder,
    path: CheckPath,
    clock: () -> Long,
    targets: List<CheckTarget> = DIAGNOSTIC_TARGETS,
): List<TargetCheck> = coroutineScope {
    targets.map { target -> async { checkTarget(builder(), target, path, clock) } }.awaitAll()
}

internal suspend fun checkTarget(
    builder: OkHttpClient.Builder,
    target: CheckTarget,
    path: CheckPath,
    clock: () -> Long,
): TargetCheck {
    val url = target.url.toHttpUrl()
    val events = TargetEvents(clock)
    val http = builder.eventListener(events)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    val base = TargetCheck(url.host, url.scheme, path, ProbeOutcome.Timeout, 0)
    return try {
        withTimeoutOrNull(9000) {
            suspendCancellableCoroutine { result ->
                val call = http.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build())
                result.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        val outcome = if (call.isCanceled()) ProbeOutcome.Timeout else probeOutcome(e)
                        result.resume(events.result(base.copy(outcome = outcome,
                            certificate = if (outcome == ProbeOutcome.Tls) certificateIssue(e) else null)))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        result.resume(response.use {
                            events.result(base.copy(
                                outcome = if (it.code == target.expectedStatus) ProbeOutcome.Passed else ProbeOutcome.Http,
                                status = it.code, protocol = protocolLabel(it.protocol),
                            ))
                        })
                    }
                })
            }
        } ?: events.result(base)
    } finally {
        closeProbeConnections(http.connectionPool)
    }
}

internal fun protocolLabel(protocol: Protocol): String = when (protocol) {
    Protocol.HTTP_1_0, Protocol.HTTP_1_1 -> "h1"
    Protocol.HTTP_2, Protocol.H2_PRIOR_KNOWLEDGE -> "h2"
    Protocol.HTTP_3 -> "h3"
    else -> "other"
}

private fun family(address: InetAddress?) = when (address) {
    is Inet4Address -> ReportIp.IPv4
    is Inet6Address -> ReportIp.IPv6
    else -> null
}

// Records phase durations of one call. Addresses are reduced to their family.
private class TargetEvents(private val clock: () -> Long) : EventListener() {
    private val started = clock()
    private var dnsStart: Long? = null
    private var dnsMs: Long? = null
    private var v4 = 0
    private var v6 = 0
    private var connectStart: Long? = null
    private var tcpMs: Long? = null
    private var family: ReportIp? = null
    private var failures = 0
    private var tlsStart: Long? = null
    private var tlsMs: Long? = null
    private var tlsVersion: String? = null
    private var requestEnd: Long? = null
    private var waitMs: Long? = null

    private fun elapsed(since: Long?) = since?.let { (clock() - it).coerceIn(0, 60_000) }

    @Synchronized override fun dnsStart(call: Call, domainName: String) { dnsStart = clock() }

    @Synchronized override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        dnsMs = elapsed(dnsStart)
        v4 = inetAddressList.count { it is Inet4Address }
        v6 = inetAddressList.count { it is Inet6Address }
    }

    @Synchronized override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectStart = clock()
    }

    @Synchronized override fun secureConnectStart(call: Call) {
        tcpMs = elapsed(connectStart)
        tlsStart = clock()
    }

    @Synchronized override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        tlsMs = elapsed(tlsStart)
        tlsVersion = handshake?.tlsVersion?.javaName
    }

    @Synchronized override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        if (tlsStart == null) tcpMs = elapsed(connectStart)
        family = family(inetSocketAddress.address)
    }

    @Synchronized override fun connectFailed(
        call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException,
    ) {
        failures++
        if (family == null) family = family(inetSocketAddress.address)
    }

    @Synchronized override fun requestHeadersEnd(call: Call, request: Request) { requestEnd = clock() }

    @Synchronized override fun responseHeadersStart(call: Call) { waitMs = elapsed(requestEnd) }

    @Synchronized fun result(base: TargetCheck) = base.copy(
        totalMs = (clock() - started).coerceIn(0, 60_000), dnsMs = dnsMs, dnsIpv4 = v4.coerceAtMost(99),
        dnsIpv6 = v6.coerceAtMost(99), tcpMs = tcpMs, family = family, connectFailures = failures.coerceAtMost(99),
        tlsMs = tlsMs, tlsVersion = tlsVersion?.takeIf { it.matches(Regex("[A-Za-z0-9.]{1,12}")) }, waitMs = waitMs,
    )
}

internal fun targetCheckJson(c: TargetCheck): JSONObject = JSONObject()
    .put("target", c.host).put("scheme", c.scheme).put("path", c.path.name).put("outcome", c.outcome.name)
    .put("totalMs", c.totalMs)
    .put("dns", JSONObject().put("durationMs", c.dnsMs).put("ipv4Answers", c.dnsIpv4).put("ipv6Answers", c.dnsIpv6))
    .put("tcp", JSONObject().put("durationMs", c.tcpMs).put("family", c.family?.name).put("failedAttempts", c.connectFailures))
    .put("tls", if (c.scheme == "https") JSONObject().put("durationMs", c.tlsMs).put("version", c.tlsVersion)
        .put("certificate", c.certificate?.name) else null)
    .put("http", JSONObject().put("status", c.status?.takeIf { it in 100..599 }).put("waitMs", c.waitMs)
        .put("protocol", c.protocol))
