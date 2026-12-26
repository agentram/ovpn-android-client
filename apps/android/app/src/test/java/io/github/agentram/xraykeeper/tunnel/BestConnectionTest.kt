package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BestConnectionTest {
    private fun profile(id: String, plain: Boolean = false) = Profile(id, id.uppercase(), "example.test", if (plain) "xhttp" else "tls",
        if (plain) "vless://fixture?type=xhttp&encryption=none" else "vless://fixture")

    private fun search(vararg profiles: Profile, delays: Map<String, Long?>): List<BestConnection> {
        val states = mutableListOf<BestConnection>()
        runBlocking { findBest(profiles.toList(), states::add) { delays[it.id] } }
        return states
    }

    @Test
    fun checksOneConnectionAtATimeInTheOrderOfTheList() {
        val states = search(profile("a"), profile("b"), profile("c"), delays = mapOf("a" to 90L, "c" to 40L))
        assertTrue(states.all { state -> state.rows.count { it.state == CheckState.Checking } <= 1 })
        val running = states.dropLast(1)
        assertTrue(running.all { it.running && it.best == null && it.rows.map { row -> row.number } == listOf(1, 2, 3) })
        assertEquals(listOf(0, 1, 1, 2, 2, 3), running.map { it.done })
    }

    @Test
    fun theFastestWorkingConnectionComesFirst() {
        val last = search(profile("a"), profile("b"), profile("c"), delays = mapOf("a" to 90L, "c" to 40L)).last()
        assertFalse(last.running)
        assertEquals(listOf(3, 1, 2), last.rows.map { it.number })
        assertEquals("c", last.best?.profile?.id)
        assertEquals(CheckState.Failed, last.rows.last().state)
    }

    @Test
    fun anUnencryptedConnectionIsBestOnlyWithoutOthers() {
        val delays = mapOf("plain" to 10L, "a" to 700L)
        assertEquals("a", search(profile("plain", plain = true), profile("a"), delays = delays).last().best?.profile?.id)
        assertEquals("plain", search(profile("plain", plain = true), profile("b"), delays = delays).last().best?.profile?.id)
    }

    @Test
    fun nothingIsBestWhenNothingWorks() {
        val last = search(profile("a"), profile("b"), delays = emptyMap()).last()
        assertNull(last.best)
        assertEquals(2, last.done)
    }

    @Test
    fun aCanceledCheckKeepsItsResultsAndStops() = runBlocking {
        val states = mutableListOf<BestConnection>()
        val reached = CompletableDeferred<Unit>()
        val checked = mutableListOf<String>()
        val job = launch {
            findBest(listOf(profile("a"), profile("b"), profile("c")), states::add) {
                checked += it.id
                if (it.id == "b") {
                    reached.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
                120L
            }
        }
        reached.await()
        job.cancelAndJoin()
        val last = states.last()
        assertFalse(last.running)
        assertEquals(listOf("a", "b"), checked)
        assertEquals(listOf(CheckState.Works(120), CheckState.Waiting, CheckState.Waiting), last.rows.map { it.state })
        assertEquals("a", last.best?.profile?.id)
    }

    @Test
    fun speedHasThreeSimpleClasses() {
        assertEquals(listOf(Speed.Fast, Speed.Normal, Speed.Normal, Speed.Slow),
            listOf(299L, 300L, 799L, 800L).map { CheckState.Works(it).speed })
    }

    @Test
    fun checksTheListOfTheSelectedProfile() {
        val first = Subscription("1", "https://one.example.test/", listOf(profile("a"), profile("b")))
        val second = Subscription("2", "https://two.example.test/", listOf(profile("c")))
        val library = Library(manual = listOf(profile("m")), subscriptions = listOf(first, second), selected = "c")
        assertEquals(listOf("c"), library.alternatives.map { it.id })
        assertEquals(listOf("m"), library.copy(selected = "m").alternatives.map { it.id })
        assertEquals(listOf("a", "b"), library.copy(manual = emptyList(), selected = null).alternatives.map { it.id })
        assertTrue(Library().alternatives.isEmpty())
    }
}
