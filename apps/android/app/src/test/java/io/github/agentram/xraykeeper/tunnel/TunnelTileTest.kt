package io.github.agentram.xraykeeper.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelTileTest {
    private val saved = Library(manual = listOf(Profile("a", "A", "example.test", "tls", "vless://example")), selected = "a")

    @Test
    fun aRunningVpnIsOnAndATapTurnsItOffWhateverItsConnectionDoes() {
        for (phase in listOf(Phase.Connecting, Phase.Verifying, Phase.Connected, Phase.Unverified, Phase.Reconnecting, Phase.Switching)) {
            for (library in listOf(saved, Library(), null)) {
                assertEquals(TileView(true, phase.label, TileTap.Disconnect), tileView(TunnelState(phase, profileId = "a"), library))
            }
        }
        // The profile stays in the state until the interface is closed; a second tap must not turn it on again.
        assertEquals(TileTap.Nothing, tileView(TunnelState(Phase.Disconnecting, profileId = "a"), saved).tap)
    }

    @Test
    fun aVpnThatIsOffConnectsAndShowsWhyItStopped() {
        assertEquals(TileView(false, R.string.disconnected, TileTap.Connect), tileView(TunnelState(), saved))
        val failed = TunnelState(Phase.Error, issue = "permission_revoked")
        assertEquals(TileView(false, R.string.connection_error, TileTap.Connect), tileView(failed, saved))
    }

    @Test
    fun withoutAccessATapOpensTheApp() {
        assertEquals(TileView(false, R.string.tile_open_app, TileTap.OpenApp), tileView(TunnelState(), Library()))
        assertEquals(TileTap.OpenApp, tileView(TunnelState(), saved.copy(selected = null)).tap)
        assertEquals("saved access that cannot be read", TileView(false, R.string.tile_open_app, TileTap.OpenApp), tileView(TunnelState(), null))
    }

    @Test
    fun theTileFollowsTheStateWhenTheVpnStopsByItself() {
        try {
            TunnelRuntime.publish(TunnelState(Phase.Connected, profileId = "a"))
            assertTrue(tileView(TunnelRuntime.state.value, saved).on)
            TunnelRuntime.publish(TunnelState(Phase.Error, issue = "permission_revoked"))
            assertEquals(TileView(false, R.string.connection_error, TileTap.Connect), tileView(TunnelRuntime.state.value, saved))
        } finally {
            TunnelRuntime.publish(TunnelState())
        }
    }
}
