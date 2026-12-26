package io.github.agentram.xraykeeper.tunnel

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import java.time.Instant
import org.json.JSONObject
import javax.net.ssl.SSLException

internal enum class ConnectionNetwork { Wifi, Mobile, Wired, Unknown }
internal enum class ReportTransport { Tls, Reality, XhttpPlain, XhttpEncrypted, XhttpReality, Hysteria2, Unknown }
internal enum class ReportStage { State, Tun, EndpointDns, Engine, Https, Restart }
internal enum class RestartReason { ProfileChanged, NetworkSelected, NetworkChanged, NetworkLost, ManualRetry, SettingsChanged, CheckFailed }
internal enum class ReportIp { IPv4, IPv6 }
internal enum class ProbeTarget { Primary, Secondary }
internal enum class ProbeOutcome { Passed, Dns, Tls, Timeout, Socket, Http, Io }
internal enum class CertificateIssue { Expired, NotYetValid, NoTrustAnchor }

internal fun certificateIssue(error: IOException): CertificateIssue? {
    for (cause in generateSequence<Throwable>(error) { it.cause }.take(12)) {
        when (cause) {
            is CertificateExpiredException -> return CertificateIssue.Expired
            is CertificateNotYetValidException -> return CertificateIssue.NotYetValid
            is CertPathValidatorException -> when (cause.reason) {
                CertPathValidatorException.BasicReason.EXPIRED -> return CertificateIssue.Expired
                CertPathValidatorException.BasicReason.NOT_YET_VALID -> return CertificateIssue.NotYetValid
                PKIXReason.NO_TRUST_ANCHOR -> return CertificateIssue.NoTrustAnchor
                else -> Unit
            }
        }
    }
    return null
}

internal enum class ProbeProtocol(val label: String) { Http1("h1"), Http2("h2") }

internal data class ProbeResult(
    val target: ProbeTarget, val outcome: ProbeOutcome, val latencyMs: Long, val status: Int? = null,
    val protocol: ProbeProtocol? = null, val certificate: CertificateIssue? = null,
)

internal fun probeOutcome(error: IOException) = when (error) {
    is UnknownHostException -> ProbeOutcome.Dns
    is SSLException -> ProbeOutcome.Tls
    is InterruptedIOException -> ProbeOutcome.Timeout
    is SocketException -> ProbeOutcome.Socket
    else -> ProbeOutcome.Io
}

internal fun reportTransport(transport: String?, link: String?) = when (transport) {
    "tls" -> ReportTransport.Tls
    "reality" -> ReportTransport.Reality
    "xhttp" -> when {
        link == null -> ReportTransport.Unknown
        link.substringBefore('#').substringAfter('?', "").split('&').contains("encryption=none") -> ReportTransport.XhttpPlain
        else -> ReportTransport.XhttpEncrypted
    }
    "xhttp-reality" -> ReportTransport.XhttpReality
    "hysteria2" -> ReportTransport.Hysteria2
    else -> ReportTransport.Unknown
}

internal data class ReportDetail(
    val stage: ReportStage, val attempt: Int? = null, val ip: ReportIp? = null,
    val check: Int? = null, val probe: ProbeResult? = null, val engineRun: Int? = null,
    val durationMs: Long? = null,
    val restartReason: RestartReason? = null,
    val previousNetwork: ConnectionNetwork? = null,
)

internal const val REPORT_MAX_BYTES = 8 * 1024
private const val REPORT_EVENTS = 40
private const val REPORT_PROFILES = 3

internal data class ReportEvent(
    val time: Instant,
    val phase: Phase,
    val network: ConnectionNetwork,
    val transport: ReportTransport,
    val issue: String?,
    val detail: ReportDetail? = null,
)

private val issueCodes = setOf(
    "profile_changed", "permission_denied", "permission_revoked", "foreground_failed", "tun_failed",
    "endpoint_dns", "network_missing", "socket_protection", "probe_failed", "engine_start",
    "engine_config", "engine_busy", "invalid_profile", "service_failed", "server_unreachable", "connect_timeout", "access_expired", "access_quota",
)

internal data class RecentProfileReport(
    val state: ReportEvent? = null,
    val attempt: ReportEvent? = null,
    val engineFailure: ReportEvent? = null,
    val checks: List<ReportEvent> = emptyList(),
    val diagnostic: RouteDiagnostic? = null,
)

// Used on the main thread. Profile IDs only index the bounded history in memory.
internal class ConnectionHistory {
    var events: List<ReportEvent> = emptyList()
        private set
    var eventsEvicted = 0
        private set
    private val profiles = linkedMapOf<String, RecentProfileReport>()
    var trafficTrace: TrafficTraceReport? = null
    var diagnosticWithoutProfile: RouteDiagnostic? = null
        private set

    fun recentProfiles(): List<RecentProfileReport> = profiles.values.toList().asReversed()

    fun recordDiagnostic(profileId: String?, diagnostic: RouteDiagnostic) {
        if (profileId == null) {
            diagnosticWithoutProfile = diagnostic
        } else {
            updateProfile(profileId) { it.copy(diagnostic = diagnostic) }
        }
    }

