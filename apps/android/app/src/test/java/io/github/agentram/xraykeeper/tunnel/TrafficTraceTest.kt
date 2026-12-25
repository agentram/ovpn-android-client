package io.github.agentram.xraykeeper.tunnel

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class TrafficTraceTest {
    @Test fun manualTimerReplacementAndCancellationEachFinishOnce() = runBlocking {
        val route = DiagnosticRoute("fixture", 1, 1, ReportIp.IPv4)
        val routes = MutableStateFlow<DiagnosticRoute?>(route)
        val stop = MutableStateFlow(false)
        var finished = 0
        val results = mutableListOf<TrafficTraceEnd>()
        val finish = { finished++; "safe counters" }
        val completed: (TrafficTraceEnd, String) -> Unit = { end, summary ->
            assertEquals("safe counters", summary)
            results.add(end)
        }
        collectTrafficTrace(routes, route, stop, finish, completed, durationMs = 5)
        val manual = launch { collectTrafficTrace(routes, route, stop, finish, completed) }
        yield()
        stop.value = true
        manual.join()
        stop.value = false
        val changed = launch { collectTrafficTrace(routes, route, stop, finish, completed) }
        yield()
        routes.value = DiagnosticRoute("fixture", 1, 2, ReportIp.IPv4)
        changed.join()
        routes.value = route
        val interrupted = launch { collectTrafficTrace(routes, route, stop, finish, completed) }
        yield()
        interrupted.cancelAndJoin()
        assertEquals(4, finished)
        assertEquals(listOf(TrafficTraceEnd.Timer, TrafficTraceEnd.Manual, TrafficTraceEnd.RouteChanged, TrafficTraceEnd.Interrupted), results)
    }

    @Test fun previewSummarizesTraceAndFlagsOmittedDetails() {
        val summary = """{"observedPackets":973,"observedIPv4Packets":900,"observedIPv6Packets":73,
            "truncated":true,"closuresWithoutObservedDownData":[{}],"carrierErrors":[{},{}]}"""
        val recording = TrafficTraceReport(Instant.EPOCH, 17, TrafficTraceEnd.Timer, summary, durationMs = 600000)
        val report = connectionReport("0.1.0", "26.7.28", 37, emptyList(), trafficTrace = recording)
        assertTrue(report.contains("Manual TUN recording: 1970-01-01T00:00:00Z · engine run 17 · Timer"))
        assertTrue(report.contains("Observed packets: 973"))
        assertTrue(report.contains("IPv4: 900 · IPv6: 73"))
        assertTrue(report.contains("Early closures: 1 · Carrier errors: 2"))
        assertTrue(report.contains("Some details were omitted"))
        assertTrue(report.contains("TLS, HTTP and QUIC were not measured"))
        assertTrue(report.toByteArray(Charsets.UTF_8).size <= REPORT_MAX_BYTES)
    }
}
