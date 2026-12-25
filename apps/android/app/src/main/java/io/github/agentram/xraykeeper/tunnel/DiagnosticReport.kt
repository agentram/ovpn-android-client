package io.github.agentram.xraykeeper.tunnel

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Locale

internal const val DIAGNOSTIC_SCHEMA = 2
internal const val DIAGNOSTIC_MAX_BYTES = 512 * 1024

internal data class RejectedProfile(val name: String, val transport: String, val issue: String)

internal enum class CollectionEnd { SharedNow, NotConnected, Timer, Manual, RouteChanged, Unavailable }

/** Sections gathered on the device. Each section holds only safe fields. */
internal data class ReportParts(
    val createdAt: Instant,
    val app: JSONObject,
    val device: JSONObject,
    val network: JSONObject,
    val profiles: JSONObject,
    val subscriptions: JSONArray,
    val tunnel: JSONObject,
    val connection: JSONObject,
    val engine: JSONObject?,
    val checks: JSONArray,
    val sites: JSONObject?,
    val collection: JSONObject,
)

internal fun collectionJson(end: CollectionEnd, recordedMs: Long?) = JSONObject()
    .put("end", end.name).put("recordedMs", recordedMs?.coerceIn(0, TRAFFIC_TRACE_TIMEOUT_MS))

private fun utc(millis: Long) = if (millis > 0) Instant.ofEpochMilli(millis).toString() else null

/** Profiles in display order. [describe] returns the bridge's redacted transport description. */
internal fun profilesJson(library: Library?, manualRejected: List<RejectedProfile>, describe: (String) -> String): JSONObject {
    val items = JSONArray()
    val rejected = JSONArray()
    var selected: Int? = null
    fun add(profile: Profile, source: String) {
        val index = items.length() + 1
        if (profile.id == library?.selected) selected = index
        // Labels are left out: provider labels often carry the user name and server name.
        items.put(JSONObject().put("index", index).put("source", source)
            .put("selected", profile.id == library?.selected)
            .put("shape", runCatching { JSONObject(describe(profile.link)) }.getOrNull()))
    }
    fun reject(row: RejectedProfile, source: String) {
        if (rejected.length() < 50) rejected.put(JSONObject().put("index", rejected.length() + 1)
            .put("transport", row.transport.take(16)).put("issue", row.issue.take(32)).put("source", source))
    }
    library?.manual?.forEach { add(it, "manual") }
    library?.cachedAccess?.forEach { add(it, "previous_access") }
    library?.subscriptions?.forEachIndexed { i, source ->
        source.profiles.forEach { add(it, "subscription ${i + 1}") }
        source.rejected.forEach { reject(it, "subscription ${i + 1}") }
    }
    manualRejected.forEach { reject(it, "manual") }
    return JSONObject().put("selected", selected).put("count", items.length()).put("items", items).put("rejected", rejected)
}

internal fun subscriptionsJson(library: Library?, now: Long) = JSONArray(library?.subscriptions.orEmpty().mapIndexed { i, s ->
    JSONObject().put("index", i + 1).put("profiles", s.profiles.size).put("rejected", s.rejected.size)
        .put("disabled", s.disabled)
        .put("updatedAtUtc", utc(s.updatedAt))
        .put("lastAttemptUtc", utc(maxOf(s.attemptedAt, s.updatedAt)))
        .put("lastResult", if (s.refreshIssue != null && s.attemptedAt >= s.updatedAt) safeRefreshIssue(s.refreshIssue) else "ok")
        .put("ageMinutes", if (s.updatedAt > 0) ((now - s.updatedAt) / 60_000).coerceAtLeast(0) else null)
        .put("supportId", s.supportId?.takeIf { it.matches(Regex("[a-f0-9]{32}")) })
        .put("revision", s.revision?.takeIf { it.matches(Regex("[a-f0-9]{16}")) })
})

