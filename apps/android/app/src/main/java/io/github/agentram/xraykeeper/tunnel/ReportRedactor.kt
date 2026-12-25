package io.github.agentram.xraykeeper.tunnel

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URI

/**
 * Removes access data from a finished report. The report is built from safe
 * fields; this pass is a second line of defense for anything that slipped in.
 */
internal class ReportRedactor(secrets: Collection<String>) {
    private val known = secrets.asSequence()
        .map { it.trim() }
        .filter { it.length >= 4 && it.lowercase() !in PLAIN_WORDS }
        .distinct()
        .sortedByDescending { it.length }
        .map { Regex(Regex.escape(it), RegexOption.IGNORE_CASE) }
        .toList()

    /** [keep] lists validated public identifiers, such as the Core commit, that look like tokens. */
    fun text(value: String, keep: Set<String> = emptySet()): String = shapes(stored(value), keep)

    /**
     * Cleans the text values of a JSON report and leaves its structure, numbers and
     * booleans alone. Text that is not valid JSON is cleaned as a whole.
     */
    fun json(value: String, keep: Set<String> = emptySet()): String = try {
        plainSlashes(node(JSONObject(value), null, keep).toString())
    } catch (_: JSONException) {
        text(plainSlashes(value), keep)
    }

    private fun node(value: Any?, field: String?, keep: Set<String>): Any? = when (value) {
        is JSONObject -> JSONObject().also { out ->
            for (key in value.keys()) {
                // Field names are constants of the app. The keys of a counter are data, like any value.
                val name = if (field !in COUNTERS && FIELD_NAME.matches(key)) key else decoded(key, keep)
                var unique = name
                var copy = 2
                while (out.has(unique)) unique = "$name ${copy++}"
                out.put(unique, node(value.get(key), key, keep))
            }
        }
        is JSONArray -> JSONArray().also { out ->
            for (i in 0 until value.length()) out.put(node(value.get(i), field, keep))
        }
        is String -> decoded(value, keep)
        else -> value
    }

    /** A value can hold JSON text of its own, so access data is also searched behind its escapes. */
    private fun decoded(value: String, keep: Set<String>): String {
        var out = stored(value)
        while (true) {
            val plain = ESCAPE.replace(out) { unescape(it.value) }
            if (plain == out) return shapes(out, keep)
            out = stored(plain)
        }
    }

    private fun stored(value: String) = known.fold(value) { out, secret -> secret.replace(out, "<redacted>") }

    private fun shapes(value: String, keep: Set<String>): String {
        var out = URL.replace(value, "<url>")
        out = UUID.replace(out, "<uuid>")
        out = INVITE.replace(out, "<redacted>")
        return TOKEN.replace(out) { if (it.value !in keep && looksLikeToken(it.value)) "<redacted>" else it.value }
    }

    companion object {
        private val URL = Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s"'<>\\]+""")
        private val UUID = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
        private val INVITE = Regex("""(?i)\bOT1:[^\s"'<>\\]+""")
        private val TOKEN = Regex("""[A-Za-z0-9+/_=-]{20,}""")

        private val ESCAPE = Regex("""(?:\\u[0-9A-Fa-f]{4})+|\\["\\/bfnrt]""")
        private val FIELD_NAME = Regex("""(?=.{1,32}$)[A-Za-z]+[0-9]?[A-Za-z]*""")
        private val COUNTERS = setOf("errors", "outcomes", "connectionErrors", "carrierDials")
        private val PLAIN_WORDS = setOf("none", "true", "false", "null")

        /** Android's org.json writes "/" as "\/". Both mean the same in JSON. */
        private fun plainSlashes(json: String) = json.replace("\\/", "/")

        private fun unescape(value: String): String = when {
            value[1] == 'u' -> value.split("\\u").drop(1).joinToString("") { it.toInt(16).toChar().toString() }
            value[1] in "bfnrt" -> " "
            else -> value.substring(1)
        }

        private fun looksLikeToken(value: String): Boolean =
            value.length >= 32 || (value.any(Char::isDigit) && value.any(Char::isUpperCase) && value.any(Char::isLowerCase))

        /** Collects every access value stored on this phone that must never be reported. */
        fun forLibrary(library: Library?, extra: Collection<String> = emptyList()): ReportRedactor {
            val secrets = mutableListOf<String>()
            secrets += extra
            if (library != null) {
                for (profile in library.profiles) secrets += linkSecrets(profile.link) + profile.host
                for (source in library.subscriptions) {
                    secrets += source.url
                    runCatching { URI(source.url) }.getOrNull()?.let { uri ->
                        uri.host?.let(secrets::add)
                        uri.rawPath?.split('/')?.filter { it.length >= 8 }?.let(secrets::addAll)
                        uri.rawQuery?.split('&')?.map { it.substringAfter('=') }
                            ?.forEach { secrets += it; secrets += decodeQuery(it) }
                    }
                }
                library.pending?.let { secrets += it.code; secrets += it.session }
            }
            return ReportRedactor(secrets)
        }

        /** Host, user ID and every non-descriptive parameter value of a profile link. */
        fun linkSecrets(link: String): List<String> {
            val uri = runCatching { URI(link.substringBefore('#')) }.getOrNull() ?: return listOf(link)
            val values = mutableListOf(link, link.substringBefore('#'))
            uri.host?.let { values += it; values += it.trim('[', ']') }
            uri.rawUserInfo?.let(values::add)
            for (pair in uri.rawQuery?.split('&').orEmpty()) {
                val key = pair.substringBefore('=')
                if (key in SAFE_LINK_KEYS) continue
                val raw = pair.substringAfter('=', "")
                val value = decodeQuery(raw)
                values += raw
                values += value
                // Encryption values end with key material after the method name.
                if (key == "encryption") values += value.substringAfterLast('.')
            }
            return values
        }

        private fun decodeQuery(value: String) =
            runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault("")

        private val SAFE_LINK_KEYS = setOf("type", "security", "flow", "fp", "mode", "headerType", "alpn",
            "support-x25519mlkem768")
    }
}
