package io.github.agentram.xraykeeper.tunnel

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class Profile(
    val id: String,
    val name: String,
    val host: String,
    val transport: String,
    val link: String,
) {
    val connectionLink: String get() = link.substringBefore('#')
}

internal data class PreviewRow(
    val name: String,
    val host: String,
    val transport: String,
    val issue: String?,
    val profile: Profile?,
)

internal data class ImportPreview(val rows: List<PreviewRow>, val source: String?, val download: SubscriptionDownload? = null) {
    val compatible: List<Profile> get() = rows.mapNotNull { it.profile }
    val rejected: List<RejectedProfile> get() = rows.mapNotNull { row ->
        row.issue?.let { RejectedProfile(row.name, row.transport, it) }
    }.take(MAX_REJECTED)
}

private const val MAX_REJECTED = 50

internal class TunnelIssue(val code: String) : Exception(code)

internal data class Subscription(
    val id: String, val url: String, val profiles: List<Profile>, val updatedAt: Long = 0,
    val supportId: String? = null, val revision: String? = null, val disabled: Boolean = false,
    val attemptedAt: Long = 0, val refreshIssue: String? = null,
    val rejected: List<RejectedProfile> = emptyList(),
    val access: AccessStatus? = null,
) {
    val host: String get() = java.net.URI(url).host
}

internal data class PendingActivation(val code: String, val session: String)

internal data class Library(
    val manual: List<Profile> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
    val selected: String? = null,
    val pending: PendingActivation? = null,
    val cachedAccess: List<Profile> = emptyList(),
    val needsNewAccess: Boolean = false,
) {
    val profiles: List<Profile> get() = manual + cachedAccess + subscriptions.flatMap { it.profiles }
    val active: Profile? get() = profiles.firstOrNull { it.id == selected }

    fun import(preview: ImportPreview): Library {
        val profiles = preview.compatible
        if (profiles.isEmpty()) throw TunnelIssue("no_compatible")
        val source = preview.source
        val next = if (source == null) {
            copy(manual = (manual + profiles).distinctBy { it.id })
        } else {
            val existing = subscriptions.firstOrNull { it.url == source }
            if (existing == null) {
                val entry = Subscription(UUID.randomUUID().toString(), source, emptyList())
                copy(subscriptions = subscriptions + entry.withProfiles(profiles, preview.download, preview.rejected))
            } else {
                replace(existing, profiles, preview.download, rejected = preview.rejected)
            }
        }
        if (source != null && needsNewAccess) {
            val old = active
            val updated = next.copy(cachedAccess = emptyList(), needsNewAccess = false)
            val selection = if (cachedAccess.any { it.id == selected }) {
                updated.profiles.firstOrNull { it.connectionLink == old?.connectionLink }?.id
                    ?: updated.profiles.firstOrNull()?.id
            } else updated.selected ?: updated.profiles.firstOrNull()?.id
            return updated.copy(selected = selection)
        }
        return if (this.profiles.isEmpty()) next.copy(selected = next.profiles.firstOrNull()?.id) else next
    }

    fun replace(
        original: Subscription, profiles: List<Profile>, download: SubscriptionDownload? = null, disabled: Boolean = false,
        rejected: List<RejectedProfile> = original.rejected,
    ): Library {
        if (subscriptions.none { it.id == original.id && it.url == original.url }) throw TunnelIssue("source_removed")
        val replacement = original.withProfiles(profiles, download, rejected).copy(disabled = disabled)
        val updated = copy(
            subscriptions = subscriptions.map {
                if (it.id == original.id) replacement else it
            },
        ).clearInvalidSelection()
        if (active == null || updated.active?.connectionLink == active?.connectionLink) return updated
        // The selected profile changed or left the list: continue with the same name if it is
        // still there, else with the first profile of this list, so a running VPN keeps going.
        val same = updated.active ?: replacement.profiles.firstOrNull { it.name == active?.name }
        return updated.copy(selected = (same ?: replacement.profiles.firstOrNull())?.id)
    }

    fun removeProfile(id: String) = copy(manual = manual.filterNot { it.id == id }, cachedAccess = cachedAccess.filterNot { it.id == id }).clearInvalidSelection()
    fun removeSubscription(id: String) =
        copy(subscriptions = subscriptions.filterNot { it.id == id }).clearInvalidSelection()

    fun noteRefreshFailure(source: Subscription, at: Long, issue: String?): Library =
        copy(subscriptions = subscriptions.map {
            if (it.id == source.id && it.url == source.url) it.copy(attemptedAt = at, refreshIssue = safeRefreshIssue(issue))
            else it
        })

    /** The provider withdrew the profiles because access ended; keep them so the access can resume. */
    fun noteAccess(source: Subscription, download: SubscriptionDownload): Library =
        copy(subscriptions = subscriptions.map {
            if (it.id == source.id && it.url == source.url) it.copy(access = download.access,
                attemptedAt = download.updatedAt, refreshIssue = null)
            else it
        })

    fun noteRejected(source: Subscription, rejected: List<RejectedProfile>): Library =
        copy(subscriptions = subscriptions.map {
            if (it.id == source.id && it.url == source.url) it.copy(rejected = rejected) else it
        })

    private fun clearInvalidSelection() = if (selected != null && active == null) copy(selected = null) else this
}

