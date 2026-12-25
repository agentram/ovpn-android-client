package io.github.agentram.xraykeeper.tunnel

import java.net.URI

/**
 * Removes access data from a finished report. The report is built from safe
 * fields; this pass is a second line of defense for anything that slipped in.
 */
internal class ReportRedactor(secrets: Collection<String>) {
    private val known = secrets.asSequence()
        .map { it.trim() }
        .filter { it.length >= 4 && it != "none" }
        .distinct()
        .sortedByDescending { it.length }
        .map { Regex(Regex.escape(it), RegexOption.IGNORE_CASE) }
        .toList()

    /** [keep] lists validated public identifiers, such as the Core commit, that look like tokens. */
    fun text(value: String, keep: Set<String> = emptySet()): String {
        var out = value
        for (secret in known) out = secret.replace(out, "<redacted>")
        out = URL.replace(out, "<url>")
        out = UUID.replace(out, "<uuid>")
        out = INVITE.replace(out, "<redacted>")
        return TOKEN.replace(out) { if (it.value !in keep && looksLikeToken(it.value)) "<redacted>" else it.value }
    }

    companion object {
        private val URL = Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s"'<>\\]+""")
        private val UUID = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
        private val INVITE = Regex("""(?i)\bOT1:[^\s"'<>\\]+""")
        private val TOKEN = Regex("""[A-Za-z0-9+/_=-]{20,}""")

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
                        uri.rawQuery?.split('&')?.map { it.substringAfter('=') }?.let(secrets::addAll)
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
                val value = runCatching { java.net.URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
                values += value
                // Encryption values end with key material after the method name.
                if (key == "encryption") values += value.substringAfterLast('.')
            }
            return values
        }

        private val SAFE_LINK_KEYS = setOf("type", "security", "flow", "fp", "mode", "headerType", "alpn",
            "support-x25519mlkem768")
    }
}
