package io.openwaters.slackwater.android.detail

import android.content.res.Configuration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.core.timeline.*
import io.openwaters.slackwater.android.data.ReadingPreferences
import java.time.*
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ScheduleConformanceTest {
    @get:Rule val compose = createComposeRule()
    private val zone = ZoneId.of("America/Vancouver")
    private val day = LocalDate.of(2026, 11, 1)
    private val first = Instant.parse("2026-11-01T08:30:00Z")
    private val repeat = first.plusSeconds(3600)
    private val tomorrow = day.plusDays(1).atTime(8, 0).atZone(zone).toInstant()
    private val station = StationIdentity(StationId("fixture"), "Fixture", "", 49.0, -123.0, StationKind.CanadianCurrent, timezone = zone.id)
    private val events = listOf(CurrentEvent(first, 0.0, CurrentEventKind.SLACK), CurrentEvent(repeat, 2.0, CurrentEventKind.MAX_FLOOD),
        CurrentEvent(tomorrow, 0.0, CurrentEventKind.SLACK))
    private val series = PredictionSeries.Current(emptyList(), events, 60.0, 240.0)
    private val repository = object : PredictionRepository {
        override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) =
            PredictionResult.Ready(id, span, "CHS", StationCapabilities.ONLINE_CURRENT, series)
    }

    @Test fun theScheduleEndsWithPrintTableAndAddToCalendarOnOneLine() {
        val controller = TimelineController(first, zone, TimelineWindow.fixed(day, zone), 40.0, TimelineMode.ONLINE,
            initialSelection = first, reduceMotion = true)
        val timeline = DetailTimeline(controller, null, repository, station, zone, series, emptyList())
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply { setLocale(Locale.US) }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides base.createConfigurationContext(config), LocalConfiguration provides config) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DetailSchedule(station, timeline, ReadingPreferences(), repository, 0) { }
                }
            }
        }
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("schedule-actions").fetchSemanticsNodes().isNotEmpty() }
        val row = compose.onNodeWithTag("schedule-actions").getUnclippedBoundsInRoot()
        val print = compose.onNodeWithTag("printable-tables-row")
        // The sparkle is silent; the action says it is a Premium feature.
        print.assertContentDescriptionEquals("Print Table, Premium")
        val printBounds = print.getUnclippedBoundsInRoot()
        val calendar = compose.onNodeWithTag("add-to-calendar").assertTextEquals("Add to Calendar").getUnclippedBoundsInRoot()
        assertEquals(row.left.value, printBounds.left.value, 0.5f)
        assertEquals(row.right.value, calendar.right.value, 0.5f)
        assertTrue("Expected both actions on one line", printBounds.top < calendar.bottom && calendar.top < printBounds.bottom)
    }

    @Test fun pillsWrapTheirLabelsAndShareTheRowsEnd() {
        val controller = TimelineController(first, zone, TimelineWindow.fixed(day, zone), 40.0, TimelineMode.ONLINE,
            initialSelection = first, reduceMotion = true)
        val timeline = DetailTimeline(controller, null, repository, station, zone, series, emptyList())
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        // English, left to right, so the labels and the end edge are known.
        val config = Configuration(base.resources.configuration).apply { setLocale(Locale.US) }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides base.createConfigurationContext(config), LocalConfiguration provides config) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DetailSchedule(station, timeline, ReadingPreferences(), repository, 0) { }
                }
            }
        }
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("schedule-event-$first").fetchSemanticsNodes().isNotEmpty() }
        for (t in listOf(first, repeat)) {
            val row = compose.onNodeWithTag("schedule-event-$t").getUnclippedBoundsInRoot()
            val pill = compose.onNode(hasTestTag("schedule-pill") and hasAnyAncestor(hasTestTag("schedule-event-$t")),
                useUnmergedTree = true).getUnclippedBoundsInRoot()
            // Each pill wraps its short English label, well inside the 120 dp it used to be at least, and ends at its
            // row's end.
            assertTrue("Expected the pill at $t to wrap its label, was ${pill.width}", pill.width < 110.dp)
            assertEquals(row.right.value, pill.right.value, 0.5f)
        }
    }

    @Test fun rowTapParksOnTheExactInstantAndOnlyOneDayOpensAcrossTheFallClockChange() {
        val controller = TimelineController(first, zone, TimelineWindow.fixed(day, zone), 40.0, TimelineMode.ONLINE,
            initialSelection = first, reduceMotion = true)
        val timeline = DetailTimeline(controller, null, repository, station, zone, series, emptyList())
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                DetailSchedule(station, timeline, ReadingPreferences(), repository, 0) { }
            }
        }
        fun row(t: Instant) = compose.onNodeWithTag("schedule-event-$t")
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("schedule-event-$first").fetchSemanticsNodes().isNotEmpty() }
        // The week controls share one row: previous week, the range, next week, in that order.
        val (back, week, next) = listOf(compose.onNodeWithContentDescription("Previous week"),
            compose.onNodeWithTag("schedule-week"), compose.onNodeWithContentDescription("Next week"))
            .map { it.getUnclippedBoundsInRoot() }
        assertTrue("Expected previous, range, next from left to right", back.right <= week.left && week.right <= next.left)
        for (bounds in listOf(back, next)) assertTrue("Expected the arrows level with the range",
            bounds.top < week.bottom && week.top < bounds.bottom)
        row(first).assertIsSelected()
        row(repeat).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(repeat, timeline.state.selected) }
        row(repeat).assertIsSelected()
        val nextDay = compose.onNodeWithTag("schedule-day-${day.plusDays(1)}").performScrollTo()
        row(tomorrow).assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        try {
            nextDay.performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeByFrame()
            row(first).assertDoesNotExist()
            val footer = compose.onNodeWithTag("printable-tables-row")
            val firstBounds = row(tomorrow).getUnclippedBoundsInRoot()
            val firstFooter = footer.getUnclippedBoundsInRoot().top
            compose.mainClock.advanceTimeBy(400)
            assertEquals(firstBounds, row(tomorrow).getUnclippedBoundsInRoot())
            assertEquals(firstFooter, footer.getUnclippedBoundsInRoot().top)
        } finally { compose.mainClock.autoAdvance = true }
        compose.onNodeWithTag("schedule-day-${day.plusDays(1)}").performClick()
        row(tomorrow).assertDoesNotExist()
    }

    @Test fun previewScheduleStartsOnSessionTodayAndShowsOnlyDownloadedTurnsWithoutDateNavigation() {
        val tide = station.copy(kind = StationKind.CanadianTide)
        val start = day.atStartOfDay(zone).toInstant().minusSeconds(1800)
        val samples = (0..12).map { index -> TidePoint(start.plusSeconds(index * 900L), if (index % 2 == 0) 1.0 else 2.0) }
        val saved = TimeSpan(samples.first().time, samples.last().time)
        val preview = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) = BoundedPredictions.tide(id, span, samples)
        }
        val data = BoundedPredictions.tide(tide.id, saved, samples) as PredictionResult.Ready
        val controller = TimelineController(first, zone, TimelineWindow(saved.start, saved.end), 0.0, TimelineMode.PREVIEW,
            initialSelection = first, reduceMotion = true, anchor = day.minusDays(1))
        val timeline = DetailTimeline(controller, null, preview, tide, zone, data.series, emptyList())
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                DetailSchedule(tide, timeline, ReadingPreferences(), preview, 0) { error("Preview offered a date picker") }
            }
        }
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("printable-tables-row").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Today").assertExists()
        compose.onNodeWithTag("schedule-event-${start.plusSeconds(2700)}").assertExists()
        compose.onNodeWithTag("schedule-event-${start.plusSeconds(900)}").assertDoesNotExist()
        compose.onNodeWithTag("schedule-day-${day.plusDays(1)}").assertDoesNotExist()
        compose.onNodeWithTag("schedule-week").assertDoesNotExist()
        compose.onNodeWithContentDescription("Previous week").assertDoesNotExist()
        compose.onNodeWithContentDescription("Next week").assertDoesNotExist()
    }

    @Test fun dayRowsWriteTheLocalesMonthAndDay() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        var locale by mutableStateOf(Locale.US)
        val controller = TimelineController(first, zone, TimelineWindow.fixed(day, zone), 40.0, TimelineMode.ONLINE,
            initialSelection = first, reduceMotion = true)
        val timeline = DetailTimeline(controller, null, repository, station, zone, series, emptyList())
        compose.setContent {
            val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
            CompositionLocalProvider(LocalContext provides base.createConfigurationContext(config), LocalConfiguration provides config) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DetailSchedule(station, timeline, ReadingPreferences(), repository, 0) { }
                }
            }
        }
        // November 1 in the session's own year: each locale's abbreviated month and day, in its own order, with no
        // year and never the ISO 2026-11-01. Whether English (Canada) adds a period after "Nov" depends on the
        // device's CLDR data.
        for ((next, pattern) in listOf(Locale.US to "^Nov 1$", Locale.CANADA to "^Nov\\.? 1$",
            Locale.CANADA_FRENCH to "^1 nov\\.?$")) {
            compose.runOnIdle { locale = next }
            val monthDay = SemanticsMatcher("$next writes $pattern") { node ->
                node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { Regex(pattern).matches(it.text) }
            }
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasTestTag("schedule-day-$day") and monthDay).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test fun visibleEclipsesUseTheScheduleLabels() {
        val lunar = station.copy(kind = StationKind.Tide, latitude = 39.74, longitude = -104.99,
            timezone = "America/Denver")
        val solar = station.copy(kind = StationKind.Tide, latitude = 32.78, longitude = -96.8,
            timezone = "America/Chicago")
        val emptyTides = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) =
                PredictionResult.Ready(id, span, "NOAA", StationCapabilities.HARMONIC_TIDE,
                    PredictionSeries.Tide(emptyList(), emptyList(), emptyList()))
        }
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply { setLocale(Locale.US) }
        val english = base.createConfigurationContext(config)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides english, LocalConfiguration provides config) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SchedulePanel(lunar, Instant.parse("2025-03-13T19:00:00Z"), emptyTides, ReadingPreferences(), 0)
                    SchedulePanel(solar, Instant.parse("2024-04-08T13:00:00Z"), emptyTides, ReadingPreferences(), 0)
                }
            }
        }
        compose.waitUntil(30_000) {
            listOf("ECLIPSE", "SOLAR ECLIPSE").all {
                compose.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.onNodeWithText("LUNAR ECLIPSE").assertDoesNotExist()
    }
}
