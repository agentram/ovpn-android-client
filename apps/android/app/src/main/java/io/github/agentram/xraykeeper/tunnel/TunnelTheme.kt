package io.github.agentram.xraykeeper.tunnel

import android.app.Activity
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

internal const val DEFAULT_THEME = "dark"

/** Shared with XrayKeeper Desk: a blue-black base, one cobalt accent, and green, amber and red for state only. */
internal data class Tokens(
    val ink: Color,
    val raised: Color,
    val line: Color,
    val lineStrong: Color,
    val muted: Color,
    val accent: Color,
    /** Filled buttons: white text on it meets WCAG AA. */
    val accentStrong: Color,
    val green: Color,
    val warn: Color,
    val danger: Color,
    val idle: Color,
    val dark: Boolean,
)

private val DarkTokens = Tokens(
    ink = Color(0xFF080C18), raised = Color(0xFF17223D), line = Color(0xFF1F2B4A), lineStrong = Color(0xFF2C3B63),
    muted = Color(0xFF8F99B8), accent = Color(0xFF4C7DFF), accentStrong = Color(0xFF2F5EE8),
    green = Color(0xFF2FD98B), warn = Color(0xFFFFB020), danger = Color(0xFFFF4D6A), idle = Color(0xFF5B6688), dark = true,
)

private val LightTokens = Tokens(
    ink = Color(0xFFE6EAF5), raised = Color(0xFFEEF1F9), line = Color(0xFFDDE2EF), lineStrong = Color(0xFFC4CBE0),
    muted = Color(0xFF5A6482), accent = Color(0xFF2F5EE8), accentStrong = Color(0xFF2F5EE8),
    green = Color(0xFF0B7A4B), warn = Color(0xFF8A5A00), danger = Color(0xFFC62845), idle = Color(0xFF8A93AD), dark = false,
)

private val Dark = darkColorScheme(
    primary = DarkTokens.accentStrong, onPrimary = Color.White,
    secondary = DarkTokens.accent, onSecondary = Color.White,
    secondaryContainer = DarkTokens.raised, onSecondaryContainer = Color(0xFFE9EDF8),
    background = Color(0xFF0C1222), onBackground = Color(0xFFE9EDF8),
    surface = Color(0xFF111A30), onSurface = Color(0xFFE9EDF8),
    surfaceVariant = DarkTokens.raised, onSurfaceVariant = DarkTokens.muted,
    surfaceContainer = Color(0xFF111A30), surfaceContainerHigh = DarkTokens.raised,
    surfaceContainerHighest = Color(0xFF1C2848), surfaceContainerLow = Color(0xFF0F172B),
    outline = DarkTokens.lineStrong, outlineVariant = DarkTokens.line, error = DarkTokens.danger, onError = Color.White,
)

private val Light = lightColorScheme(
    primary = LightTokens.accentStrong, onPrimary = Color.White,
    secondary = LightTokens.accent, onSecondary = Color.White,
    secondaryContainer = LightTokens.raised, onSecondaryContainer = Color(0xFF0F1730),
    background = Color(0xFFF3F5FB), onBackground = Color(0xFF0F1730),
    surface = Color.White, onSurface = Color(0xFF0F1730),
    surfaceVariant = LightTokens.raised, onSurfaceVariant = LightTokens.muted,
    surfaceContainer = Color.White, surfaceContainerHigh = LightTokens.raised,
    surfaceContainerHighest = Color(0xFFE6EAF5), surfaceContainerLow = Color(0xFFF7F8FC),
    outline = LightTokens.lineStrong, outlineVariant = LightTokens.line, error = LightTokens.danger, onError = Color.White,
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp), extraLarge = RoundedCornerShape(28.dp),
)

internal data class SignalColors(val verified: Color, val pending: Color, val failure: Color)
internal val LocalSignals = staticCompositionLocalOf { SignalColors(Color.Unspecified, Color.Unspecified, Color.Unspecified) }
internal val LocalTokens = staticCompositionLocalOf { DarkTokens }
/** False when the phone turned animations off: looping motion stops. */
internal val LocalMotion = staticCompositionLocalOf { true }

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
    val tokens = if (dark) DarkTokens else LightTokens
    val context = LocalContext.current
    val motion = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    }
    CompositionLocalProvider(
        LocalSignals provides SignalColors(tokens.green, tokens.warn, tokens.danger),
        LocalTokens provides tokens,
        LocalMotion provides motion,
    ) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, shapes = AppShapes, content = content)
    }
}
