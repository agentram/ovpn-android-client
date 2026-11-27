package io.github.agentram.ovpn.tunnel

import android.app.Application
import android.net.ConnectivityManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.agentram.ovpn.androidbridge.Androidbridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import kotlin.time.TimeSource

internal data class WorkState(
    val working: Boolean = false,
    val preview: ImportPreview? = null,
    val issue: String? = null,
    val refreshed: Boolean = false,
    val recognizedQr: Boolean = false,
)

internal data class DiagnosticProgress(
    val running: Boolean = false,
    val outcome: DiagnosticOutcome? = null,
    val route: DiagnosticRoute? = null,
) {
    fun outcomeFor(current: DiagnosticRoute?) =
        outcome.takeIf { route === current || it == DiagnosticOutcome.RouteChanged }
}

internal class TunnelViewModel(application: Application) : AndroidViewModel(application) {
    private val store = application.profiles
    private val updater = (application as TunnelApp).subscriptionRefresh
    val library = store.state
    val tunnel = TunnelRuntime.state
    private val mutable = MutableStateFlow(WorkState())
    val work = mutable.asStateFlow()
    private val mutableDiagnostic = MutableStateFlow(DiagnosticProgress())
    val diagnostic = mutableDiagnostic.asStateFlow()
    val diagnosticRoute = TunnelRuntime.diagnosticRoute
    private val mutableTrafficTrace = MutableStateFlow(TrafficTraceState.Idle)
    val trafficTrace = mutableTrafficTrace.asStateFlow()
    private val traceStopRequested = MutableStateFlow(false)

    fun stopTraffic() {
        if (mutableTrafficTrace.value == TrafficTraceState.Recording) traceStopRequested.value = true
    }

    fun recordTraffic() {
        if (mutableTrafficTrace.value == TrafficTraceState.Recording) return
        val route = diagnosticRoute.value
        val startedAt = Instant.now()
        val elapsed = TimeSource.Monotonic.markNow()
        val network = tunnel.value.network
        if (route == null || !Androidbridge.startTrafficTrace()) {
            mutableTrafficTrace.value = TrafficTraceState.Unavailable
            return
        }
        traceStopRequested.value = false
        mutableTrafficTrace.value = TrafficTraceState.Recording
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            collectTrafficTrace(diagnosticRoute, route, traceStopRequested, Androidbridge::finishTrafficTrace, { end, summary ->
                TunnelRuntime.reports.trafficTrace = TrafficTraceReport(
                    startedAt, route.engineRun, end, summary, route.attempt,
                    elapsed.elapsedNow().inWholeMilliseconds, network, route.endpointFamily,
                )
                mutableTrafficTrace.value = TrafficTraceState.Ready
            })
        }
    }

    fun runDiagnostic() {
        if (mutableDiagnostic.value.running) return
        val state = tunnel.value
        val route = diagnosticRoute.value
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        mutableDiagnostic.value = DiagnosticProgress(running = true)
        viewModelScope.launch {
            val result = diagnoseRoute(cm, diagnosticRoute, route, state)
            TunnelRuntime.reports.recordDiagnostic(state.profileId, result)
            mutableDiagnostic.value = DiagnosticProgress(outcome = result.outcome, route = route)
        }
    }

    init { load() }

    fun load() = operate("storage_failed") { store.load(); updater.schedule(); WorkState() }

    fun refreshSubscriptionsOnOpen() {
        viewModelScope.launch(Dispatchers.IO) {
            try { updater.refreshDue() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Manual refresh can report the error. */ }
        }
    }

    fun preview(input: String, fromQr: Boolean = false) = operate("invalid_import") {
        val raw = input.trim()
        if (raw.startsWith("OT1:")) {
            activate(raw)
            return@operate WorkState(recognizedQr = fromQr)
        }
        val url = if (raw.startsWith("https:", ignoreCase = true)) {
            subscriptionUrl(raw) ?: throw TunnelIssue("invalid_url")
        } else {
            if (raw.startsWith("http:", ignoreCase = true)) throw TunnelIssue("invalid_url")
            null
        }
        val download = url?.let { client().download(it) }
        val data = if (download == null) raw else download.text ?: throw TunnelIssue("no_compatible")
        WorkState(preview = decodePreview(Androidbridge.inspect(data), url?.toString()).copy(download = download))
    }

    fun retrySetup() = operate("storage_failed") {
        val pending = store.load().pending ?: return@operate WorkState()
        activate(pending.code)
        WorkState()
    }

    private suspend fun activate(code: String) {
        val invite = inviteCode(code) ?: throw TunnelIssue("invalid_code")
        // Persist the request secret before exchange, so retries reuse the same receipt.
        val pending = store.update {
            if (it.pending?.code == code) it else it.copy(pending = PendingActivation(code, newSession()))
        }.pending ?: error("missing activation")
        val client = client()
        try {
            client.activate(invite, pending.session)
        } catch (e: TunnelIssue) {
            if (e.code == "code_unavailable") store.update { it.copy(pending = null) }
            throw e
        }
        val url = invite.deviceUrl(pending.session)
        val download = client.download(url)
        val text = download.text ?: throw TunnelIssue("no_compatible")
        val preview = decodePreview(Androidbridge.inspect(text), url.toString()).copy(download = download)
        store.update { it.import(preview).copy(pending = null) }
        updater.schedule()
    }

    fun save() {
        val preview = work.value.preview ?: return
        operate("storage_failed") {
            store.update { it.import(preview) }
            updater.schedule()
            WorkState()
        }
    }

    fun refresh(source: Subscription) = operate("storage_failed") {
        updater.refresh(source)
        WorkState(refreshed = true)
    }

    private suspend fun client(): SubscriptionClient = updater.client()

    fun select(id: String) = operate("storage_failed") {
        store.update { library ->
            if (library.profiles.none { it.id == id }) throw TunnelIssue("profile_changed")
            library.copy(selected = id)
        }
        WorkState()
    }

    fun removeProfile(id: String) = operate("storage_failed") {
        store.update { it.removeProfile(id) }
        WorkState()
    }

    fun removeSubscription(id: String) = operate("storage_failed") {
        store.update { it.removeSubscription(id) }
        updater.schedule()
        WorkState()
    }

    fun dismiss() {
        if (!work.value.working) mutable.value = WorkState()
    }

    fun consumeQrNotice() {
        if (work.value.recognizedQr) mutable.value = work.value.copy(recognizedQr = false)
    }

    fun showIssue(code: String) { mutable.value = WorkState(issue = code) }

    private fun operate(fallback: String, block: suspend () -> WorkState) {
        if (work.value.working) return
        mutable.value = WorkState(working = true)
        viewModelScope.launch {
            mutable.value = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TunnelIssue) {
                WorkState(issue = e.code)
            } catch (_: Exception) {
                WorkState(issue = fallback)
            }
        }
    }
}
