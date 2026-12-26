package io.github.agentram.xraykeeper.tunnel

import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextAlign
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
import androidx.compose.material3.ScaffoldDefaults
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
import androidx.compose.ui.platform.LocalContext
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
import io.github.agentram.xraykeeper.androidbridge.Androidbridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope

private enum class Page(val label: Int) {
    Home(R.string.app_name), Profiles(R.string.choose_profile), Settings(R.string.settings), Access(R.string.manage_access),
    Best(R.string.find_best), Apps(R.string.apps_direct),
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun TunnelScreen(
    model: TunnelViewModel,
    theme: String,
    setTheme: (String) -> Unit,
    language: String,
    setLanguage: (String) -> Unit,
    ipv4Only: Boolean,
    setIpv4Only: (Boolean) -> Unit,
    reconnect: () -> Unit,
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
    val best by model.best.collectAsStateWithLifecycle()
    val offer by model.offer.collectAsStateWithLifecycle()
    val apps by model.apps.collectAsStateWithLifecycle()
    val appChoice by model.appChoice.collectAsStateWithLifecycle()
    var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        now = SystemClock.elapsedRealtime()
        model.refreshSubscriptionsOnOpen()
        model.checkApps()
    }
    LaunchedEffect(tunnel.checkedAt) {
        now = SystemClock.elapsedRealtime()
        tunnel.checkedAt?.let {
            delay((it + ConnectionPolicy.CHECK_STALE_MS - now).coerceAtLeast(0))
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
    var requestedProfile by remember { mutableStateOf<String?>(null) }
    var permissionExplanation by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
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
    var appQuery by remember { mutableStateOf("") }
    var plainSwitch by remember { mutableStateOf<Profile?>(null) }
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
    fun goBack() {
        if (page == Page.Best) model.stopSearch()
        page = if (page == Page.Access || page == Page.Apps) Page.Settings else Page.Home
    }
    BackHandler(page != Page.Home) { goBack() }
    // A page restored by the system without its results has nothing to show. Read the state of the
    // model itself: the collected one can still be empty right after a check starts.
    LaunchedEffect(page) {
        if (page == Page.Best && model.best.value == null) page = Page.Home
        if (page == Page.Apps) {
            appQuery = ""
            model.loadApps()
        }
    }
    /** The first connection explains the question of Android. With the permission there is no question, also after a restart. */
    fun ask(id: String) {
        val allowed = explainedPermission || runCatching { VpnService.prepare(context) == null }.getOrDefault(false)
        if (allowed) connect(id) else permissionExplanation = id
    }
    fun useProfile(id: String) {
        model.select(id)
        // While the VPN is on, selecting switches it; otherwise connect the new profile.
        if (tunnel.profileId == null) {
            ask(id)
        }
    }
    val asked by connectAsked.collectAsStateWithLifecycle()
    LaunchedEffect(asked, library) {
        val saved = library
        if (asked && saved != null) {
            connectAsked.value = false
            val profile = saved.active
            if (profile != null && tunnel.profileId == null) {
                page = Page.Home
                ask(profile.id)
            }
        }
    }
    fun tryProfile(id: String) {
        val target = library?.profiles?.firstOrNull { it.id == id }
        // Switching a running VPN to an unencrypted profile is never one stray tap.
        if (tunnel.profileId != null && target?.plain == true) plainSwitch = target else useProfile(id)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        topBar = {
            Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars), contentAlignment = Alignment.TopCenter) {
                Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (page != Page.Home) {
                        val back = stringResource(R.string.back)
                        IconButton(onClick = ::goBack,
                            modifier = Modifier.semantics { contentDescription = back }) {
                            Icon(painterResource(R.drawable.ic_back), null)
                        }
                    }
                    Text(stringResource(page.label), Modifier.weight(1f),
                        style = if (page == Page.Home) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold)
                    if (page == Page.Home) {
                        val settings = stringResource(R.string.settings)
                        IconButton(onClick = { page = Page.Settings }, modifier = Modifier.semantics { contentDescription = settings }) {
                            Icon(painterResource(R.drawable.ic_tune), null)
                        }
                    }
                }
            }
        },
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets.ime),
        bottomBar = { if (appChoice.reconnect && tunnel.profileId != null) ReconnectBar(reconnect) },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = scroll,
                modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
            ) {
                if (work.working) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                work.issue?.takeUnless { paste }?.let { issue -> item {
                    Signal(stringResource(issueLabel(issue)), "!", LocalSignals.current.failure)
                    if (library == null) TextButton(onClick = { model.load() }) { Text(stringResource(R.string.retry)) }
                } }
                if (work.refreshed) item { Signal(stringResource(R.string.refreshed), "✓", LocalSignals.current.verified) }
                val data = library
                if (data == null && page != Page.Settings && page != Page.Apps) {
                    if (work.issue == null) item { Text(stringResource(R.string.loading)) }
                } else when (page) {
                    Page.Home -> if (data != null) item {
                        Home(data, tunnel, presentation, work.working,
                            connect = ::ask,
                            disconnect = { stopping = true; disconnect() }, retry = retry,
                            tryProfile = ::tryProfile,
                            findBest = { page = Page.Best; model.findBest() },
                            enterCode = { model.dismiss(); paste = true }, scan = { qr = true }, resume = model::retrySetup,
                            showProfiles = { page = Page.Profiles },
                            whereCode = { codeHelp = true }, help = ::showHelp)
                    }
                    Page.Profiles -> if (data != null) {
                        item { Text(stringResource(if (tunnel.profileId == null) R.string.profile_help else R.string.profile_switch_live)) }
                        items(data.profiles, key = { it.id }) { profile ->
                            ProfileCard(profile, data.selected, !work.working,
                                select = {
                                    if (tunnel.profileId != null && profile.plain && profile.id != data.selected) {
                                        plainSwitch = profile
                                    } else {
                                        requestedProfile = profile.id
                                        model.select(profile.id)
                                    }
                                }, remove = null, working = work.working)
                        }
                    }
                    Page.Best -> best?.let { state ->
                        item { BestSummary(state, tunnel.phase.settled, model::stopSearch, model::findBest) }
                        items(state.rows, key = { it.number }) { row ->
                            BestRow(row, row == state.best, !work.working) {
                                model.stopSearch()
                                page = Page.Home
                                tryProfile(row.profile.id)
                            }
                        }
                        items(state.lastResort, key = { it.number }) { row ->
                            BestRow(row, false, !work.working) { plainSwitch = row.profile }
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
                    Page.Apps -> {
                        item { AppsIntro(appQuery, tunnel.profileId != null && TunnelRuntime.lockdown == true) { appQuery = it } }
                        val found = apps?.matching(appQuery)
                        if (found.isNullOrEmpty()) item {
                            Text(stringResource(if (found == null) R.string.loading else R.string.apps_direct_empty))
                        }
                        items(found.orEmpty(), key = { it.name }) { app ->
                            AppRow(app, app.uid in appChoice.uids) { model.chooseApp(app, it) }
                        }
                    }
                    Page.Settings -> item {
                        Settings(theme, setTheme, language, setLanguage, ipv4Only, setIpv4Only, appChoice.count,
                            chooseApps = { page = Page.Apps }, help = ::showHelp,
                            manageAccess = { page = Page.Access }, subscriptions = library?.subscriptions.orEmpty())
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
    plainSwitch?.let { profile ->
        AlertDialog(
            onDismissRequest = { plainSwitch = null },
            title = { Text(profile.name) },
            text = { Text(stringResource(R.string.plain_switch)) },
            confirmButton = { TextButton(onClick = {
                plainSwitch = null
                requestedProfile = profile.id
                if (page == Page.Best) page = Page.Home
                useProfile(profile.id)
            }) { Text(stringResource(R.string.change_profile)) } },
            dismissButton = { TextButton(onClick = { plainSwitch = null }) { Text(stringResource(R.string.cancel)) } },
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
    // An open preview is answered first.
    offer?.takeIf { work.preview == null }?.let { url ->
        AlertDialog(
            onDismissRequest = { model.answerOffer(false) },
            title = { Text(stringResource(R.string.offer_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.offer_body))
                    Text(url.server, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.offer_warning))
                }
            },
            confirmButton = { Button(onClick = { model.answerOffer(true) }, enabled = !work.working) {
                Text(stringResource(R.string.review))
            } },
            dismissButton = { TextButton(onClick = { model.answerOffer(false) }) { Text(stringResource(R.string.cancel)) } },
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
    connect: (String) -> Unit, disconnect: () -> Unit, retry: () -> Unit, tryProfile: (String) -> Unit, findBest: () -> Unit,
    enterCode: () -> Unit, scan: () -> Unit, resume: () -> Unit,
    showProfiles: () -> Unit, whereCode: () -> Unit, help: () -> Unit,
) {
    val selected = library.active
    val engaged = tunnel.profileId != null
    val phase = presentation.phase
    val look = look(phase)
    val source = library.subscriptions.firstOrNull { source -> source.profiles.any { it.id == selected?.id } }
    val notice = accessNotice(source?.access, System.currentTimeMillis())
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
        if (library.needsNewAccess) {
            Panel {
                Text(stringResource(R.string.legacy_access))
                if (library.profiles.isNotEmpty()) TextButton(onClick = enterCode) {
                    Text(stringResource(R.string.add_subscription))
                }
            }
        }
        if (library.profiles.isEmpty() && !engaged) {
            Onboarding(library, working, enterCode, scan, resume, whereCode)
            return@Column
        }
        val action = when {
            phase == Phase.Disconnecting -> R.string.disconnecting
            !engaged -> R.string.connect
            phase == Phase.Connecting || phase == Phase.Verifying -> R.string.cancel
            else -> R.string.disconnect
        }
        ConnectOrb(look, stringResource(action), enabled = phase != Phase.Disconnecting && (engaged || (!working && selected != null))) {
            if (engaged) disconnect() else selected?.let { connect(it.id) }
        }
        val detail = when {
            phase == Phase.Idle -> stringResource(R.string.tap_to_connect)
            (phase == Phase.Connecting || phase == Phase.Reconnecting) && tunnel.issue == "network_missing" ->
                stringResource(R.string.network_missing)
            phase == Phase.Connecting -> stringResource(R.string.connecting_detail)
            phase == Phase.Connected && !presentation.stale -> stringResource(R.string.check_ok)
            phase == Phase.Unverified && engaged -> stringResource(R.string.route_held)
            phase == Phase.Error && !engaged -> stringResource(R.string.regular_internet)
            else -> null
        }
        StatusText(stringResource(presentation.label), detail, look)
        RouteLine(selected?.name, look)
        notice?.let { AccessLine(it) }
        val failing = (phase == Phase.Error || phase == Phase.Unverified) && selected != null
        val reason = when {
            notice?.blocking == true -> null
            else -> tunnel.issue?.takeUnless { it == "network_missing" && phase != Phase.Error }?.let { stringResource(issueLabel(it)) }
        }
        val next = nextProfile(library.profiles, selected?.id)
            ?.takeIf { notice?.blocking != true && failureReason(tunnel.issue).suggestsAnotherProfile }
        val search = findBest.takeIf { library.canFindBest && notice?.blocking != true }
        val problem = failing && (reason != null || next != null)
        ProblemCard(problem, look, reason, null, next, working,
            tryNext = { tryProfile(it.id) }, findBest = search,
            retry = { if (engaged) retry() else selected?.let { connect(it.id) } })
        if (library.profiles.isNotEmpty()) {
            ProfileChips(library.profiles, selected?.id, enabled = !working && phase != Phase.Disconnecting) {
                if (it.id != selected?.id) tryProfile(it.id)
            }
            if (search != null && !problem) {
                OutlinedButton(onClick = search, enabled = !working && phase.settled, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.find_best))
                }
            }
            TextButton(onClick = showProfiles, enabled = !working && phase != Phase.Disconnecting) {
                Text(stringResource(if (selected == null) R.string.choose_profile else R.string.change_profile))
            }
        }
        TextButton(onClick = help) {
            Icon(painterResource(R.drawable.ic_help), null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.something_wrong))
        }
    }
}

@Composable
private fun Onboarding(
    library: Library, working: Boolean, enterCode: () -> Unit, scan: () -> Unit, resume: () -> Unit, whereCode: () -> Unit,
) {
    val tokens = LocalTokens.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Spacer(Modifier.height(12.dp))
        Icon(painterResource(R.drawable.ic_tunnel), null, Modifier.size(72.dp), tint = tokens.accent)
        Text(stringResource(R.string.add_subscription), style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text(stringResource(R.string.scan_or_paste), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (library.subscriptions.any { it.disabled }) {
            Signal(stringResource(R.string.subscription_disabled), "!", LocalSignals.current.failure)
        }
        if (library.pending != null) {
            Button(onClick = resume, enabled = !working, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Text(stringResource(R.string.resume_setup))
            }
        }
        SetupButtons(working, enterCode, scan, whereCode)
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
    val skipped = source.rejected.count { it.issue == "unsupported_profile" }
    if (!source.disabled && skipped > 0) Text(stringResource(R.string.subscription_skipped, skipped),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SetupButtons(working: Boolean, enterCode: () -> Unit, scan: () -> Unit, whereCode: () -> Unit) {
    Button(onClick = scan, enabled = !working, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Icon(painterResource(R.drawable.ic_qr), null, Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.scan_qr))
    }
    OutlinedButton(onClick = enterCode, enabled = !working, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Icon(painterResource(R.drawable.ic_paste), null, Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.enter_code))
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
                if (profile.plain) Text(stringResource(R.string.not_encrypted), style = MaterialTheme.typography.bodySmall,
                    color = LocalTokens.current.warn)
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
                preview.source?.let(::subscriptionUrl)?.let { Text(stringResource(R.string.preview_server, it.server)) }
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
    directApps: Int, chooseApps: () -> Unit,
    help: () -> Unit,
    manageAccess: () -> Unit,
    subscriptions: List<Subscription>,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Panel {
            SectionTitle(R.string.section_access)
            val now = System.currentTimeMillis()
            subscriptions.forEach { AccessSummary(it, now) }
            OutlinedButton(onClick = manageAccess, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.manage_access))
            }
        }
        Panel {
            SectionTitle(R.string.theme)
            Choice(R.string.theme_dark, theme == "dark") { setTheme("dark") }
            Choice(R.string.theme_light, theme == "light") { setTheme("light") }
            Choice(R.string.theme_phone, theme == "system") { setTheme("system") }
        }
        Panel {
            SectionTitle(R.string.language)
            Choice(R.string.language_system, language.isEmpty()) { setLanguage("") }
            Choice(R.string.language_en, language == "en") { setLanguage("en") }
            Choice(R.string.language_ru, language == "ru") { setLanguage("ru") }
            Choice(R.string.language_zh, language.startsWith("zh")) { setLanguage("zh-CN") }
        }
        Panel {
            SectionTitle(R.string.section_connection)
            Text(stringResource(R.string.ip_mode), style = MaterialTheme.typography.titleSmall)
            Choice(R.string.ip_mode_compatibility, ipv4Only) { setIpv4Only(true) }
            Choice(R.string.ip_mode_dual_stack, !ipv4Only) { setIpv4Only(false) }
            Text(stringResource(R.string.ip_mode_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Panel {
            SectionTitle(R.string.apps_direct)
            Text(if (directApps == 0) stringResource(R.string.apps_direct_none) else stringResource(R.string.apps_direct_count, directApps))
            OutlinedButton(onClick = chooseApps, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.apps_direct_choose))
            }
        }
        Panel {
            SectionTitle(R.string.about)
            val core = remember { Androidbridge.coreVersion() }
            Text(stringResource(R.string.version_app, BuildConfig.VERSION_NAME))
            Text(stringResource(R.string.version_core, core), color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = help) { Text(stringResource(R.string.help_title)) }
        }
        Panel {
            SectionTitle(R.string.privacy)
            Text(stringResource(R.string.privacy_body), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** End date and traffic of one access, when the provider reports them. */
@Composable
private fun AccessSummary(source: Subscription, now: Long) {
    val access = source.access ?: return
    val context = LocalContext.current
    val tokens = LocalTokens.current
    accessNotice(access, now)?.takeIf { it.serious }?.let { AccessLine(it); return }
    access.expiresAt?.let {
        Text(stringResource(R.string.access_until, formatDay(it)),
            color = if (access.endsSoon(now)) tokens.warn else MaterialTheme.colorScheme.onSurface)
    }
    if (access.totalBytes != null && access.usedBytes != null) {
        Text(stringResource(R.string.access_used, android.text.format.Formatter.formatShortFileSize(context, access.usedBytes),
            android.text.format.Formatter.formatShortFileSize(context, access.totalBytes)),
            color = if (access.nearQuota) tokens.warn else MaterialTheme.colorScheme.onSurface)
        LinearProgressIndicator(
            progress = { (access.usedBytes.toFloat() / access.totalBytes).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = if (access.nearQuota) tokens.warn else tokens.accent, trackColor = tokens.line,
        )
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
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, LocalTokens.current.line)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun SectionTitle(id: Int) = Text(stringResource(id), style = MaterialTheme.typography.labelLarge,
    fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Signal(text: String, symbol: String, color: Color, reservedLabels: List<Int> = emptyList()) {
    Surface(
        color = color.copy(alpha = 0.10f),
        shape = MaterialTheme.shapes.medium,
        border = androidx.compose.foundation.BorderStroke(1.dp, color.copy(alpha = 0.35f)),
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
                Text(text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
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