internal fun tunnelJson(state: TunnelState, history: ConnectionHistory) = JSONObject()
    .put("phase", state.phase.name).put("issue", safeConnectionIssue(state.issue))
    .put("lastCheckPassed", state.checkPassed).put("transport", state.transport.name).put("network", state.network.name)
    .put("reconnects", history.events.count { it.detail?.stage == ReportStage.Restart })
    .put("errors", JSONObject().apply {
        history.events.mapNotNull { safeConnectionIssue(it.issue) }.groupingBy { it }.eachCount().forEach { (k, v) -> put(k, v) }
    })

private fun JSONObject.str(key: String) = if (isNull(key)) null else opt(key)?.toString()

private fun bytes(value: Long): String = when {
    value >= 1_048_576 -> String.format(Locale.ROOT, "%.1f MB", value / 1_048_576.0)
    value >= 1024 -> "${value / 1024} KB"
    else -> "$value B"
}

/** A few plain lines for whoever opens the file first. */
internal fun reportSummary(p: ReportParts): JSONArray {
    val lines = mutableListOf<String>()
    lines += "XrayKeeper Tunnel diagnostic report · ${p.createdAt} · schema $DIAGNOSTIC_SCHEMA"
    lines += "App ${p.app.str("appVersion")} (${p.app.str("build")}, build ${p.app.str("versionCode")}) · " +
        "Core ${p.app.str("coreCommit")?.take(7) ?: "unknown"} · Xray ${p.app.str("engineVersion")}"
    lines += "Device ${p.device.str("manufacturer")} ${p.device.str("model")} · Android ${p.device.str("androidVersion")} " +
        "(API ${p.device.str("androidApi")}) · ${p.device.str("locale")} · power saver ${p.device.optBoolean("powerSaver")}"
    val net = p.network.optJSONObject("underlying") ?: JSONObject()
    lines += "Network ${net.str("transport")}${if (net.optBoolean("validated")) " (validated)" else " (not validated)"} · " +
        "IPv4 ${net.optBoolean("ipv4DefaultRoute")} · IPv6 ${net.optBoolean("ipv6DefaultRoute")} · " +
        "IP mode ${p.network.str("ipMode")} · private DNS ${net.optJSONObject("privateDns")?.str("mode")}"
    val selected = p.profiles.optInt("selected", 0)
    val profile = (0 until (p.profiles.optJSONArray("items")?.length() ?: 0))
        .map { p.profiles.getJSONArray("items").getJSONObject(it) }.firstOrNull { it.optInt("index") == selected }
    lines += if (profile == null) "Profile none selected · ${p.profiles.optInt("count")} imported" else {
        val shape = profile.optJSONObject("shape") ?: JSONObject()
        "Profile ${profile.optInt("index")} of ${p.profiles.optInt("count")} · " +
            "${shape.str("network")}/${shape.str("security")} · VLESS Encryption ${shape.optBoolean("vlessEncryption")} · " +
            "port ${shape.str("port")}"
    }
    p.profiles.optJSONArray("rejected")?.takeIf { it.length() > 0 }?.let { rows ->
        lines += "Rejected profiles: " + (0 until rows.length()).take(5).joinToString { rows.getJSONObject(it).let { r ->
            "${r.str("transport")} ${r.str("issue")}" } }
    }
    lines += "VPN ${p.tunnel.str("phase")} · last check ${p.tunnel.str("lastCheckPassed") ?: "none"} · " +
        "reconnects ${p.tunnel.optInt("reconnects")}" + (p.tunnel.str("issue")?.let { " · issue $it" } ?: "")
    for (i in 0 until p.checks.length()) {
        val c = p.checks.getJSONObject(i)
        lines += "Check ${c.str("target")} via ${c.str("path")}: ${c.str("outcome")}" +
            (c.optJSONObject("http")?.str("status")?.let { " HTTP $it" } ?: "") +
            " · ${c.optLong("totalMs")} ms · ${c.optJSONObject("tcp")?.str("family") ?: "no connection"}"
    }
    p.sites?.optJSONArray("hosts")?.let { hosts ->
        val all = (0 until hosts.length()).map { hosts.getJSONObject(it) }
        val failing = all.filter { it.optInt("failed") > 0 }.sortedByDescending { it.optInt("failed") }
        lines += "Sites opened during recording: ${all.size} · failing ${failing.size}" +
            failing.take(8).joinToString("") { h ->
                val outcomes = h.optJSONObject("outcomes")
                val worst = outcomes?.keys()?.asSequence()?.filter { it != "ok" }?.maxByOrNull { outcomes.optInt(it) }
                " · ${h.str("host")}:${h.optInt("port")} ${worst ?: "failed"} x${h.optInt("failed")}"
            }
    }
    p.engine?.optJSONArray("sessions")?.let { sessions ->
        if (sessions.length() > 0) {
            val last = sessions.getJSONObject(sessions.length() - 1)
            lines += "Engine runs ${sessions.length()} · last: ${bytes(last.optLong("bytesDown"))} down, " +
                "${bytes(last.optLong("bytesUp"))} up · ${last.optInt("connections")} connections, " +
                "${last.optInt("failedConnections")} failed · first response ${last.str("firstResponseMs") ?: "none"} ms"
        }
    }
    p.subscriptions.takeIf { it.length() > 0 }?.getJSONObject(0)?.let {
        lines += "Subscription updated ${it.str("updatedAtUtc") ?: "never"} · last result ${it.str("lastResult")}"
    }
    return JSONArray(lines.map { it.take(400) })
}

