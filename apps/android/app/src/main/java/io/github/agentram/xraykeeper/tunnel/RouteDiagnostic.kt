package io.github.agentram.xraykeeper.tunnel

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.os.CancellationSignal
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal enum class DiagnosticOutcome { Passed, Failed, Unavailable, RouteChanged }
internal enum class DiagnosticStage { Dns, Tcp, Tls, Http }

internal data class DiagnosticStep(
    val stage: DiagnosticStage, val outcome: ProbeOutcome, val durationMs: Long, val certificate: CertificateIssue? = null,
)
internal data class DiagnosticTrace(
    val steps: List<DiagnosticStep> = emptyList(),
    val status: Int? = null,
    val protocol: ProbeProtocol? = null,
)

internal enum class PrivateDnsState { StrictActive, StrictInactive, OpportunisticActive, InactiveOrOff }
internal enum class DnsResult { Answered, NoAnswer, Timeout, Deadline, Route, ResolverError }
internal data class DnsRetry(val result: DnsResult, val durationMs: Long)

internal data class DiagnosticLink(
    val ipv4: Boolean,
    val ipv6: Boolean,
    val mtu: Int?,
    val privateDns: PrivateDnsState,
    val dnsIpv4: Boolean,
    val dnsIpv6: Boolean,
)
internal data class RouteDiagnostic(
    val time: Instant,
    val transport: ReportTransport,
    val attempt: Int?,
    val engineRunning: Boolean,
    val outcome: DiagnosticOutcome,
    val link: DiagnosticLink? = null,
    val trace: DiagnosticTrace = DiagnosticTrace(),
    val network: ConnectionNetwork = ConnectionNetwork.Unknown,
    val phase: Phase = Phase.Idle,
    val engineRun: Int? = null,
    val endpointFamily: ReportIp? = null,
    val dnsRetry: DnsRetry? = null,
)

// Each successful native start has a distinct identity, even when the TUN and profile are reused.
internal class DiagnosticRoute(
    val interfaceName: String,
    val attempt: Int,
    val engineRun: Int,
    val endpointFamily: ReportIp,
)

internal suspend fun <T> whileRouteCurrent(
    routes: StateFlow<DiagnosticRoute?>,
    route: DiagnosticRoute,
    measure: suspend () -> T,
): T? = coroutineScope {
    if (routes.value !== route) return@coroutineScope null
    val changed = async { routes.first { it !== route } }
    val measurement = async { measure() }
    try {
        select<T?> {
            changed.onAwait { null }
            measurement.onAwait { result -> result.takeIf { routes.value === route } }
        }
    } finally {
        measurement.cancel()
        changed.cancel()
    }
}

internal suspend fun diagnoseRoute(
    cm: ConnectivityManager,
    routes: StateFlow<DiagnosticRoute?>,
    route: DiagnosticRoute?,
    state: TunnelState,
): RouteDiagnostic {
    val transport = if (state.profileId == null) ReportTransport.Unknown else state.transport
    val report = RouteDiagnostic(Instant.now(), transport, route?.attempt, route != null, DiagnosticOutcome.Unavailable,
        network = state.network, phase = state.phase, engineRun = route?.engineRun, endpointFamily = route?.endpointFamily)
    if (route == null) return report
    return whileRouteCurrent(routes, route) {
        val vpn = vpnNetwork(cm, route.interfaceName) ?: return@whileRouteCurrent report
        val properties = vpnLinkProperties(cm, vpn, route.interfaceName) ?: return@whileRouteCurrent report
        val defaultRoutes = properties.routes.filter { it.isDefaultRoute }
        val link = DiagnosticLink(
            defaultRoutes.any { it.destination.address is Inet4Address },
            defaultRoutes.any { it.destination.address is Inet6Address },
            properties.mtu.takeIf { it in 68..65535 },
            privateDnsState(properties.privateDnsServerName != null, properties.isPrivateDnsActive),
            properties.dnsServers.any { it is Inet4Address },
            properties.dnsServers.any { it is Inet6Address },
        )
        val trace = measureHttps(vpnHttpBuilder(vpn), PRIMARY_PROBE_URL, SystemClock::elapsedRealtime)
        fun routeConfirmed() = vpnLinkProperties(cm, vpn, route.interfaceName) != null
        val changed = report.copy(outcome = DiagnosticOutcome.RouteChanged)
        if (!routeConfirmed()) return@whileRouteCurrent changed
        val dnsRetry = if (trace.steps.lastOrNull()?.let { it.stage == DiagnosticStage.Dns && it.outcome != ProbeOutcome.Passed } == true) {
            retryVpnDns(vpn, PRIMARY_PROBE_URL.toHttpUrl().host)
        } else null
        if (!routeConfirmed()) changed else report.copy(
            link = link, trace = trace, dnsRetry = dnsRetry,
            outcome = if (trace.status == 204) DiagnosticOutcome.Passed else DiagnosticOutcome.Failed,
        )
    } ?: report.copy(outcome = DiagnosticOutcome.RouteChanged)
}

