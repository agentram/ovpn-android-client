package io.github.agentram.xraykeeper.tunnel

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What it means to go around the VPN, and the search. [blocked]: Android gives these apps no network at all. */
@Composable
internal fun AppsIntro(query: String, blocked: Boolean, search: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.apps_direct_body))
        if (blocked) Text(stringResource(R.string.apps_direct_blocked), color = LocalTokens.current.warn,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedTextField(value = query, onValueChange = search, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.apps_direct_search)) }, singleLine = true)
    }
}

/** One app. The whole row is the switch, so TalkBack reads the name and the state together. */
@Composable
internal fun AppRow(app: InstalledApp, direct: Boolean, choose: (Boolean) -> Unit) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(null, app.name) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(app.name).toBitmap(ICON_PIXELS, ICON_PIXELS).asImageBitmap() }.getOrNull()
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("app:${app.name}")
        .toggleable(direct, role = Role.Switch, onValueChange = choose),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(36.dp)) { icon?.let { Image(it, null, Modifier.size(36.dp)) } }
        Text(app.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = direct, onCheckedChange = null)
    }
}

private const val ICON_PIXELS = 108

/** Stays on every page until the running VPN uses the new list. */
@Composable
internal fun ReconnectBar(reconnect: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, border = BorderStroke(1.dp, LocalTokens.current.line),
        modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.apps_direct_reconnect), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium)
                Button(onClick = reconnect, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.reconnect))
                }
            }
        }
    }
}
