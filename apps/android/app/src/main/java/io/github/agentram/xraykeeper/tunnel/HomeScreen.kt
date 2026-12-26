package io.github.agentram.xraykeeper.tunnel

import android.text.format.Formatter
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** How a phase looks: one color family per meaning, as in Desk. */
internal enum class Look { Off, Busy, On, Warn, Fail }

internal fun look(phase: Phase) = when (phase) {
    Phase.Idle -> Look.Off
    Phase.Connected -> Look.On
    Phase.Unverified -> Look.Warn
    Phase.Error -> Look.Fail
    else -> Look.Busy
}

@Composable
internal fun lookColor(look: Look): Color {
    val t = LocalTokens.current
    return when (look) {
        Look.Off -> t.idle
        Look.Busy -> t.accent
        Look.On -> t.green
        Look.Warn -> t.warn
        Look.Fail -> t.danger
    }
}

/** What Home shows about the access itself, from what the provider reported. */
internal sealed interface AccessNotice {
    /** [confirmed]: the provider withdrew the profiles; otherwise only the saved date has passed. */
    data class Ended(val at: Long?, val confirmed: Boolean = true) : AccessNotice
    data class QuotaReached(val confirmed: Boolean = true) : AccessNotice
    data class EndsSoon(val at: Long) : AccessNotice
    data class NearQuota(val used: Long, val total: Long) : AccessNotice
}

internal fun accessNotice(access: AccessStatus?, now: Long): AccessNotice? = when {
    access == null -> null
    access.ended(now) -> AccessNotice.Ended(access.expiresAt?.takeIf { it <= now }, access.state == ACCESS_EXPIRED)
    access.quotaReached -> AccessNotice.QuotaReached(access.state == ACCESS_QUOTA)
    access.endsSoon(now) -> AccessNotice.EndsSoon(access.expiresAt!!)
    access.nearQuota -> AccessNotice.NearQuota(access.usedBytes!!, access.totalBytes!!)
    else -> null
}

/** Only a withdrawal reported by the provider replaces the connection reason; a passed date is a warning. */
internal val AccessNotice.blocking get() = (this is AccessNotice.Ended && confirmed) || (this is AccessNotice.QuotaReached && confirmed)
internal val AccessNotice.serious get() = this is AccessNotice.Ended || this is AccessNotice.QuotaReached

@Composable
internal fun accessNoticeText(notice: AccessNotice): String {
    val context = LocalContext.current
    return when (notice) {
        is AccessNotice.Ended -> notice.at?.let { stringResource(R.string.access_ended_on, formatDay(it)) }
            ?: stringResource(R.string.access_expired)
        is AccessNotice.QuotaReached -> stringResource(R.string.access_quota_reached)
        is AccessNotice.EndsSoon -> stringResource(R.string.access_until, formatDay(notice.at))
        is AccessNotice.NearQuota -> stringResource(R.string.access_used,
            Formatter.formatShortFileSize(context, notice.used), Formatter.formatShortFileSize(context, notice.total))
    }
}

internal fun formatDay(at: Long): String =
    java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(at))

/** The one control of Home: a large button whose ring shows the state. */
@Composable
internal fun ConnectOrb(look: Look, label: String, enabled: Boolean, onClick: () -> Unit) {
    val tokens = LocalTokens.current
    val motion = LocalMotion.current
    val color by animateColorAsState(lookColor(look), tween(450), label = "orb color")
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 0.96f else 1f, tween(120), label = "orb press")
    val haptic = LocalHapticFeedback.current
    val transition = rememberInfiniteTransition(label = "orb")
    val rotation = if (motion && look == Look.Busy) {
        transition.animateFloat(0f, 360f, infiniteRepeatable(tween(1300, easing = LinearEasing)), label = "spin").value
    } else 0f
    val glow = if (motion && look == Look.On) {
        transition.animateFloat(0.18f, 0.42f, infiniteRepeatable(tween(2400), RepeatMode.Reverse), label = "glow").value
    } else if (look == Look.Off) 0f else 0.22f
    val surface = MaterialTheme.colorScheme.surface
    Box(
        Modifier.size(196.dp).scale(press).testTag("connect")
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(196.dp)) {
            val center = Offset(size.width / 2, size.height / 2)
            val outer = size.minDimension / 2
            if (glow > 0f) {
                drawCircle(Brush.radialGradient(listOf(color.copy(alpha = glow), Color.Transparent), center, outer), outer, center)
            }
            val ring = outer - 22.dp.toPx()
            drawCircle(surface, ring, center)
            drawCircle(tokens.lineStrong, ring, center, style = Stroke(6.dp.toPx()))
            val stroke = Stroke(6.dp.toPx(), cap = StrokeCap.Round)
            val topLeft = Offset(center.x - ring, center.y - ring)
            if (look == Look.Busy) {
                drawArc(color, rotation - 90f, 110f, false, topLeft, Size(ring * 2, ring * 2), style = stroke)
            } else if (look != Look.Off) {
                drawCircle(color, ring, center, style = stroke)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(painterResource(R.drawable.ic_power), null, Modifier.size(40.dp),
                tint = if (look == Look.Off) MaterialTheme.colorScheme.onSurface else color)
            Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Title and one line under it; changes fade so the layout does not jump. */
@Composable
internal fun StatusText(title: String, detail: String?, look: Look) {
    val color by animateColorAsState(if (look == Look.Off) MaterialTheme.colorScheme.onSurface else lookColor(look),
        tween(450), label = "status color")
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        AnimatedContent(title, transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) }, label = "title") {
            Text(it, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = color,
                textAlign = TextAlign.Center)
        }
        AnimatedContent(detail.orEmpty(), transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
            label = "detail") {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 320.dp))
        }
    }
}

