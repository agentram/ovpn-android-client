package io.github.agentram.xraykeeper.tunnel

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Takes a link from the access page and opens the app. The link itself goes on only in memory. */
class LinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedLink(intent.action, intent.dataString, intent.flags)?.let(openedLinks::trySend)
        // As the launcher does: it brings the running app to the front with the page it shows.
        startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}