internal fun privateDnsState(strict: Boolean, active: Boolean) = when {
    strict && active -> PrivateDnsState.StrictActive
    strict -> PrivateDnsState.StrictInactive
    active -> PrivateDnsState.OpportunisticActive
    else -> PrivateDnsState.InactiveOrOff
}

internal fun dnsAnswer(available: Boolean, rcode: Int) = when {
    rcode == 0 && available -> DnsResult.Answered
    rcode == 0 || rcode == 3 -> DnsResult.NoAnswer
    else -> DnsResult.ResolverError
}

private fun dnsError(error: DnsResolver.DnsException) = when ((error.cause as? ErrnoException)?.errno) {
    OsConstants.ETIMEDOUT -> DnsResult.Timeout
    OsConstants.ENETUNREACH, OsConstants.EHOSTUNREACH, OsConstants.ENETDOWN -> DnsResult.Route
    else -> DnsResult.ResolverError
}

// Preserve the original system lookup in the HTTPS trace. A negative JVM
// cache result has no reliable cause, so label this as a separate VPN query.
// DnsResolver.query documents a bitmask, but the SDK annotation is not a flag IntDef.
@SuppressLint("WrongConstant")
private suspend fun retryVpnDns(vpn: Network, host: String): DnsRetry {
    val start = SystemClock.elapsedRealtime()
    val outcome = withTimeoutOrNull(3000) {
        suspendCancellableCoroutine { result ->
            val cancellation = CancellationSignal()
            result.invokeOnCancellation { cancellation.cancel() }
            DnsResolver.getInstance().query(
                vpn, host, DnsResolver.FLAG_NO_CACHE_LOOKUP or DnsResolver.FLAG_NO_CACHE_STORE,
                Executor { it.run() }, cancellation,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                        result.resume(dnsAnswer(answer.isNotEmpty(), rcode))
                    }

                    override fun onError(error: DnsResolver.DnsException) = result.resume(dnsError(error))
                },
            )
        }
    } ?: DnsResult.Deadline
    return DnsRetry(outcome, SystemClock.elapsedRealtime() - start)
}

internal suspend fun measureHttps(
    builder: OkHttpClient.Builder,
    url: String,
    clock: () -> Long,
): DiagnosticTrace {
    val trace = RouteEvents(clock)
    val http = builder.eventListener(trace)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    return try {
        withTimeoutOrNull(9000) {
            suspendCancellableCoroutine { result ->
                val call = http.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build())
                result.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        result.resume(trace.finish(if (call.isCanceled()) ProbeOutcome.Timeout else probeOutcome(e), certificate = certificateIssue(e)))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        result.resume(response.use {
                            trace.finish(if (it.code == 204) ProbeOutcome.Passed else ProbeOutcome.Http,
                                it.code, reportProtocol(it.protocol))
                        })
                    }
                })
            }
        } ?: trace.finish(ProbeOutcome.Timeout)
    } finally {
        closeProbeConnections(http.connectionPool)
    }
}

// Keep only one measurement per phase. EventListener supplies boundaries on
// the actual HTTPS call, including the TCP/TLS boundary inside OkHttp.
private class RouteEvents(private val clock: () -> Long) : EventListener() {
    private var stage = DiagnosticStage.Dns
    private var started = clock()
    private val steps = linkedMapOf<DiagnosticStage, DiagnosticStep>()

    override fun dnsStart(call: Call, domainName: String) = begin(DiagnosticStage.Dns)

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) =
        advance(DiagnosticStage.Tcp)

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) =
        begin(DiagnosticStage.Tcp)

    override fun secureConnectStart(call: Call) = advance(DiagnosticStage.Tls)

    override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) = advance(DiagnosticStage.Http)

    @Synchronized
    private fun begin(next: DiagnosticStage) {
        stage = next
        started = clock()
    }

    @Synchronized
    private fun advance(next: DiagnosticStage) {
        record(ProbeOutcome.Passed)
        begin(next)
    }

    @Synchronized
    fun finish(outcome: ProbeOutcome, status: Int? = null, protocol: ProbeProtocol? = null,
               certificate: CertificateIssue? = null): DiagnosticTrace {
        record(outcome, certificate)
        return DiagnosticTrace(steps.values.toList(), status, protocol)
    }

    private fun record(outcome: ProbeOutcome, certificate: CertificateIssue? = null) {
        steps[stage] = DiagnosticStep(stage, outcome, (clock() - started).coerceIn(0, 60_000),
            certificate.takeIf { stage == DiagnosticStage.Tls && outcome == ProbeOutcome.Tls })
    }
}
