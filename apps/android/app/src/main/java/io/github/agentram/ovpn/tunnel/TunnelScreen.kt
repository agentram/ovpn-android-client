package io.github.agentram.ovpn.tunnel

import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.agentram.ovpn.androidbridge.Androidbridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope

private enum class Page(val label: Int) {
    Home(R.string.app_name), Profiles(R.string.choose_profile), Settings(R.string.settings), Access(R.string.manage_access),
}

@Composable
internal fun TunnelScreen(
    model: TunnelViewModel,
    theme: String,
    setTheme: (String) -> Unit,
    language: String,
    setLanguage: (String) -> Unit,
    ipv4Only: Boolean,
    setIpv4Only: (Boolean) -> Unit,
    connect: (String) -> Unit,
    disconnect: () -> Unit,
    retry: () -> Unit,
    scan: () -> Unit,
    chooseImage: () -> Unit,
    shareReport: (String) -> Unit,
) {
    val library by model.library.collectAsStateWithLifecycle()
    val tunnel by model.tunnel.collectAsStateWithLifecycle()
    val work by model.work.collectAsStateWithLifecycle()
    val diagnostic by model.diagnostic.collectAsStateWithLifecycle()
    val diagnosticRoute by model.diagnosticRoute.collectAsStateWithLifecycle()
    val collect by model.collect.collectAsStateWithLifecycle()
    var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        now = SystemClock.elapsedRealtime()
        model.refreshSubscriptionsOnOpen()
    }
    LaunchedEffect(tunnel.checkedAt) {
        now = SystemClock.elapsedRealtime()
        tunnel.checkedAt?.let {
            delay((it + TunnelRuntime.CHECK_INTERVAL - now).coerceAtLeast(0))
            now = SystemClock.elapsedRealtime()
        }
    }
    val snackbar = remember { SnackbarHostState() }
    val recognized = stringResource(R.string.qr_recognized)
    LaunchedEffect(work.recognizedQr) {
        if (work.recognizedQr) {
            try { snackbar.showSnackbar(recognized, duration = SnackbarDuration.Short) }
            finally { model.consumeQrNotice() }
        }
    }
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var paste by remember { mutableStateOf(false) }
    var submittingCode by remember { mutableStateOf(false) }
    var codeHelp by remember { mutableStateOf(false) }
    var targetProfile by remember { mutableStateOf<Profile?>(null) }
    var requestedProfile by remember { mutableStateOf<String?>(null) }
    var permissionExplanation by remember { mutableStateOf<String?>(null) }
    var explainedPermission by rememberSaveable { mutableStateOf(false) }
    var stopping by remember { mutableStateOf(false) }
    val presentation = connectionPresentation(tunnel, library?.selected, stopping, now)
    LaunchedEffect(page) { snackbar.currentSnackbarData?.dismiss() }
    LaunchedEffect(tunnel.profileId) {
        if (tunnel.profileId == null) stopping = false
    }
    LaunchedEffect(stopping) {
        if (stopping) {
            delay(3_000)
            stopping = false
        }
    }
    LaunchedEffect(work.working, submittingCode, requestedProfile, library?.selected) {
        if (!work.working && submittingCode) {
            if (work.issue == null) paste = false
            submittingCode = false
        }
        if (!work.working && requestedProfile != null && (work.issue != null || library?.selected == requestedProfile)) {
            if (work.issue == null && library?.selected == requestedProfile && page == Page.Profiles) page = Page.Home
            requestedProfile = null
        }
    }
    var removal by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    var qr by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var reportExpanded by remember { mutableStateOf(false) }
    fun showHelp() {
        reportExpanded = false
        model.resetCollection()
        help = true
    }
    fun reportSources() = library?.subscriptions.orEmpty()
        .filter { source -> source.profiles.any { it.id == library?.selected } }
        .ifEmpty { library?.subscriptions.orEmpty().take(1) }
    fun currentReport() = connectionReport(BuildConfig.VERSION_NAME, Androidbridge.coreVersion(),
        Build.VERSION.SDK_INT, TunnelRuntime.reports.events, reportSources(), work.issue, BuildConfig.VERSION_CODE,
        recentProfiles = TunnelRuntime.reports.recentProfiles(),
        diagnosticWithoutProfile = TunnelRuntime.reports.diagnosticWithoutProfile,
        trafficTrace = TunnelRuntime.reports.trafficTrace)

    val scroll = rememberLazyListState()
    LaunchedEffect(page, work.issue, work.refreshed) {
        scroll.scrollToItem(0)
    }
    BackHandler(page != Page.Home) { page = if (page == Page.Access) Page.Settings else Page.Home }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = scroll,
                modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 20.dp),
            ) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(page.label), Modifier.weight(1f),
                            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = {
                            page = when (page) {
                                Page.Home -> Page.Settings
                                Page.Access -> Page.Settings
                                else -> Page.Home
                            }
                        }) { Text(stringResource(if (page == Page.Home) R.string.settings else R.string.back)) }
                    }
                }
                if (work.working) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                work.issue?.takeUnless { paste }?.let { issue -> item {
                    Signal(stringResource(issueLabel(issue)), "!", LocalSignals.current.failure)
                    if (library == null) TextButton(onClick = { model.load() }) { Text(stringResource(R.string.retry)) }
                } }
                if (work.refreshed) item { Signal(stringResource(R.string.refreshed), "✓", LocalSignals.current.verified) }
                val data = library
                if (data == null && page != Page.Settings) {
                    if (work.issue == null) item { Text(stringResource(R.string.loading)) }
                } else when (page) {
                    Page.Home -> if (data != null) item {
                        Home(data, tunnel, presentation, work.working,
                            connect = { id -> if (explainedPermission) connect(id) else permissionExplanation = id },
                            disconnect = { stopping = true; disconnect() }, retry = retry,
                            tryProfile = { id ->
                                model.select(id)
                                // While the VPN is on, selecting switches it; otherwise connect the new profile.
                                if (tunnel.profileId == null) {
                                    if (explainedPermission) connect(id) else permissionExplanation = id
                                }
                            },
                            enterCode = { model.dismiss(); paste = true }, scan = { qr = true }, resume = model::retrySetup,
                            showProfiles = { page = Page.Profiles },
                            whereCode = { codeHelp = true })
                        TextButton(onClick = ::showHelp) { Text(stringResource(R.string.help_title)) }
                    }
                    Page.Profiles -> if (data != null) {
                        item { Text(stringResource(if (tunnel.profileId == null) R.string.profile_help else R.string.profile_switch_live)) }
                        items(data.profiles, key = { it.id }) { profile ->
                            ProfileCard(profile, data.selected, !work.working,
                                select = {
                                    if (profile.id != data.selected && tunnel.profileId != null) {
                                        targetProfile = profile
                                    } else {
                                        requestedProfile = profile.id
                                        model.select(profile.id)
                                    }
                                }, remove = null, working = work.working)
                        }
                    }
                    Page.Access -> if (data != null) {
                        item {
                            Panel {
                                SectionTitle(R.string.add_subscription)
                                Text(stringResource(R.string.subscription_intro))
                                if (data.pending != null) {
                                    Button(onClick = model::retrySetup, enabled = !work.working) { Text(stringResource(R.string.resume_setup)) }
                                }
                                SetupButtons(work.working, { model.dismiss(); paste = true }, { qr = true }, { codeHelp = true })
                            }
                        }
                        if (data.manual.isNotEmpty() || data.cachedAccess.isNotEmpty()) item { SectionTitle(R.string.manual_profiles) }
                        items(data.manual + data.cachedAccess, key = { it.id }) { profile ->
                            ProfileCard(profile, data.selected, !work.working,
                                select = { model.select(profile.id) }, remove = {
                                    removal = profile.name to { model.removeProfile(profile.id) }
                                }, working = work.working)
                        }
                        data.subscriptions.forEach { source ->
                            item(key = source.id) {
                                Panel {
                                    SectionTitle(R.string.subscription)
                                    Text(source.host)
                                    SubscriptionStatus(source)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = { model.refresh(source) }, enabled = !work.working) {
                                            Text(stringResource(R.string.refresh))
                                        }
                                        TextButton(onClick = {
                                            removal = source.host to { model.removeSubscription(source.id) }
                                        }, enabled = !work.working) { Text(stringResource(R.string.remove)) }
                                    }
                                }
                            }
                            items(source.profiles, key = { it.id }) { profile ->
                                ProfileCard(profile, data.selected, !work.working,
                                    select = { model.select(profile.id) }, remove = null, working = work.working)
                            }
                        }
                    }
                    Page.Settings -> item {
                        Settings(theme, setTheme, language, setLanguage, ipv4Only, setIpv4Only, help = ::showHelp,
                            manageAccess = { page = Page.Access })
                    }
                }
            }
        }
    }
    if (paste) PasteDialog(
        working = work.working, issue = work.issue,
        close = { if (!work.working) { paste = false; model.dismiss() } },
        review = { submittingCode = true; model.preview(it) },
    )
    targetProfile?.let { profile ->
        AlertDialog(
            onDismissRequest = { targetProfile = null },
            title = { Text(profile.name) },
            text = { Text(stringResource(R.string.profile_switch_live)) },
            confirmButton = { TextButton(onClick = {
                targetProfile = null
                requestedProfile = profile.id
                model.select(profile.id)
            }) { Text(stringResource(R.string.change_profile)) } },
            dismissButton = { TextButton(onClick = { targetProfile = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (codeHelp) AlertDialog(
        onDismissRequest = { codeHelp = false },
        title = { Text(stringResource(R.string.where_code)) },
        text = { Text(stringResource(R.string.subscription_intro)) },
        confirmButton = { TextButton(onClick = { codeHelp = false }) { Text(stringResource(R.string.close)) } },
    )
    permissionExplanation?.let { id ->
        AlertDialog(
            onDismissRequest = { permissionExplanation = null },
            title = { Text(stringResource(R.string.permission_title)) },
            text = { Text(stringResource(R.string.permission_body)) },
            confirmButton = { TextButton(onClick = {
                permissionExplanation = null
                explainedPermission = true
                connect(id)
            }) { Text(stringResource(R.string.continue_action)) } },
            dismissButton = { TextButton(onClick = { permissionExplanation = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (qr) {
        AlertDialog(
            onDismissRequest = { qr = false },
            title = { Text(stringResource(R.string.scan_qr)) },
            text = { Text(stringResource(R.string.qr_options)) },
            confirmButton = { TextButton(onClick = { qr = false; scan() }) { Text(stringResource(R.string.use_camera)) } },
            dismissButton = { TextButton(onClick = { qr = false; chooseImage() }) { Text(stringResource(R.string.choose_image)) } },
        )
    }
    if (help) {
        AlertDialog(
            onDismissRequest = { help = false },
            title = { Text(stringResource(R.string.help_title)) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (library?.profiles.isNullOrEmpty() && tunnel.profileId == null) {
                        Text(stringResource(R.string.subscription_intro))
                    } else {
                        Text(stringResource(presentation.label), style = MaterialTheme.typography.titleMedium)
                        val next = when (presentation.phase) {
                            Phase.Connected -> R.string.help_ready
                            Phase.Idle -> if (work.issue == null) R.string.help_connect else R.string.help_try_profile
                            Phase.Error, Phase.Unverified -> when (tunnel.transport) {
                                ReportTransport.XhttpPlain, ReportTransport.XhttpEncrypted -> R.string.help_xhttp_trial
                                else -> R.string.help_try_profile
                            }
                            else -> R.string.help_wait
                        }
                        Text(stringResource(next))
                    }
                    DiagnosticCollection(collect, diagnostic.outcomeFor(diagnosticRoute), model::collectReport,
                        model::finishCollecting, shareReport)
                    TextButton(onClick = { reportExpanded = !reportExpanded }) {
                        Text(stringResource(if (reportExpanded) R.string.hide_technical_details else R.string.show_technical_details))
                    }
                    if (reportExpanded) Text(currentReport(), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { model.shareNow(shareReport) }, enabled = !collect.busy) {
                    Text(stringResource(R.string.share_report))
                }
            },
            dismissButton = { TextButton(onClick = { help = false }) { Text(stringResource(R.string.close)) } },
        )
    }
    work.preview?.let { PreviewDialog(it, model::dismiss, model::save) }
    removal?.let { (name, remove) ->
        AlertDialog(
            onDismissRequest = { removal = null },
            title = { Text(stringResource(R.string.remove_title, name)) },
            text = { Text(stringResource(R.string.remove_body)) },
            confirmButton = { TextButton(onClick = { removal = null; remove() }) { Text(stringResource(R.string.remove)) } },
            dismissButton = { TextButton(onClick = { removal = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun Home(
    library: Library, tunnel: TunnelState, presentation: ConnectionPresentation, working: Boolean,
    connect: (String) -> Unit, disconnect: () -> Unit, retry: () -> Unit, tryProfile: (String) -> Unit,
    enterCode: () -> Unit, scan: () -> Unit, resume: () -> Unit,
    showProfiles: () -> Unit, whereCode: () -> Unit,
) {
    val selected = library.active
    val engaged = tunnel.profileId != null
    val signals = LocalSignals.current
    val phase = presentation.phase
    val (icon, color) = when (phase) {
        Phase.Idle -> "○" to MaterialTheme.colorScheme.onSurfaceVariant
        Phase.Connected -> "✓" to signals.verified
        Phase.Error -> "!" to signals.failure
        else -> "◷" to signals.pending
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (library.needsNewAccess) {
            Panel {
                Text(stringResource(R.string.legacy_access))
                if (library.profiles.isNotEmpty()) TextButton(onClick = enterCode) {
                    Text(stringResource(R.string.add_subscription))
                }
            }
        }
        Panel {
            if (library.profiles.isEmpty() && !engaged) {
                SectionTitle(R.string.add_subscription)
                Text(stringResource(R.string.subscription_intro))
                if (library.subscriptions.any { it.disabled }) {
                    Text(stringResource(R.string.subscription_disabled), color = signals.failure)
                }
                if (library.pending != null) {
                    Button(onClick = resume, enabled = !working) { Text(stringResource(R.string.resume_setup)) }
                }
                SetupButtons(working, enterCode, scan, whereCode)
            } else {
                Signal(stringResource(presentation.label), icon, color,
                    reservedLabels = Phase.entries.map { it.label } + R.string.check_stale)
                if (engaged || selected != null) {
                    Button(
                        onClick = { if (engaged) disconnect() else selected?.let { connect(it.id) } },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        enabled = phase != Phase.Disconnecting && (engaged || !working),
                        colors = if (engaged) ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.primary,
                        ) else ButtonDefaults.buttonColors(),
                    ) {
                        val action = when {
                            phase == Phase.Disconnecting -> R.string.disconnecting
                            !engaged -> R.string.connect
                            phase == Phase.Connecting || phase == Phase.Verifying -> R.string.cancel
                            else -> R.string.disconnect
                        }
                        Box(contentAlignment = Alignment.Center) {
                            for (label in listOf(R.string.connect, R.string.disconnect, R.string.cancel, R.string.disconnecting)) {
                                Text(stringResource(label), Modifier.alpha(0f).clearAndSetSemantics {})
                            }
                            Text(stringResource(action))
                        }
                    }
                }
                if (library.profiles.isNotEmpty()) {
                    val chooser = stringResource(if (selected == null) R.string.choose_profile else R.string.change_profile)
                    OutlinedButton(onClick = showProfiles, enabled = !working && phase != Phase.Disconnecting,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = chooser }) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stringResource(R.string.profile_label), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(selected?.name ?: chooser, color = MaterialTheme.colorScheme.onSurface)
                        }
                        Text("›", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleLarge)
                    }
                }
                library.subscriptions.firstOrNull { source -> source.profiles.any { it.id == selected?.id } }
                    ?.let { SubscriptionStatus(it) }
                if (engaged && (phase == Phase.Unverified || phase == Phase.Reconnecting)) {
                    Text(stringResource(R.string.route_held), style = MaterialTheme.typography.bodyMedium)
                }
                tunnel.issue?.let { Text(stringResource(issueLabel(it)), style = MaterialTheme.typography.bodyMedium) }
                if (phase == Phase.Error && !engaged) {
                    Text(stringResource(R.string.regular_internet), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if ((phase == Phase.Error || phase == Phase.Unverified) && selected != null) {
                    val next = nextProfile(library.profiles, selected.id)
                        ?.takeIf { failureReason(tunnel.issue).suggestsAnotherProfile }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (next != null) {
                            Button(onClick = { tryProfile(next.id) }, enabled = !working) {
                                Text(stringResource(R.string.try_profile, next.name))
                            }
                        }
                        TextButton(onClick = { if (engaged) retry() else connect(selected.id) }, enabled = !working) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubscriptionStatus(source: Subscription) {
    if (source.disabled) {
        Text(stringResource(R.string.subscription_disabled), style = MaterialTheme.typography.bodyMedium)
    } else if (source.updatedAt > 0) {
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            .format(java.util.Date(source.updatedAt))
        Text(stringResource(R.string.subscription_updated, date),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SetupButtons(working: Boolean, enterCode: () -> Unit, scan: () -> Unit, whereCode: () -> Unit) {
    Button(onClick = enterCode, enabled = !working, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(R.string.enter_code))
    }
    OutlinedButton(onClick = scan, enabled = !working, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(R.string.scan_qr))
    }
    TextButton(onClick = whereCode) { Text(stringResource(R.string.where_code)) }
}

@Composable
private fun ProfileCard(profile: Profile, selected: String?, canSelect: Boolean, select: () -> Unit, remove: (() -> Unit)?, working: Boolean) {
    Panel {
        Row(
            Modifier.fillMaxWidth().selectable(selected == profile.id, canSelect, Role.RadioButton, onClick = select),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RadioButton(selected = selected == profile.id, enabled = canSelect, onClick = null)
            Column(Modifier.weight(1f)) {
                Text(profile.name, style = MaterialTheme.typography.titleMedium)
            }
        }
        if (remove != null) TextButton(onClick = remove, enabled = !working) { Text(stringResource(R.string.remove)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PasteDialog(working: Boolean, issue: String?, close: () -> Unit, review: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val clipboard = LocalClipboard.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    fun submit(value: String) {
        if (working || value.isBlank()) return
        focus.clearFocus()
        keyboard?.hide()
        review(value)
    }
    AlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(R.string.enter_code)) },
        text = {
            Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text, onValueChange = { if (it.length <= 1024 * 1024) text = it },
                    modifier = Modifier.fillMaxWidth(), enabled = !working,
                    label = { Text(stringResource(R.string.import_hint)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit(text) }),
                    singleLine = true,
                )
                TextButton(onClick = {
                    scope.launch {
                        val data = clipboard.getClipEntry()?.clipData
                        val pasted = data?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                        if (pasted != null && pasted.length <= 1024 * 1024) text = pasted
                    }
                }, enabled = !working) { Text(stringResource(R.string.paste_link)) }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                issue?.let { Signal(stringResource(issueLabel(it)), "!", LocalSignals.current.failure) }
            }
        },
        confirmButton = { Button(onClick = { submit(text) }, enabled = !working && text.isNotBlank()) {
            Text(stringResource(R.string.review))
        } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun PreviewDialog(preview: ImportPreview, close: () -> Unit, save: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.preview_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.preview_count, preview.compatible.size, preview.rows.size))
                LazyColumn(Modifier.heightIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(preview.rows) { row ->
                        Column {
                            Text(row.name, style = MaterialTheme.typography.titleMedium)
                            row.issue?.let { Text(stringResource(issueLabel(it)), color = LocalSignals.current.pending) }
                        }
                    }
                }
            }
        },
        confirmButton = { Button(onClick = save, enabled = preview.compatible.isNotEmpty()) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Settings(
    theme: String, setTheme: (String) -> Unit, language: String, setLanguage: (String) -> Unit,
    ipv4Only: Boolean, setIpv4Only: (Boolean) -> Unit,
    help: () -> Unit,
    manageAccess: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        OutlinedButton(onClick = manageAccess, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.manage_access)) }
        Panel {
            SectionTitle(R.string.language)
            Choice(R.string.language_system, language.isEmpty()) { setLanguage("") }
            Choice(R.string.language_en, language == "en") { setLanguage("en") }
            Choice(R.string.language_ru, language == "ru") { setLanguage("ru") }
            Choice(R.string.language_zh, language.startsWith("zh")) { setLanguage("zh-CN") }
        }
        TextButton(onClick = help) { Text(stringResource(R.string.help_title)) }
        Panel {
            SectionTitle(R.string.theme)
            Choice(R.string.theme_system, theme == "system") { setTheme("system") }
            Choice(R.string.theme_light, theme == "light") { setTheme("light") }
            Choice(R.string.theme_dark, theme == "dark") { setTheme("dark") }
        }
        Panel {
            SectionTitle(R.string.ip_mode)
            Choice(R.string.ip_mode_compatibility, ipv4Only) { setIpv4Only(true) }
            Choice(R.string.ip_mode_dual_stack, !ipv4Only) { setIpv4Only(false) }
            Text(stringResource(R.string.ip_mode_hint))
        }
        Panel {
            SectionTitle(R.string.about)
            val core = remember { Androidbridge.coreVersion() }
            Text(stringResource(R.string.version_app, BuildConfig.VERSION_NAME))
            Text(stringResource(R.string.version_core, core))
        }
        Panel {
            SectionTitle(R.string.privacy)
            Text(stringResource(R.string.privacy_body))
        }
    }
}

@Composable
private fun Choice(label: Int, selected: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = click),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RadioButton(selected = selected, onClick = null)
        Text(stringResource(label))
    }
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun SectionTitle(id: Int) = Text(stringResource(id), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

@Composable
private fun Signal(text: String, symbol: String, color: Color, reservedLabels: List<Int> = emptyList()) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(symbol, Modifier.clearAndSetSemantics {}, color = color, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.bodyMedium)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                for (label in reservedLabels) {
                    Text(stringResource(label), Modifier.alpha(0f).clearAndSetSemantics {},
                        style = MaterialTheme.typography.bodyMedium)
                }
                Text(text, color = color, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun DiagnosticCollection(
    state: CollectState,
    check: DiagnosticOutcome?,
    collect: () -> Unit,
    finish: () -> Unit,
    share: (String) -> Unit,
) {
    HorizontalDivider()
    Text(stringResource(R.string.collect_title), style = MaterialTheme.typography.titleSmall)
    when (state.step) {
        CollectStep.Idle -> Text(stringResource(R.string.collect_intro))
        CollectStep.Checking -> Text(stringResource(R.string.collect_checking))
        CollectStep.Recording -> Text(stringResource(R.string.collect_recording, state.secondsLeft))
        CollectStep.Building -> Text(stringResource(R.string.collect_building))
        CollectStep.Ready -> {
            Text(stringResource(R.string.collect_ready))
            val result = when (check) {
                DiagnosticOutcome.Passed -> R.string.diagnostic_passed
                DiagnosticOutcome.Failed -> R.string.diagnostic_failed
                DiagnosticOutcome.RouteChanged -> R.string.diagnostic_changed
                DiagnosticOutcome.Unavailable, null -> null
            }
            result?.let { Text(stringResource(it)) }
            if (state.end == CollectionEnd.NotConnected) Text(stringResource(R.string.collect_not_connected))
        }
    }
    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    when (state.step) {
        CollectStep.Recording -> OutlinedButton(onClick = finish, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.collect_finish))
        }
        CollectStep.Ready -> {
            Text(stringResource(R.string.report_privacy), style = MaterialTheme.typography.bodySmall)
            Button(onClick = { state.report?.let(share) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.share_diagnostic_report))
            }
            TextButton(onClick = collect) { Text(stringResource(R.string.collect_again)) }
        }
        else -> Button(onClick = collect, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.collect_report))
        }
    }
}
