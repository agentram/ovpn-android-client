package io.github.agentram.xraykeeper.tunnel

import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkOffersTest {
    private val first = "xraykeeper://add?url=https%3A%2F%2Fone.example.test%2Fsub"
    private val second = "xraykeeper://add?url=https%3A%2F%2Ftwo.example.test%2Fsub"
    private val invalid = "xraykeeper://add?url=http%3A%2F%2Fone.example.test%2Fsub"
    private val preview = WorkState(preview = ImportPreview(emptyList(), "https://one.example.test/sub"))

    private fun offers(state: WorkState = WorkState(), test: suspend CoroutineScope.(LinkOffers, MutableStateFlow<WorkState>) -> Unit) =
        runBlocking { MutableStateFlow(state).let { test(LinkOffers(this, it), it) } }

    @Test
    fun aLinkReopenedFromRecentsIsIgnored() {
        val newTask = Intent.FLAG_ACTIVITY_NEW_TASK
        assertEquals(first, requestedLink(Intent.ACTION_VIEW, first, newTask))
        assertNull(requestedLink(Intent.ACTION_VIEW, first, newTask or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertNull(requestedLink(Intent.ACTION_MAIN, first, newTask))
        assertNull(requestedLink(Intent.ACTION_VIEW, null, newTask))
    }

    @Test
    fun aLinkWaitsInMemoryForTheScreenAndIsReadOnce() = offers { offers, _ ->
        val links = Channel<String>(Channel.CONFLATED)
        links.trySend(first)
        repeat(2) {
            // The screen, and the one that Android creates later in its place.
            val screen = launch { offers.follow(links) }
            yield()
            assertEquals("one.example.test".takeIf { _ -> it == 0 }, offers.take()?.host)
            screen.cancelAndJoin()
        }
        val screen = launch { offers.follow(links) }
        yield()
        links.trySend(second)
        yield()
        assertEquals("two.example.test", offers.state.value?.host)
        screen.cancel()
    }

    @Test
    fun aSecondLinkWaitsForAnAnswerToTheFirst() = offers { offers, work ->
        offers.open(first)
        offers.open(second)
        offers.open(invalid)
        yield()
        assertEquals("one.example.test", offers.state.value?.host)
        assertNull(work.value.issue)
        assertEquals("one.example.test", offers.take()?.host)
        assertNull(offers.take())
        offers.open(second)
        assertEquals("two.example.test", offers.state.value?.host)
    }

    @Test
    fun anOpenPreviewStays() = offers(preview) { offers, work ->
        offers.open(first)
        offers.open(invalid)
        yield()
        assertNull(offers.state.value)
        assertEquals(preview, work.value)
    }

    @Test
    fun aColdStartKeepsALinkAndTheMessageAboutAnInvalidOne() = offers(WorkState(working = true)) { offers, work ->
        offers.open(invalid)
        yield()
        assertEquals(WorkState(working = true), work.value)
        work.value = WorkState()
        yield()
        assertEquals("invalid_url", work.value.issue)

        work.value = WorkState(working = true)
        offers.open(first)
        work.value = WorkState()
        yield()
        assertEquals("one.example.test", offers.state.value?.host)
    }

    @Test
    fun anInvalidLinkDoesNotHideWhatLoadingEndedWith() {
        for (end in listOf(WorkState(issue = "storage_failed"), preview)) offers(WorkState(working = true)) { offers, work ->
            offers.open(invalid)
            yield()
            work.value = end
            yield()
            assertEquals(end, work.value)
        }
    }
}
