package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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
    fun unencryptedConnectionsAreNeverCheckedAndOfferedOnlyWhenNothingElseWorks() {
        val checked = mutableListOf<String>()
        fun search(result: Long?): BestConnection {
            val states = mutableListOf<BestConnection>()
            runBlocking {
                findBest(listOf(profile("plain", plain = true), profile("a"), profile("b")), states::add) { checked += it.id; result }
            }
            assertTrue(states.dropLast(1).all { it.lastResort.isEmpty() })
            assertTrue(states.all { state -> state.rows.none { it.profile.unencrypted } })
            return states.last()
        }
        assertEquals(emptyList<CheckRow>(), search(700L).lastResort)
        val offered = search(null).lastResort.single()
        assertEquals("plain", offered.profile.id)
        assertEquals(1, offered.number)
        assertEquals(CheckState.NotChecked, offered.state)
        assertEquals(listOf("a", "b", "a", "b"), checked)
    }

    @Test
    fun theCheckNeedsAChoiceWithSomethingEncrypted() {
        fun library(vararg profiles: Profile) = Library(manual = profiles.toList(), selected = profiles.first().id)
        assertTrue(library(profile("a"), profile("b")).canFindBest)
        assertTrue(library(profile("a"), profile("plain", plain = true)).canFindBest)
        assertFalse(library(profile("a")).canFindBest)
        assertFalse(library(profile("p", plain = true), profile("q", plain = true)).canFindBest)
    }

    @Test
    fun theSearchStopsWhenTheVpnStartsStopsOrSwitches() = runBlocking {
        for ((before, after) in listOf(null to "a", "a" to null, "a" to "b")) {
            val vpn = MutableStateFlow(before)
            val reached = CompletableDeferred<Boolean>()
            val search = ConnectionSearch(this, vpn) { _, on -> reached.complete(on); awaitCancellation() }
            search.start(listOf(profile("a"), profile("b")))
            assertTrue(search.state.value!!.running)
            assertEquals(before != null, reached.await())
            vpn.value = after
            val end = withTimeout(5_000) { search.state.first { it?.running == false } }!!
            assertEquals(listOf(CheckState.Waiting, CheckState.Waiting), end.rows.map { it.state })
            assertEquals(emptyList<CheckRow>(), end.lastResort)
        }
    }

    @Test
    fun aStoppedSearchCannotReplaceTheResultsOfTheNext() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val search = ConnectionSearch(this, MutableStateFlow(null)) { profile, _ ->
            order += profile.id
            // The engine of a stopped check needs a moment to close.
            if (profile.id == "old") try { awaitCancellation() } finally { withContext(NonCancellable) { release.await() } }
            50L
        }
        val states = mutableListOf<BestConnection?>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { search.state.collect(states::add) }
        search.start(listOf(profile("old")))
        search.start(listOf(profile("ignored")))
        search.stop()
        search.start(listOf(profile("new")))
        yield()
        assertEquals(listOf("old"), order)
        release.complete(Unit)
        withTimeout(5_000) { search.state.first { it?.best?.profile?.id == "new" } }
        yield()
        assertEquals(listOf("old", "new"), order)
        assertEquals("new", search.state.value?.best?.profile?.id)
        collector.cancel()
        val ids = states.filterNotNull().map { it.rows.single().profile.id }
        assertEquals(ids.sortedBy { if (it == "old") 0 else 1 }, ids)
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
