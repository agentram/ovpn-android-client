package io.github.agentram.xraykeeper.tunnel

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class TileTap { Connect, Disconnect, OpenApp, Nothing }

internal data class TileView(val on: Boolean, val label: Int, val tap: TileTap)

/** What the tile shows and does. [library] is null when the saved access cannot be read. */
internal fun tileView(tunnel: TunnelState, library: Library?): TileView = when {
    tunnel.phase == Phase.Disconnecting -> TileView(false, tunnel.phase.label, TileTap.Nothing)
    // Also while it connects or cannot open sites: the VPN holds the traffic, and a tap ends that.
    tunnel.profileId != null -> TileView(true, tunnel.phase.label, TileTap.Disconnect)
    library?.active == null -> TileView(false, R.string.tile_open_app, TileTap.OpenApp)
    else -> TileView(false, tunnel.phase.label, TileTap.Connect)
}

/** The tile asked the app to connect, because only a screen can ask for the VPN permission. Never comes from an intent. */
internal val connectAsked = MutableStateFlow(false)

/** Opens the app as the launcher does: a running one comes to the front with the page it shows. */
internal fun launcherIntent(context: Context): Intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
    .addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

/** The switch in Quick Settings. It lives in the process of the VPN, so without that process the VPN is off. */
class TunnelTile : TileService() {
    private val scope = MainScope()
    private var listening: Job? = null

    override fun onStartListening() {
        listening?.cancel()
        listening = scope.launch {
            load()
            combine(TunnelRuntime.state, profiles.state, ::tileView).collect(::show)
        }
    }

    override fun onStopListening() { listening?.cancel() }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        scope.launch {
            load()
            val library = profiles.state.value
            when (tileView(TunnelRuntime.state.value, library).tap) {
                TileTap.Connect -> library?.active?.let { connect(it.id) }
                // Anyone can hold a locked phone: they may turn the protection on, but not off.
                TileTap.Disconnect -> unlocked(::disconnect)
                TileTap.OpenApp -> unlocked { openApp() }
                TileTap.Nothing -> Unit
            }
        }
    }

    /** A failure leaves the state empty; the app shows the reason when the tap opens it. */
    private suspend fun load() { withContext(Dispatchers.IO) { runCatching { profiles.load() } } }

    private fun connect(profile: String) {
        val allowed = runCatching {
            (VpnService.prepare(this) == null).also { if (it) TunnelService.start(this, profile) }
        }.getOrDefault(false)
        if (!allowed) unlocked {
            connectAsked.value = true
            openApp()
        }
    }

    /** The VPN can end while the person unlocks the phone. Android then refuses to start its service, and nothing is left to stop. */
    private fun disconnect() {
        if (TunnelRuntime.state.value.profileId != null) runCatching { TunnelService.stop(this) }
    }

    private fun unlocked(action: () -> Unit) { if (isLocked) unlockAndRun(action) else action() }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated") // The new call needs Android 14.
    private fun openApp() {
        val intent = launcherIntent(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(intent)
        }
    }

    private fun show(view: TileView) {
        val tile = qsTile ?: return
        val text = getString(view.label)
        tile.state = if (view.on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.launcher_name)
        tile.subtitle = text
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = text
        tile.updateTile()
    }
}
