package io.openwaters.slackwater.android.detail

import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.timeline.TimelineWindow
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class GateDetailStateTest {
    @Test fun validityEndsAtLastFullyCoveredLocalAnchorAcrossClockChange() {
        val zone = ZoneId.of("America/Vancouver")
        val day = LocalDate.of(2026, 10, 29)
        val window = TimelineWindow.fixed(day, zone)
        val last = day.plusWeeks(1)
        val end = TimelineWindow.fixed(last, zone).end
        assertEquals(last, coveredThrough(listOf(TimeSpan(window.start, end)), window, zone))
        assertEquals(last.minusDays(1), coveredThrough(listOf(TimeSpan(window.start, end.minusSeconds(1))), window, zone))
        val split = listOf(TimeSpan(window.start, window.start.plusSeconds(900)), TimeSpan(window.start.plusSeconds(1800), end))
        assertNull(coveredThrough(split, window, zone))
    }

    // A block that stops at the gate's known end serves through the end's own day, not "Expired".
    @Test fun aKnownEndServesThroughItsOwnDay() {
        val zone = ZoneId.of("America/Vancouver")
        val today = LocalDate.of(2026, 11, 6)
        val window = TimelineWindow.fixed(today, zone)
        val end = today.plusDays(2).atTime(13, 0).atZone(zone).toInstant()
        val saved = listOf(TimeSpan(window.start, end))
        assertEquals(today.plusDays(2), savedThrough(saved, today, zone, end))
        assertTrue(savedThrough(saved, today, zone)!! < today)
    }

    // The store revision can arrive before the download service clears the old end.
    @Test fun aBlockGrownPastTheKnownEndStillServesThroughIt() {
        val zone = ZoneId.of("America/Vancouver")
        val today = LocalDate.of(2026, 11, 6)
        val window = TimelineWindow.fixed(today, zone)
        val end = today.plusDays(2).atTime(13, 0).atZone(zone).toInstant()
        val saved = listOf(TimeSpan(window.start, end.plusSeconds(86400)))
        assertEquals(today.plusDays(2), savedThrough(saved, today, zone, end))
    }

    // An end past today's strip still says how far the pages run: each one up to the end opens, cut at it.
    @Test fun aKnownEndPastTodaysStripServesThroughItsOwnDay() {
        val zone = ZoneId.of("America/Vancouver")
        val today = LocalDate.of(2026, 11, 6)
        val window = TimelineWindow.fixed(today, zone)
        val end = today.plusDays(15).atTime(13, 0).atZone(zone).toInstant()
        assertEquals(today.plusDays(15), savedThrough(listOf(TimeSpan(window.start, end)), today, zone, end))
    }

    // An end at a local midnight has nothing of that day, so the day before is the last one served.
    @Test fun anEndAtMidnightServesThroughTheDayBefore() {
        val zone = ZoneId.of("America/Vancouver")
        val today = LocalDate.of(2026, 11, 6)
        val window = TimelineWindow.fixed(today, zone)
        val end = today.plusDays(3).atStartOfDay(zone).toInstant()
        assertEquals(today.plusDays(2), savedThrough(listOf(TimeSpan(window.start, end)), today, zone, end))
    }

    @Test fun linkedValidityUsesTheDisplayedDayWithoutExpiringTodaysSavedWeek() {
        val zone = ZoneId.of("America/Vancouver")
        val today = LocalDate.of(2026, 11, 6)
        val fixed = TimelineWindow.fixed(today, zone)
        val future = fixed.start.plusSeconds(6 * 86400)
        val linked = TimeSpan(fixed.start.plusSeconds(3 * 86400), future)
        assertEquals(today.plusDays(3), displayedThrough(listOf(linked), today, zone, null, future, future.minusSeconds(3 * 86400)))
        val history = TimeSpan(fixed.start.minusSeconds(10 * 86400), fixed.start.minusSeconds(86400))
        val saved = listOf(history, TimeSpan(fixed.start, fixed.end))
        assertEquals(today, displayedThrough(saved, today, zone, null, history.end, fixed.start.plusSeconds(2 * 86400)))
    }

    @Test fun missingDayStillReportsTodaysUsablePartialRun() {
        val zone = ZoneId.of("America/Vancouver")
        val today = LocalDate.of(2026, 11, 6)
        val now = today.atTime(12, 0).atZone(zone).toInstant()
        val start = TimelineWindow.fixed(today, zone).start
        val end = now.plusSeconds(86400)
        assertEquals(today.plusDays(1), displayedThrough(listOf(TimeSpan(start, end)), today, zone, null, null, now))
        val midnight = today.atStartOfDay(zone).toInstant()
        assertEquals(today.minusDays(1), savedThrough(listOf(TimeSpan(start, midnight)), today, zone, midnight))
    }
}
