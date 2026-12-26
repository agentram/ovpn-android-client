package io.github.agentram.xraykeeper.tunnel

import android.app.Activity
import android.os.Bundle

/** Takes a link from the access page and opens the app. The link itself goes on only in memory. */
class LinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedLink(intent.action, intent.dataString, intent.flags)?.let(openedLinks::trySend)
        startActivity(launcherIntent(this))
        finish()
    }
}