    fun record(profileId: String?, vararg batch: ReportEvent) {
        if (batch.isEmpty()) return
        val safe = batch.map { it.copy(issue = safeConnectionIssue(it.issue)) }
        for (event in safe) {
            if (events.lastOrNull()?.copy(time = event.time) != event) {
                if (events.size == REPORT_EVENTS) eventsEvicted++
                events = (events + event).takeLast(REPORT_EVENTS)
            }
        }
        if (profileId == null) return
        val checks = safe.filter { it.detail?.stage == ReportStage.Https }.takeLast(ProbeTarget.entries.size)
        updateProfile(profileId) { previous ->
            previous.copy(
                state = safe.lastOrNull { it.detail == null } ?: previous.state,
                attempt = safe.lastOrNull {
                    it.detail?.stage in attemptStages
                } ?: previous.attempt,
                engineFailure = safe.lastOrNull {
                    it.issue != null && (it.detail?.stage == ReportStage.Engine || it.issue in engineIssues)
                } ?: previous.engineFailure,
                checks = checks.ifEmpty { previous.checks },
            )
        }
    }

    private fun updateProfile(profileId: String, update: (RecentProfileReport) -> RecentProfileReport) {
        val previous = profiles.remove(profileId) ?: RecentProfileReport()
        profiles[profileId] = update(previous)
        if (profiles.size > REPORT_PROFILES) profiles.remove(profiles.keys.first())
    }
}

private val attemptStages = setOf(ReportStage.Tun, ReportStage.EndpointDns, ReportStage.Engine)
private val engineIssues = setOf("engine_start", "engine_config", "engine_busy")

internal fun safeConnectionIssue(issue: String?) = issue?.let { if (it in issueCodes) it else "unknown" }

internal val subscriptionIssues = setOf(
    "invalid_url", "no_compatible", "invalid_import", "too_large",
    "subscription_network", "subscription_tls", "subscription_http", "subscription_redirect",
    "subscription_unavailable", "subscription_disabled",
)

internal fun safeRefreshIssue(issue: String?): String? = issue?.let { if (it in subscriptionIssues) it else "unknown" }

internal fun connectionReport(app: String, core: String, sdk: Int, events: List<ReportEvent>,
    sources: List<Subscription> = emptyList(), issue: String? = null, build: Int? = null,
    recentProfiles: List<RecentProfileReport> = emptyList(),
    diagnosticWithoutProfile: RouteDiagnostic? = null,
    trafficTrace: TrafficTraceReport? = null,
): String = buildString {
    appendLine("XrayKeeper Tunnel · Connection report")
    val buildLabel = build?.takeIf { it in 1..2_100_000_000 }?.let { " (build $it)" }.orEmpty()
    appendLine("App: ${safeVersion(app)}$buildLabel · Engine: ${safeVersion(core)} · Android API: ${sdk.coerceIn(0, 999)}")
    for (source in sources.take(1)) {
        source.supportId?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }?.let { appendLine("Support ID: $it") }
        source.revision?.takeIf { it.matches(Regex("[a-f0-9]{16}")) }?.let { appendLine("Profile revision: $it") }
        if (source.updatedAt > 0) appendLine("Profiles updated: ${Instant.ofEpochMilli(source.updatedAt)}")
    }
    for (source in sources.filter { it.refreshIssue != null && it.attemptedAt > 0 }
        .sortedByDescending { it.attemptedAt }.take(3)) {
        appendLine("Profile update attempt: ${Instant.ofEpochMilli(source.attemptedAt)} · ${safeRefreshIssue(source.refreshIssue)}")
    }
    if (issue in subscriptionIssues) appendLine("Subscription check: $issue")
    if (diagnosticWithoutProfile != null || recentProfiles.any { it.diagnostic != null }) {
        appendLine("Manual check: fixed HTTPS target over the app VPN. HTTP/3 was not measured.")
        diagnosticWithoutProfile?.let { appendDiagnostic(it, "") }
    }
    trafficTrace?.let {
        appendLine()
        appendLine("Manual TUN recording: ${it.startedAt} · engine run ${it.engineRun} · ${it.end.name}")
        appendLine("Local TCP/80, TCP/443 and UDP/443 only, including app checks. TLS, HTTP and QUIC were not measured.")
        it.durationMs?.let { duration -> appendLine("Duration: ${duration / 1_000} s") }
        val summary = runCatching { JSONObject(it.summary) }.getOrNull()
        if (summary == null) {
            appendLine("Trace details unavailable")
        } else {
            appendLine("Observed packets: ${summary.optLong("observedPackets")}")
            if (summary.has("observedIPv4Packets") && summary.has("observedIPv6Packets")) {
                appendLine("IPv4: ${summary.optLong("observedIPv4Packets")} · IPv6: ${summary.optLong("observedIPv6Packets")}")
            }
            appendLine("Early closures: ${summary.optJSONArray("closuresWithoutObservedDownData")?.length() ?: 0} · Carrier errors: ${summary.optJSONArray("carrierErrors")?.length() ?: 0}")
            if (summary.optBoolean("truncated")) appendLine("Some details were omitted. Share the report to see capture limits.")
        }
    }
    if (recentProfiles.isNotEmpty()) {
        appendLine()
        appendLine("Recent profiles (most recent first)")
        appendLine("Probe protocols describe the embedded HTTPS checks only.")
        for ((index, profile) in recentProfiles.take(REPORT_PROFILES).withIndex()) {
            appendLine("Profile ${index + 1}")
            profile.state?.let { append("  Latest state: "); appendReportEvent(it) }
            profile.attempt?.let { append("  Latest attempt: "); appendReportEvent(it) }
            profile.engineFailure?.let { append("  Last engine failure: "); appendReportEvent(it) }
            profile.diagnostic?.let { appendDiagnostic(it, "  ") }
            for (check in profile.checks.take(ProbeTarget.entries.size)) {
                append("  Latest embedded HTTPS check: ")
                appendReportEvent(check)
            }
        }
        appendLine()
        appendLine("Recent events")
    }
    for (event in events.takeLast(REPORT_EVENTS).asReversed()) appendReportEvent(event)
}.let(::limitReportSize)

