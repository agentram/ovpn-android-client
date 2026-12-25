package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

internal enum class TrafficTraceState { Idle, Recording, Ready, Unavailable }
internal enum class TrafficTraceEnd { Manual, Timer, RouteChanged, Interrupted }

internal const val TRAFFIC_TRACE_TIMEOUT_MS = 10 * 60_000L

internal data class TrafficTraceReport(
    val startedAt: Instant,
    val engineRun: Int,
    val end: TrafficTraceEnd,
    val summary: String,
    val attempt: Int? = null,
    val durationMs: Long? = null,
    val network: ConnectionNetwork? = null,
    val endpointFamily: ReportIp? = null,
)

internal suspend fun collectTrafficTrace(
    routes: StateFlow<DiagnosticRoute?>,
    route: DiagnosticRoute,
    stopRequested: StateFlow<Boolean>,
    finish: () -> String,
    completed: (TrafficTraceEnd, String) -> Unit,
    durationMs: Long = TRAFFIC_TRACE_TIMEOUT_MS,
) {
    var end = TrafficTraceEnd.Interrupted
    try {
        end = withTimeoutOrNull(durationMs) {
            routes.combine(stopRequested) { current, stop ->
                when {
                    current !== route -> TrafficTraceEnd.RouteChanged
                    stop -> TrafficTraceEnd.Manual
                    else -> null
                }
            }.first { it != null }
        } ?: TrafficTraceEnd.Timer
    } finally {
        completed(end, finish())
    }
}