private fun Subscription.withProfiles(rows: List<Profile>, download: SubscriptionDownload?, rejected: List<RejectedProfile>) =
    copy(profiles = rows.map { it.copy(id = "$id/${it.id}") }, rejected = rejected, updatedAt = download?.updatedAt ?: updatedAt,
        supportId = download?.supportId ?: supportId, revision = download?.revision ?: revision, disabled = false,
        attemptedAt = download?.updatedAt ?: attemptedAt, refreshIssue = null,
        access = if (download != null) download.access else access)

internal fun decodePreview(json: String, source: String?): ImportPreview {
    val obj = JSONObject(json)
    if (obj.has("issue")) throw TunnelIssue(obj.getString("issue"))
    val rows = obj.getJSONArray("profiles").objects().map { row ->
        val name = row.getString("name")
        val host = row.getString("host")
        val transport = row.getString("transport")
        val issue = row.optString("issue").ifEmpty { null }
        val profile = if (issue == null) Profile(row.getString("id"), name, host, transport, row.getString("link")) else null
        PreviewRow(name, host, transport, issue, profile)
    }
    return ImportPreview(rows, source)
}

internal fun Library.encode(): ByteArray = JSONObject()
    .put("schema", 1)
    .put("selected", selected ?: JSONObject.NULL)
    .put("cachedAccess", cachedAccess.toJson())
    .put("needsNewAccess", needsNewAccess)
    .put("activation", pending?.let { JSONObject().put("code", it.code).put("session", it.session) } ?: JSONObject.NULL)
    .put("manual", manual.toJson())
    .put("subscriptions", JSONArray(subscriptions.map {
        JSONObject().put("id", it.id).put("url", it.url).put("profiles", it.profiles.toJson())
            .put("updatedAt", it.updatedAt).put("supportId", it.supportId).put("revision", it.revision).put("disabled", it.disabled)
            .put("attemptedAt", it.attemptedAt).put("refreshIssue", it.refreshIssue)
            .put("access", it.access?.let { access ->
                JSONObject().put("state", access.state).put("expiresAt", access.expiresAt)
                    .put("usedBytes", access.usedBytes).put("totalBytes", access.totalBytes)
            } ?: JSONObject.NULL)
            .put("rejected", JSONArray(it.rejected.map { row ->
                JSONObject().put("name", row.name).put("transport", row.transport).put("issue", row.issue)
            }))
    })).toString().toByteArray(Charsets.UTF_8)

internal fun decodeLibrary(raw: ByteArray, persistMigration: (Library) -> Unit = {}): Library {
    val data = JSONObject(raw.toString(Charsets.UTF_8))
    check(data.getInt("schema") == 1)
    val legacyAccount = !data.isNull("account") || !data.isNull("accountId")
    val (retiredSources, subscriptions) = data.getJSONArray("subscriptions").objects().map {
        Subscription(it.getString("id"), it.getString("url"), it.getJSONArray("profiles").profiles(),
            it.optLong("updatedAt"), it.optString("supportId").ifEmpty { null },
            it.optString("revision").ifEmpty { null }, it.optBoolean("disabled"),
            it.optLong("attemptedAt"), safeRefreshIssue(it.optString("refreshIssue").ifEmpty { null }),
            // Report-only rows: a malformed entry is skipped instead of failing the whole library.
            it.optJSONArray("rejected")?.let { rows -> (0 until rows.length()).mapNotNull(rows::optJSONObject) }
                .orEmpty().take(MAX_REJECTED).map { row ->
                    RejectedProfile(row.optString("name"), row.optString("transport"), row.optString("issue"))
                },
            it.optJSONObject("access")?.let { access ->
                fun long(key: String) = if (access.has(key) && !access.isNull(key)) access.optLong(key) else null
                AccessStatus(access.optString("state").takeIf { s -> s == ACCESS_EXPIRED || s == ACCESS_QUOTA },
                    long("expiresAt"), long("usedBytes"), long("totalBytes")).takeUnless { a -> a.empty }
            })
    }.partition {
        legacyAccount && subscriptionUrl(it.url)?.encodedPath == "/account/profiles"
    }
    return Library(
        manual = data.getJSONArray("manual").profiles(),
        subscriptions = subscriptions,
        cachedAccess = data.optJSONArray("cachedAccess")?.profiles().orEmpty() +
            retiredSources.filterNot { it.disabled }.flatMap { it.profiles },
        needsNewAccess = data.optBoolean("needsNewAccess") || legacyAccount,
        selected = if (data.isNull("selected")) null else data.getString("selected"),
        pending = data.optJSONObject("activation")?.takeUnless { legacyAccount }?.let {
            PendingActivation(it.getString("code"), it.getString("session"))
        },
    ).let { if (it.selected != null && it.active == null) it.copy(selected = null) else it }
        .also { if (legacyAccount) persistMigration(it) }
}

private fun List<Profile>.toJson() = JSONArray(map {
    JSONObject().put("id", it.id).put("name", it.name).put("host", it.host)
        .put("transport", it.transport).put("link", it.link)
})

private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
private fun JSONArray.profiles() = objects().map {
    Profile(it.getString("id"), it.getString("name"), it.getString("host"), it.getString("transport"), it.getString("link"))
}
