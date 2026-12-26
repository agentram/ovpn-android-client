package io.github.agentram.xraykeeper.tunnel

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** What the check does or found, and the button that stops or repeats it. A new check waits until the VPN has [settled]. */
@Composable
internal fun BestSummary(state: BestConnection, settled: Boolean, stop: () -> Unit, again: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val text = when {
            state.running -> R.string.best_intro
            state.interrupted -> R.string.best_interrupted
            state.best != null -> R.string.best_pick
            state.lastResort.isNotEmpty() -> R.string.best_plain
            state.done == state.rows.size -> R.string.best_none
            else -> R.string.best_stopped
        }
        Text(stringResource(text), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (state.running) {
            LinearProgressIndicator(progress = { state.done.toFloat() / state.rows.size.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth())
            Text(stringResource(R.string.best_progress, state.done, state.rows.size),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedButton(onClick = if (state.running) stop else again, enabled = state.running || settled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(if (state.running) R.string.cancel else R.string.best_again))
        }
    }
}

/** One connection that works, or an unencrypted one that was not checked. A tap uses it, also during the check. */
@Composable
internal fun BestRow(row: CheckRow, best: Boolean, enabled: Boolean, use: () -> Unit) {
    val tokens = LocalTokens.current
    val works = row.state as? CheckState.Works
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (best) tokens.green else tokens.line),
        modifier = Modifier.fillMaxWidth().testTag("best:${row.number}")
            .clickable(enabled = enabled && (works != null || row.state == CheckState.NotChecked), role = Role.Button, onClick = use)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.best_row, row.number), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                Text(row.profile.name, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (row.profile.plain) Text(stringResource(R.string.not_encrypted), style = MaterialTheme.typography.bodySmall,
                    color = tokens.warn)
            }
            Text(
                when (row.state) {
                    CheckState.Waiting -> stringResource(R.string.best_waiting)
                    CheckState.Checking -> stringResource(R.string.best_checking)
                    CheckState.Failed -> stringResource(R.string.best_failed)
                    CheckState.NotChecked -> stringResource(R.string.best_not_checked)
                    is CheckState.Works -> stringResource(when (row.state.speed) {
                        Speed.Fast -> R.string.speed_fast
                        Speed.Normal -> R.string.speed_normal
                        Speed.Slow -> R.string.speed_slow
                    }, row.state.delayMs)
                },
                style = MaterialTheme.typography.labelLarge,
                color = when (works?.speed) {
                    Speed.Fast -> tokens.green
                    Speed.Normal -> MaterialTheme.colorScheme.onSurface
                    Speed.Slow -> tokens.warn
                    null -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}
