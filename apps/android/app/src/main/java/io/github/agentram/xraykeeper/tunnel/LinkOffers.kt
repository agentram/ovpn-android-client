package io.github.agentram.xraykeeper.tunnel

import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

/** The link that an intent asks to open. An app reopened from recents gets its old intent again: that is no request. */
internal fun requestedLink(action: String?, data: String?, flags: Int): String? =
    data?.takeIf { action == Intent.ACTION_VIEW && flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 }

/**
 * The link on its way from [LinkActivity] to the screen, which may not exist yet. It is kept only in
 * memory: Android stores the intents of a screen. A newer link replaces one that nobody has read.
 */
internal val openedLinks = Channel<String>(Channel.CONFLATED)

/** Links from the access page, which other apps open. Nothing is loaded or saved until the user agrees. */
internal class LinkOffers(private val scope: CoroutineScope, private val work: MutableStateFlow<WorkState>) {
    private val mutable = MutableStateFlow<HttpUrl?>(null)
    val state = mutable.asStateFlow()

    suspend fun follow(links: ReceiveChannel<String>) {
        for (link in links) open(link)
    }

    /** What the user is deciding about must not change under their finger, so a second link is ignored. */
    fun open(link: String) {
        if (state.value != null || work.value.preview != null) return
        val url = offeredUrl(link)
        if (url != null) {
            mutable.value = url
            return
        }
        val busy = work.value.working
        scope.launch {
            // On a cold start the saved access is still loading, and its end would remove the message.
            val now = work.first { !it.working }
            if (state.value == null && now.preview == null && !(busy && now.issue != null)) {
                work.compareAndSet(now, WorkState(issue = "invalid_url"))
            }
        }
    }

    /** Ends the offer and returns its address. */
    fun take(): HttpUrl? = state.value.also { mutable.value = null }
}