/**
 * Android's org.json writes "/" as "\/", which would hide URLs and paths from the
 * redactor. Unescaping it keeps the JSON valid and makes every value matchable.
 */
internal fun redactReportJson(json: String, redactor: ReportRedactor, keep: Set<String>): String =
    redactor.text(json.replace("\\/", "/"), keep)

/** One JSON file: a short summary first, then every section. Redacted twice. */
internal fun diagnosticReport(parts: ReportParts, redactor: ReportRedactor): String {
    val root = JSONObject()
        .put("summary", reportSummary(parts))
        .put("schemaVersion", DIAGNOSTIC_SCHEMA)
        .put("createdAtUtc", parts.createdAt.toString())
        .put("collection", parts.collection)
        .put("app", parts.app)
        .put("device", parts.device)
        .put("network", parts.network)
        .put("profiles", parts.profiles)
        .put("subscriptions", parts.subscriptions)
        .put("tunnel", parts.tunnel)
        .put("checks", parts.checks)
        .put("sites", parts.sites)
        .put("engine", parts.engine)
        .put("connection", parts.connection)
    // Builders validate these identifiers; the generic token pass would hide them otherwise.
    val keep = buildSet {
        parts.app.optString("coreCommit").takeIf { it.matches(Regex("[0-9a-f]{40}")) }?.let(::add)
        for (i in 0 until parts.subscriptions.length()) {
            parts.subscriptions.optJSONObject(i)?.optString("supportId")?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }?.let(::add)
        }
    }
    var text = redactReportJson(root.toString(), redactor, keep)
    // Engine log lines and site connections are the largest parts; drop their oldest rows first.
    val trimmable = listOf("engine" to "log", "sites" to "connections", "engine" to "timeline")
    for ((section, key) in trimmable) {
        val rows = root.optJSONObject(section)?.optJSONArray(key) ?: continue
        while (text.toByteArray(Charsets.UTF_8).size > DIAGNOSTIC_MAX_BYTES && rows.length() > 0) {
            val drop = maxOf(1, rows.length() / 4)
            repeat(drop) { rows.remove(0) }
            root.optJSONObject(section)?.put("trimmedForSize", true)
            text = redactReportJson(root.toString(), redactor, keep)
        }
    }
    return text
}
