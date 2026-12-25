package io.github.agentram.xraykeeper.tunnel

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal const val REPORT_JSON_MAX_BYTES = 24 * 1024

internal fun connectionReportJson(
    app: String, core: String, sdk: Int, build: Int, history: ConnectionHistory,
    sources: List<Subscription>, issue: String?,
): String {
    val events = JSONArray(history.events.asReversed().map(::eventJson))
    val profiles = JSONArray(history.recentProfiles().mapIndexed { index, profile ->
        JSONObject().put("ordinal", index + 1)
            .put("state", profile.state?.let(::eventJson))
            .put("attempt", profile.attempt?.let(::eventJson))
            .put("engineFailure", profile.engineFailure?.let(::eventJson))
            .put("embeddedChecks", JSONArray(profile.checks.take(ProbeTarget.entries.size).map(::eventJson)))
            .put("manualCheck", profile.diagnostic?.let(::manualCheckJson))
    })
    val root = JSONObject().put("schemaVersion", 1)
        .put("build", JSONObject().put("appVersion", safeVersion(app)).put("engineVersion", safeVersion(core))
            .put("androidApi", sdk.coerceIn(0, 999)).put("versionCode", build.takeIf { it in 1..2_100_000_000 }))
        .put("browser", JSONObject().put("appOwnership", "unknown")
            .put("tlsHttpQuic", "unavailable"))
        .put("events", events)
        .put("recentProfiles", profiles)
        .put("manualCheckWithoutProfile", history.diagnosticWithoutProfile?.let(::manualCheckJson))
        .put("subscriptionCheck", issue?.takeIf { it in subscriptionIssues })
        .put("subscriptionRefreshFailures", JSONArray(sources.asSequence().filter { it.refreshIssue != null && it.attemptedAt > 0 }
            .sortedByDescending { it.attemptedAt }.take(3).map {
                JSONObject().put("timeUtc", Instant.ofEpochMilli(it.attemptedAt).toString())
                    .put("code", safeRefreshIssue(it.refreshIssue))
            }.toList()))
    history.trafficTrace?.let {
        // Only the fixed schema produced by the local Go trace emitter can be
        // passed here. No settings, logs, or transport data enter that emitter.
        val native = it.summary.takeIf { summary -> summary.length in 1..12_288 }
            ?.let { summary -> runCatching { JSONObject(summary) }.getOrNull() }
        root.put("trace", JSONObject().put("startedAtUtc", it.startedAt.toString())
            .put("engineRun", it.engineRun.takeIf { run -> run > 0 })
            .put("attempt", it.attempt?.takeIf { attempt -> attempt in 1..9999 })
            .put("end", it.end.name).put("durationMs", it.durationMs?.coerceIn(0, TRAFFIC_TRACE_TIMEOUT_MS))
            .put("underlyingNetwork", it.network?.name).put("endpointFamily", it.endpointFamily?.name)
            .put("available", native != null).put("tun", native))
    }
    val limits = JSONObject().put("historyEventsEvicted", history.eventsEvicted).put("exportEventsDropped", 0)
    root.put("limits", limits)
    var serialized = root.toString()
    var dropped = 0
    // Preserve trace and per-profile failures before discarding the oldest
    // duplicate timeline rows. The fixed trace/profile bounds fit by themselves.
    while (serialized.toByteArray(Charsets.UTF_8).size > REPORT_JSON_MAX_BYTES && events.length() > 0) {
        events.remove(events.length() - 1)
        limits.put("exportEventsDropped", ++dropped)
        serialized = root.toString()
    }
    return serialized
}

private fun eventJson(e: ReportEvent): JSONObject {
    val detail = e.detail
    return JSONObject().put("timeUtc", e.time.toString()).put("phase", e.phase.name)
        .put("network", e.network.name).put("transport", e.transport.name)
        .put("code", safeConnectionIssue(e.issue)).put("stage", (detail?.stage ?: ReportStage.State).name)
        .put("attempt", detail?.attempt?.takeIf { it in 1..9999 })
        .put("family", detail?.ip?.name).put("engineRun", detail?.engineRun?.takeIf { it > 0 })
        .put("check", detail?.check?.takeIf { it in 1..9999 })
        .put("restartReason", detail?.restartReason?.name).put("previousNetwork", detail?.previousNetwork?.name)
        .put("durationMs", detail?.durationMs?.coerceIn(0, 60_000))
        .put("probe", detail?.probe?.let { probe ->
            JSONObject().put("target", probe.target.name).put("outcome", probe.outcome.name)
                .put("durationMs", probe.latencyMs.coerceIn(0, 60_000))
                .put("httpStatus", probe.status?.takeIf { it in 100..599 })
                .put("protocol", probe.protocol?.label).put("tlsCertificate", probe.certificate?.name)
        })
}

private fun manualCheckJson(c: RouteDiagnostic) =
    JSONObject().put("timeUtc", c.time.toString()).put("outcome", c.outcome.name)
        .put("phase", c.phase.name).put("network", c.network.name).put("transport", c.transport.name)
        .put("attempt", c.attempt?.takeIf { it in 1..9999 }).put("engineRun", c.engineRun?.takeIf { it > 0 })
        .put("endpointFamily", c.endpointFamily?.name).put("engineRunning", c.engineRunning)
        .put("link", c.link?.let {
            JSONObject().put("ipv4Default", it.ipv4).put("ipv6Default", it.ipv6)
                .put("mtu", it.mtu?.takeIf { mtu -> mtu in 68..65535 }).put("privateDns", it.privateDns.name)
                .put("dnsIpv4", it.dnsIpv4).put("dnsIpv6", it.dnsIpv6)
        })
        .put("steps", JSONArray(c.trace.steps.take(DiagnosticStage.entries.size).map {
            JSONObject().put("stage", it.stage.name).put("outcome", it.outcome.name)
                .put("durationMs", it.durationMs.coerceIn(0, 60_000)).put("tlsCertificate", it.certificate?.name)
        }))
        .put("httpStatus", c.trace.status?.takeIf { it in 100..599 }).put("protocol", c.trace.protocol?.label)
        .put("dnsRetry", c.dnsRetry?.let {
            JSONObject().put("outcome", it.result.name).put("durationMs", it.durationMs.coerceIn(0, 60_000))
        })
