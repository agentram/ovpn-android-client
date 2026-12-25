package io.github.agentram.xraykeeper.tunnel

import java.util.Locale

/** A profile name split into the country flag a server puts first, if any, and the rest. */
internal data class FlaggedName(val name: String, val flag: String? = null, val country: String? = null) {
    /** The name for screen readers, with the country in words. */
    fun spoken(locale: Locale): String =
        if (country == null) name else "${Locale.Builder().setRegion(country).build().getDisplayCountry(locale)}, $name"
}

private const val REGIONAL_A = 0x1F1E6
private const val REGIONAL_Z = 0x1F1FF

/** A flag emoji is two regional indicator letters that spell an ISO 3166 code. */
internal fun flaggedName(raw: String): FlaggedName {
    val points = raw.codePoints().limit(2).toArray()
    if (points.size < 2 || points.any { it !in REGIONAL_A..REGIONAL_Z }) return FlaggedName(raw)
    val flag = String(points, 0, 2)
    val name = raw.removePrefix(flag).trim()
    if (name.isEmpty()) return FlaggedName(raw)
    return FlaggedName(name, flag, points.joinToString("") { ('A' + (it - REGIONAL_A)).toString() })
}
