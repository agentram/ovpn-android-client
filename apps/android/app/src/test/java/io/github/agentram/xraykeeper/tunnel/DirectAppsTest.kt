package io.github.agentram.xraykeeper.tunnel

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class DirectAppsTest {
    private val bank = InstalledApp("com.example.bank", "My Bank", 10_101)
    private val maps = InstalledApp("com.example.maps", "Карты", 10_102)
    private val notes = InstalledApp("com.example.notes", "notes", 10_103)
    private val apps = listOf(notes, maps, bank)

    /** Settings in memory with the two calls that the list needs. */
    private class Settings(private val calls: SharedPreferences = unused()) : SharedPreferences by calls {
        var saved: Set<String>? = null
        override fun getStringSet(key: String?, default: MutableSet<String>?) = saved?.toMutableSet() ?: default
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by unused() {
            private var next: Set<String>? = null
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { next = values?.toSet() }
            override fun apply() { saved = next }
        }
    }

    private val uids = mapOf("com.example.vpn" to 10_100, bank.name to bank.uid, notes.name to notes.uid)

    @Test
    fun theChoiceIsSavedAndReadAgain() {
        val settings = Settings()
        val first = DirectApps(settings, "com.example.vpn", uids::get)
        assertEquals(emptySet<String>(), first.chosen.value)
        first.choose(bank, apps, true)
        first.choose(maps, apps, true)
        first.choose(notes, apps, true)
        first.choose(notes, apps, false)
        val next = DirectApps(settings, "com.example.vpn", uids::get)
        assertEquals(setOf(bank.name, maps.name), next.chosen.value)
        assertEquals("maps was removed from the phone", mapOf(bank.name to bank.uid), next.installedUids())
    }

    @Test
    fun thisAppAndPartsOfAndroidNeverLeaveTheVpn() {
        val settings = Settings().apply { saved = setOf("com.example.vpn", "com.example.settings", bank.name) }
        val direct = DirectApps(settings, "com.example.vpn", (uids + ("com.example.settings" to 1000))::get)
        assertEquals(mapOf(bank.name to bank.uid), direct.installedUids())
        assertEquals(listOf(false, false, true, false, true), listOf(1000, 9_999, 10_000, 1_001_000, 1_010_101).map(::belongsToApps))
    }

    @Test
    fun aSwitchAlsoTurnsOffAnAppOutsideTheListWithTheSameUserId() {
        val settings = Settings().apply { saved = setOf("com.example.hidden") }
        val direct = DirectApps(settings, "com.example.vpn", (uids + ("com.example.hidden" to bank.uid))::get)
        assertTrue(bank.uid in direct.installedUids().values)
        direct.choose(bank, apps, false)
        assertEquals(emptySet<String>(), direct.chosen.value)
    }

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

/** An interface whose calls all fail, to delegate the ones that a test does not expect. */
private inline fun <reified T> unused(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error(method.name) } as T