private fun limitReportSize(report: String): String {
    if (report.toByteArray(Charsets.UTF_8).size <= REPORT_MAX_BYTES) return report
    val notice = "[Report size limit reached]"
    var space = REPORT_MAX_BYTES - notice.length - 1
    return buildString {
        for (line in report.lineSequence()) {
            val bytes = line.toByteArray(Charsets.UTF_8).size + 1
            if (bytes > space) break
            appendLine(line)
            space -= bytes
        }
        appendLine(notice)
    }
}

private fun StringBuilder.appendDiagnostic(check: RouteDiagnostic, indent: String) {
    append("${indent}Latest manual check: ${check.time} · ${check.transport.name} · ${check.outcome.name}")
    append(" · ${check.phase.name} · ${check.network.name}")
    check.attempt?.takeIf { it in 1..9999 }?.let { append(" · attempt $it") }
    check.engineRun?.takeIf { it > 0 }?.let { append(" · engine run $it") }
    check.endpointFamily?.let { append(" · endpoint family ${it.name}") }
    append(" · engine at start: ${if (check.engineRunning) "running" else "stopped"}")
    val link = check.link
    when {
        check.outcome == DiagnosticOutcome.RouteChanged -> appendLine(" · VPN route changed")
        link == null -> appendLine(" · VPN route unconfirmed")
        else -> {
            val mtu = link.mtu?.takeIf { it in 68..65535 }?.toString() ?: "unknown"
            appendLine(" · VPN route confirmed · IPv4 default: ${link.ipv4} · IPv6 default: ${link.ipv6} · MTU: $mtu")
            appendLine("$indent  Android VPN DNS · IPv4 server: ${link.dnsIpv4} · IPv6 server: ${link.dnsIpv6} · Private DNS: ${link.privateDns.name}")
        }
    }
    for (step in check.trace.steps.take(DiagnosticStage.entries.size)) {
        append("$indent  ${step.stage.name.uppercase()} ${step.outcome.name} · ${step.durationMs.coerceIn(0L, 60_000L)} ms")
        if (step.stage == DiagnosticStage.Http) {
            check.trace.status?.takeIf { it in 100..599 }?.let { append(" · HTTP $it") }
            check.trace.protocol?.let { append(" · ${it.label}") }
        }
        appendLine()
    }
    check.dnsRetry?.let {
        appendLine("$indent  Uncached VPN DNS retry: ${it.result.name} · ${it.durationMs.coerceIn(0L, 60_000L)} ms")
    }
}

private fun StringBuilder.appendReportEvent(event: ReportEvent) {
    append(event.time)
    append(" · ${event.phase.name} · ${event.network.name} · ${event.transport.name}")
    safeConnectionIssue(event.issue)?.let { append(" · $it") }
    event.detail?.let { detail ->
        append(" · ${detail.stage.name}")
        detail.restartReason?.let { append(" · ${it.name}") }
        detail.previousNetwork?.let { append(" · previous network ${it.name}") }
        detail.attempt?.takeIf { it in 1..9999 }?.let { append(" · attempt $it") }
        detail.ip?.let { append(" · ${it.name}") }
        detail.check?.takeIf { it in 1..9999 }?.let { append(" · check $it") }
        detail.probe?.let { probe ->
            append(" · ${probe.target.name} ${probe.outcome.name}")
            probe.status?.takeIf { it in 100..599 }?.let { append(" HTTP $it") }
            append(" · ${probe.latencyMs.coerceIn(0L, 60_000L)} ms")
            probe.protocol?.let { append(" · embedded probe protocol ${it.label}") }
        }
        detail.engineRun?.takeIf { it > 0 }?.let { append(" · engine run $it") }
    }
    appendLine()
}

internal fun safeVersion(value: String): String =
    value.takeIf { it.matches(Regex("[0-9]{1,6}(\\.[0-9]{1,6}){1,3}")) } ?: "unknown"