/** "This phone → profile": dashes run along the line while traffic flows, as on the Desk map. */
@Composable
internal fun RouteLine(profile: String?, look: Look) {
    val tokens = LocalTokens.current
    val motion = LocalMotion.current
    val color by animateColorAsState(if (look == Look.Off) tokens.idle else lookColor(look), tween(450), label = "route")
    val flowing = motion && (look == Look.On || look == Look.Busy)
    val transition = rememberInfiniteTransition(label = "route")
    val phase = if (flowing) {
        transition.animateFloat(0f, -24f, infiniteRepeatable(tween(if (look == Look.On) 1600 else 900, easing = LinearEasing)),
            label = "flow").value
    } else 0f
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, tokens.line), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Endpoint(R.drawable.ic_phone, stringResource(R.string.this_phone))
            Canvas(Modifier.weight(1f).height(10.dp).clearAndSetSemantics {}) {
                val y = size.height / 2
                drawLine(tokens.line, Offset(0f, y), Offset(size.width, y), 2.dp.toPx(), StrokeCap.Round)
                drawLine(color, Offset(0f, y), Offset(size.width, y), 2.dp.toPx(), StrokeCap.Round,
                    PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 6.dp.toPx()), phase.dp.toPx()))
                drawCircle(color, 4.dp.toPx(), Offset(size.width, y))
            }
            val server = remember(profile) { flaggedName(profile ?: "—") }
            Endpoint(R.drawable.ic_globe, server.name, server.flag, server.spoken(currentLocale()))
        }
    }
}

@Composable
private fun currentLocale(): Locale = LocalConfiguration.current.locales[0]

@Composable
private fun Endpoint(icon: Int, label: String, flag: String? = null, spoken: String = label) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.clearAndSetSemantics { contentDescription = spoken }) {
        if (flag != null) Text(flag, fontSize = 18.sp)
        else Icon(painterResource(icon), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 150.dp))
    }
}

internal val Profile.plain get() = unencrypted

/** Profiles in one tap: selecting one switches a running VPN without a dialog. */
@Composable
internal fun ProfileChips(profiles: List<Profile>, selected: String?, enabled: Boolean, select: (Profile) -> Unit) {
    val shown = remember(profiles, selected) {
        val first = profiles.take(MAX_CHIPS)
        val current = profiles.firstOrNull { it.id == selected }
        if (current == null || current in first) first else first.take(MAX_CHIPS - 1) + current
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.forEach { ProfileChip(it, it.id == selected, enabled) { select(it) } }
    }
}

private const val MAX_CHIPS = 6

@Composable
private fun ProfileChip(profile: Profile, active: Boolean, enabled: Boolean, click: () -> Unit) {
    val tokens = LocalTokens.current
    val border by animateColorAsState(if (active) tokens.accent else tokens.lineStrong, tween(250), label = "chip")
    val unencrypted = stringResource(R.string.not_encrypted)
    val named = remember(profile.name) { flaggedName(profile.name) }
    val spoken = named.spoken(currentLocale())
    Surface(
        shape = RoundedCornerShape(50),
        color = if (active) tokens.accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, border),
        modifier = Modifier.heightIn(min = 40.dp).testTag("chip:${profile.name}")
            .semantics { selected = active; if (profile.plain) contentDescription = "$spoken, $unencrypted" else if (named.flag != null) contentDescription = spoken }
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = click),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (profile.plain) Icon(painterResource(R.drawable.ic_lock_open), null, Modifier.size(16.dp), tint = tokens.warn)
            Text(profile.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.widthIn(max = 180.dp))
        }
    }
}

/** One reason and what to do next; shown only for a failed or failing connection. */
@Composable
internal fun ProblemCard(
    visible: Boolean, look: Look, reason: String?, note: String?, next: Profile?, working: Boolean,
    tryNext: (Profile) -> Unit, findBest: (() -> Unit)?, retry: () -> Unit,
) {
    AnimatedVisibility(visible, enter = fadeIn(tween(200)) + expandVertically(), exit = fadeOut(tween(150)) + shrinkVertically()) {
        val tokens = LocalTokens.current
        val color = lookColor(look)
        Surface(shape = MaterialTheme.shapes.large, color = color.copy(alpha = if (tokens.dark) 0.10f else 0.07f),
            border = BorderStroke(1.dp, color.copy(alpha = 0.45f)), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                reason?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface) }
                note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (next != null) {
                        Button(onClick = { tryNext(next) }, enabled = !working, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.try_profile, next.name))
                        }
                    }
                    if (findBest != null) {
                        OutlinedButton(onClick = findBest, enabled = !working, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.find_best))
                        }
                    }
                    TextButton(onClick = retry, enabled = !working, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.retry))
                    }
                }
            }
        }
    }
}

/** A quiet line about the access: end date or traffic used, or why it stopped. */
@Composable
internal fun AccessLine(notice: AccessNotice) {
    val tokens = LocalTokens.current
    val color = if (notice.serious) tokens.danger else tokens.warn
    Surface(shape = MaterialTheme.shapes.medium, color = color.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.40f)), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Canvas(Modifier.size(8.dp).clearAndSetSemantics {}) { drawCircle(color) }
            Text(accessNoticeText(notice), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
