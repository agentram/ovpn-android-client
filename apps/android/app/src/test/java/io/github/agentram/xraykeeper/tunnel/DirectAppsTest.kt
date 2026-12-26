package io.github.agentram.xraykeeper.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectAppsTest {
    private val bank = InstalledApp("com.example.bank", "My Bank", 10_101)
    private val maps = InstalledApp("com.example.maps", "Карты", 10_102)
    private val notes = InstalledApp("com.example.notes", "notes", 10_103)
    private val apps = listOf(notes, maps, bank)

    @Test
    fun chosenAppsComeFirstAndTheRestIsSortedWithoutCase() {
        assertEquals(listOf(bank, notes), listOf(notes, bank).inOrder(emptySet()))
        assertEquals(listOf(notes, bank), listOf(bank, notes).inOrder(setOf(notes.name)))
        assertEquals(listOf(maps, bank, notes), apps.inOrder(setOf(maps.name, "com.example.removed")))
    }

    @Test
    fun searchFindsAnAppByItsNameOrPackageInAnyCase() {
        assertEquals(apps, apps.matching("  "))
        assertEquals(listOf(bank), apps.matching(" bANK "))
        assertEquals(listOf(maps), apps.matching("карт"))
        assertEquals(listOf(maps), apps.matching("example.maps"))
        assertEquals(emptyList<InstalledApp>(), apps.matching("mail"))
    }

    @Test
    fun appsThatAndroidCannotTellApartAreSwitchedTogether() {
        val twin = InstalledApp("com.example.bank.cards", "Cards", bank.uid)
        assertEquals(setOf(bank.name, twin.name), (apps + twin).sharing(bank))
        assertEquals(setOf(notes.name), (apps + twin).sharing(notes))
    }

    @Test
    fun aRemovedAppIsSkippedAndTheOthersStillGoAroundTheVpn() {
        val asked = mutableListOf<String>()
        val result = excluded(mapOf(bank.name to bank.uid, "com.example.removed" to 10_200, notes.name to notes.uid)) {
            asked += it
            it != "com.example.removed"
        }
        assertEquals(3, asked.size)
        assertEquals(mapOf(bank.name to bank.uid, notes.name to notes.uid), result)
        assertEquals(emptyMap<String, Int>(), excluded(emptyMap()) { error("nothing to exclude") })
    }

    @Test
    fun aChangeNeedsAReconnectOnlyWhileTheVpnRuns() {
        val one = mapOf(bank.name to bank.uid)
        assertFalse(needsReconnect(null, one.keys, one))
        assertFalse(needsReconnect(emptyMap(), emptySet(), emptyMap()))
        assertTrue(needsReconnect(emptyMap(), one.keys, one))
        assertFalse(needsReconnect(one, one.keys, one))
        assertTrue("an app taken off the list still goes around the VPN", needsReconnect(one, emptySet(), emptyMap()))
        val two = one + (notes.name to notes.uid)
        assertTrue(needsReconnect(one, two.keys, two))
        assertFalse("switching back needs nothing", needsReconnect(one, one.keys, one))
    }

    @Test
    fun aRemovedAppNeedsNothingAndAReinstalledOneNeedsAReconnect() {
        val one = mapOf(bank.name to bank.uid)
        assertFalse(needsReconnect(one, one.keys, emptyMap()))
        assertFalse(needsReconnect(emptyMap(), one.keys, emptyMap()))
        assertTrue(needsReconnect(one, one.keys, mapOf(bank.name to 10_300)))
    }
}
