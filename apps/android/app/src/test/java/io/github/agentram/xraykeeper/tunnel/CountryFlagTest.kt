package io.github.agentram.xraykeeper.tunnel

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CountryFlagTest {
    @Test fun splitsTheLeadingFlag() {
        val parsed = flaggedName("🇩🇪 example-node · REALITY")
        assertEquals(FlaggedName("example-node · REALITY", "🇩🇪", "DE"), parsed)
        assertEquals("Germany, example-node · REALITY", parsed.spoken(Locale.ENGLISH))
        assertEquals("NL", flaggedName("🇳🇱VPN").country)
    }

    @Test fun keepsOtherNamesAsTheyAre() {
        for (name in listOf("", "example-node", "🚀 fast", "VPN 🇩🇪", "🇩 half", "🇩🇪")) {
            val parsed = flaggedName(name)
            assertEquals(name, parsed.name)
            assertNull(parsed.flag)
            assertEquals(name, parsed.spoken(Locale.ENGLISH))
        }
    }
}
