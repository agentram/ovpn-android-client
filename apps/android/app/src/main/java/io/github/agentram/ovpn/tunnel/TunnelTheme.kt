package io.github.agentram.ovpn.tunnel

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val Dark = darkColorScheme(
    primary = Color(0xFF8EDBC3), onPrimary = Color(0xFF102D29),
    secondary = Color(0xFF8EDBC3), onSecondary = Color(0xFF102D29),
    secondaryContainer = Color(0xFF263330), onSecondaryContainer = Color(0xFFE6EBE9),
    background = Color(0xFF121414), onBackground = Color(0xFFF1F4F3),
    surface = Color(0xFF1C1F1F), onSurface = Color(0xFFF1F4F3),
    surfaceVariant = Color(0xFF262B2A), onSurfaceVariant = Color(0xFFBDC6C4),
    surfaceContainer = Color(0xFF222626), surfaceContainerHigh = Color(0xFF272C2B),
    outline = Color(0xFF8C9693), error = Color(0xFFFFB4AC),
)

private val Light = lightColorScheme(
    primary = Color(0xFF0B5F50), onPrimary = Color.White,
    secondary = Color(0xFF0B5F50), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE4EAE8), onSecondaryContainer = Color(0xFF17221F),
    background = Color(0xFFF3F4F4), onBackground = Color(0xFF17221F),
    surface = Color.White, onSurface = Color(0xFF17221F),
    surfaceVariant = Color(0xFFE8ECEB), onSurfaceVariant = Color(0xFF4A5552),
    surfaceContainer = Color(0xFFF4F5F5), surfaceContainerHigh = Color(0xFFEFF1F1),
    outline = Color(0xFF687671), error = Color(0xFF9E2727),
)

internal data class SignalColors(val verified: Color, val pending: Color, val failure: Color)
internal val LocalSignals = staticCompositionLocalOf { SignalColors(Color.Unspecified, Color.Unspecified, Color.Unspecified) }

@Composable
internal fun TunnelTheme(theme: String, content: @Composable () -> Unit) {
    val dark = theme == "dark" || (theme != "light" && isSystemInDarkTheme())
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }
    val signals = if (dark) {
        SignalColors(Color(0xFF8EDBC3), Color(0xFFF1C485), Color(0xFFFFB4AC))
    } else {
        SignalColors(Color(0xFF0B5F50), Color(0xFF80501B), Color(0xFF9E2727))
    }
    CompositionLocalProvider(LocalSignals provides signals) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, content = content)
    }
}
