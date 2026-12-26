package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun subscriptionUrl(input: String): HttpUrl? {
    if (input.length > 8192) return null
    val uri = runCatching { URI(input) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host == null ||
        uri.rawUserInfo != null || uri.rawFragment != null || uri.port !in -1..65535 || uri.port == 0
    ) return null
    return input.toHttpUrlOrNull()
}

private const val OFFER = "xraykeeper://add?url="

/** The subscription in a link from the access page. It has to pass the same checks as a pasted one. */
internal fun offeredUrl(link: String): HttpUrl? {
    if (!link.startsWith(OFFER) || link.length > OFFER.length + 3 * 8192) return null
    val value = link.removePrefix(OFFER)
    if (value.any { it == '&' || it == '#' }) return null
    return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrNull()?.let(::subscriptionUrl)
}

/** The server that a link belongs to, as people should compare it. */
internal val HttpUrl.server get() = if (port == 443) host else "$host:$port"

internal data class InviteCode(val origin: HttpUrl, val secret: String) {
    fun deviceUrl(session: String): HttpUrl {
        val id = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
        return origin.newBuilder().addPathSegments("device/$id/$session").build()
    }
}

internal fun inviteCode(value: String): InviteCode? {
    if (!value.startsWith("OT1:") || value.length > 512) return null
    val parts = value.removePrefix("OT1:").split('#', limit = 2)
    val secret = parts.getOrNull(1) ?: return null
    val bytes = runCatching { Base64.getUrlDecoder().decode(secret) }.getOrNull() ?: return null
    if (bytes.size != 32 || Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != secret) return null
    val origin = subscriptionUrl(parts[0]) ?: return null
    if (origin.encodedPath != "/" || origin.encodedQuery != null) return null
    return InviteCode(origin, secret)
}

internal fun newSession(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

internal class SubscriptionClient(transport: OkHttpClient = OkHttpClient()) {
    private val http = transport.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .proxy(Proxy.NO_PROXY)
        .cache(null)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    // The server leaves Hysteria2 out for an app that does not name it.
    private fun subscriptionRequest(url: HttpUrl) = Request.Builder().url(url)
        .header("Cache-Control", "no-store").header("Accept", "text/plain; links=hysteria2").build()

    suspend fun fetch(url: HttpUrl): String = execute(
        subscriptionRequest(url),
        ::readSubscription,
    )

    suspend fun download(url: HttpUrl): SubscriptionDownload = execute(
        subscriptionRequest(url),
    ) { response ->
        val state = response.header("OVPN-Subscription-State")
        val text = when {
            response.code == 410 && state == "disabled" -> throw TunnelIssue("subscription_disabled")
            response.code == 204 && state == "empty" -> null
            else -> readSubscription(response)
        }
        val id = response.header("OVPN-Subscription-ID")?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }
        val revision = response.header("OVPN-Subscription-Revision")?.takeIf { it.matches(Regex("[a-f0-9]{16}")) }
        // An empty list may say why it is empty; the state itself stays "empty" for released clients.
        val reason = response.header("OVPN-Subscription-Reason").takeIf { text == null }
        val access = accessStatus(response.header("Subscription-Userinfo"), reason)
        SubscriptionDownload(text, id, revision, System.currentTimeMillis(), access)
    }

    suspend fun activate(invite: InviteCode, session: String) {
        val url = invite.origin.newBuilder().addPathSegment("activate").build()
        val body = JSONObject().put("code", invite.secret).put("session", session).toString()
        execute(
            Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType())).build(),
        ) { response ->
            when (response.code) {
                204 -> Unit
                404, 410 -> throw TunnelIssue("code_unavailable")
                in 300..399 -> throw TunnelIssue("subscription_redirect")
                else -> throw TunnelIssue("subscription_http")
            }
        }
    }

    private suspend fun <T> execute(request: Request, read: (Response) -> T): T = suspendCancellableCoroutine { result ->
        val call = http.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.resumeWithException(TunnelIssue(if (e is SSLException) "subscription_tls" else "subscription_network"))
            }

            override fun onResponse(call: Call, response: Response) {
                val payload = try {
                    response.use(read)
                } catch (e: TunnelIssue) {
                    result.resumeWithException(e)
                    return
                } catch (_: IOException) {
                    result.resumeWithException(TunnelIssue("subscription_network"))
                    return
                }
                result.resume(payload)
            }
        })
    }
}

internal data class SubscriptionDownload(
    val text: String?, val supportId: String?, val revision: String?, val updatedAt: Long,
    val access: AccessStatus? = null,
)

internal const val ACCESS_EXPIRED = "expired"
internal const val ACCESS_QUOTA = "quota"

/**
 * What the provider reports about this access: when it ends and how much
 * traffic is used of the limit. [state] is set when the provider withdrew the
 * profiles because the access ended or the limit was reached.
 */
internal data class AccessStatus(
    val state: String? = null,
    val expiresAt: Long? = null,
    val usedBytes: Long? = null,
    val totalBytes: Long? = null,
) {
    fun ended(now: Long) = state == ACCESS_EXPIRED || (expiresAt != null && expiresAt <= now)
    val quotaReached get() = state == ACCESS_QUOTA || (totalBytes != null && usedBytes != null && usedBytes >= totalBytes)
    fun endsSoon(now: Long) = expiresAt != null && expiresAt > now && expiresAt - now <= 7 * DAY_MS
    val nearQuota get() = totalBytes != null && usedBytes != null && usedBytes >= totalBytes - totalBytes / 5
    val empty get() = state == null && expiresAt == null && usedBytes == null && totalBytes == null

    companion object { const val DAY_MS = 86_400_000L }
}

/**
 * Reads `Subscription-Userinfo: upload=…; download=…; total=…; expire=…`.
 * Zero or missing total and expire mean no limit; unknown parts are ignored.
 */
internal fun accessStatus(userinfo: String?, reason: String?): AccessStatus? {
    val known = reason?.takeIf { it == ACCESS_EXPIRED || it == ACCESS_QUOTA }
    // A cut header could turn a date into a wrong one: ignore an oversized header instead.
    val parts = userinfo.orEmpty().takeIf { it.length <= 512 }.orEmpty().split(';').mapNotNull { part ->
        val (key, value) = part.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
        val number = value.trim().toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
        key.trim().lowercase() to number
    }.toMap()
    val used = listOfNotNull(parts["upload"], parts["download"]).takeIf { it.isNotEmpty() }
        ?.fold(0L) { sum, value -> if (Long.MAX_VALUE - sum < value) Long.MAX_VALUE else sum + value }
    val total = parts["total"]?.takeIf { it > 0 }
    val expire = parts["expire"]?.takeIf { it in 1..253_402_300_799L }?.let { it * 1000 }
    return AccessStatus(known, expire, used.takeIf { total != null }, total).takeUnless { it.empty }
}
private fun readSubscription(response: Response): String {
    when (response.code) {
        200 -> Unit
        404, 410 -> throw TunnelIssue("subscription_unavailable")
        in 300..399 -> throw TunnelIssue("subscription_redirect")
        else -> throw TunnelIssue("subscription_http")
    }
    val body = response.body ?: throw TunnelIssue("invalid_import")
    val limit = 1024L * 1024L
    if (body.contentLength() > limit || body.source().request(limit + 1)) throw TunnelIssue("too_large")
    return try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(body.source().readByteArray())).toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        throw TunnelIssue("invalid_import")
    }
}
