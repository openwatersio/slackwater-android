package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class ConfirmedEventsTest {
    private val start = Instant.parse("2026-07-15T12:00:00Z")
    private fun t(minutes: Long) = start.plusSeconds(minutes * 60)

    @Test fun aPeakNeedsALaterSlowerSampleAndALullALaterFasterOne() {
        val speeds = listOf(1.0, 2.0, 3.0, 2.0, 0.7, 1.5, 2.8, 3.0, 3.0)
        val points = speeds.mapIndexed { i, v -> CurrentPoint(t(i * 10L), v) }
        val series = PredictionSeries.Current(points, listOf(
            CurrentEvent(t(20), 3.0, CurrentEventKind.MAX_FLOOD),
            CurrentEvent(t(40), 0.7, CurrentEventKind.MIN_FLOOD),
            // The series ends on a plateau still rising: no later sample shows the turn.
            CurrentEvent(t(70), 3.0, CurrentEventKind.MAX_FLOOD)), 90.0, 270.0)
        assertEquals(listOf(t(20), t(40)), series.confirmedEvents().map { it.time })
    }

    @Test fun aSlackIsKeptOnlyWhereTheWaterIsSlack() {
        // A one-axis reversal reads as slack at its zero.
        val reversal = PredictionSeries.Current(listOf(CurrentPoint(t(0), 1.0), CurrentPoint(t(10), 0.0), CurrentPoint(t(20), -1.0)),
            listOf(CurrentEvent(t(10), 0.0, CurrentEventKind.SLACK)), 90.0, 270.0)
        assertEquals(1, reversal.confirmedEvents().size)
        // A major-axis crossing with 0.4 kn across it is moving water.
        val rotary = PredictionSeries.Current(listOf(CurrentPoint(t(0), 1.0, 1.1, 80.0), CurrentPoint(t(10), 0.0, 0.4, 170.0),
            CurrentPoint(t(20), -1.0, 1.1, 260.0)), listOf(CurrentEvent(t(10), 0.0, CurrentEventKind.SLACK)), 90.0, 270.0)
        assertEquals(0, rotary.confirmedEvents().size)
    }
}
