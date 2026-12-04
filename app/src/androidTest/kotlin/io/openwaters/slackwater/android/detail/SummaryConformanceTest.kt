package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.openwaters.slackwater.*
import io.openwaters.almanac.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.core.timeline.*
import io.openwaters.slackwater.android.data.ReadingPreferences
import java.time.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SummaryConformanceTest {
    @get:Rule val compose = createComposeRule()
    private val now = Instant.parse("2026-11-06T18:00:00Z")
    private val zone = ZoneId.of("America/Vancouver")
    private val date = now.atZone(zone).toLocalDate()
    private val window = TimelineWindow(now.minus(Duration.ofDays(2)), now.plus(Duration.ofDays(40)))
    private val prefs = ReadingPreferences()
    private lateinit var timeline: DetailTimeline

    private fun mount(series: PredictionSeries, kind: StationKind, mode: TimelineMode, provisional: Boolean = false,
                      stationId: StationId = StationId("fixture")) {
        val station = StationIdentity(stationId, "Fixture Pass", "", 49.1, -123.2, kind, timezone = zone.id)
        val repository = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) =
                PredictionResult.Ready(id, span, "fixture", StationCapabilities.HARMONIC_CURRENT, series)
        }
        timeline = DetailTimeline(TimelineController(now, zone, window, 40.0, mode, initialSelection = now,
            reduceMotion = true), null, repository, station, zone, series, listOf(TimelineDay(date,
            sunrise = now.minusSeconds(7200), sunset = now.plusSeconds(21600))))
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                DetailSummary(station, timeline, prefs, repository, rememberDetailMoon(timeline.state.selected), "Point Atkinson", provisional)
            }
        }
    }

    @Test fun derivedGateShowsItsReferencePortAndNoSpeedOrRangeSheet() {
        mount(PredictionSeries.Derived(emptyList()), StationKind.DerivedGate, TimelineMode.CONTINUOUS)
        compose.onNodeWithText("No speed").assertExists()
        compose.onNodeWithText("Point Atkinson tides").assertExists()
        compose.onNodeWithText("Shape only").assert(hasNoClickAction())
    }

    @Test fun anOnlineGateStaysInertAndASunEventJumpsToItsExactInstant() {
        val series = PredictionSeries.Current(emptyList(), listOf(CurrentEvent(now.plusSeconds(3600), 2.0, CurrentEventKind.MAX_FLOOD)), 90.0, 270.0)
        mount(series, StationKind.CanadianCurrent, TimelineMode.ONLINE)
        compose.onNodeWithText("Next max").assert(hasNoClickAction())
        compose.onNodeWithText("Sun").performScrollTo().performClick()
        val next = compose.onAllNodes(hasText("Sunset ·", substring = true) and hasClickAction()).onFirst()
        next.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(now.plusSeconds(21600), timeline.state.selected) }
    }

    @Test fun aMarkedProvisionalMaximumKeepsItsDirectionTimeAndApproximation() {
        val series = PredictionSeries.Current(emptyList(), listOf(
            CurrentEvent(now.minusSeconds(7200), 1.0, CurrentEventKind.MAX_FLOOD),
            CurrentEvent(now.minusSeconds(3600), -6.0, CurrentEventKind.MAX_EBB),
            CurrentEvent(now.plusSeconds(3600), 2.0, CurrentEventKind.MAX_FLOOD)), 90.0, 270.0)
        mount(series, StationKind.CanadianCurrent, TimelineMode.CONTINUOUS, true)
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Hardest", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("~2.0 kn").assertExists()
        compose.onNodeWithText("Next max").performClick()
        compose.onNodeWithText("Is this beyond normal?").assertExists()
    }
    @Test fun nextMaxOpensWhenALullWindowHoldsNoSlack() {
        // Four slacks and a 0.3 kn same-direction lull at hour 15: five measured comfort windows,
        // one of them holding no slack. Detail §6.5 gives slack no duration, so the sheet compares
        // no windows; a comparison that assumed every window holds a slack crashed here.
        val start = now.minus(Duration.ofHours(13))
        val turns = listOf(0 to 2.0, 3 to 0.0, 6 to -2.0, 9 to 0.0, 12 to 2.0, 15 to 0.3, 18 to 2.0,
            21 to 0.0, 24 to -2.0, 27 to 0.0, 30 to 2.0)
        val points = (0..180).map { step ->
            val hours = step / 6.0
            val (a, b) = turns.zipWithNext().first { (_, next) -> hours <= next.first }
            val fraction = (hours - a.first) / (b.first - a.first)
            CurrentPoint(start.plusSeconds(step * 600L), a.second + (b.second - a.second) * fraction)
        }
        val events = turns.drop(1).dropLast(1).map { (hour, speed) ->
            val kind = when {
                speed == 0.0 -> CurrentEventKind.SLACK
                hour == 15 -> CurrentEventKind.MIN_FLOOD
                speed > 0 -> CurrentEventKind.MAX_FLOOD
                else -> CurrentEventKind.MAX_EBB
            }
            CurrentEvent(start.plus(Duration.ofHours(hour.toLong())), speed, kind)
        }
        val series = PredictionSeries.Current(points, events, 90.0, 270.0)
        assertTrue(series.windows(prefs.effectiveThresholdKn(StationId("fixture")), Duration.ofMinutes(10))
            .any { it.duration != null && it.slacks.isEmpty() })
        mount(series, StationKind.CanadianCurrent, TimelineMode.CONTINUOUS)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Next max") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Next max").performClick()
        compose.onNodeWithText("Is this beyond normal?").assertExists()
        compose.onNodeWithText("Slack lasts", substring = true).assertDoesNotExist()
    }

    @Test fun ordinaryRangeOpensAndNextBiggerSwingMovesTheSelectionExactly() {
        val times = List(15) { now.plusSeconds((it - 7L) * 21600 - 60) }
        val events = times.mapIndexed { index, time ->
            val height = if (index % 2 == 0) 0.0 else if (index > 8) 4.0 else 1.0
            TideExtreme(time, height, if (index % 2 == 0) ExtremeKind.LOW else ExtremeKind.HIGH)
        }
        mount(PredictionSeries.Tide(emptyList(), emptyList(), events), StationKind.CanadianTide, TimelineMode.CONTINUOUS)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Range") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Range").performClick()
        compose.onNodeWithText("Is this beyond normal?").assertExists()
        compose.onNodeWithText("Against this station’s own ends").assertDoesNotExist()
        compose.onNodeWithText("Bigger than all but", substring = true).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(times[9], timeline.state.selected) }
    }

    private fun rankedSwings(): PredictionSeries.Tide {
        val heights = (1..20).runningFold(0.0) { previous, end ->
            val swing = when (end) {
                2 -> -5.0
                6 -> -6.0
                8 -> -3.0
                12 -> -4.0
                else -> if (end % 2 == 0) -1.0 else 2.0
            }
            previous + swing
        }
        val events = heights.mapIndexed { index, height ->
            val time = now.plusSeconds((index - 11L) * 21_600 - 60)
            TideExtreme(time, height, if (index % 2 == 0) ExtremeKind.LOW else ExtremeKind.HIGH)
        }
        return PredictionSeries.Tide(emptyList(), emptyList(), events)
    }

    @Test fun mostlySeasonalCaptionAndCalendarTakePrecedenceOverAMarkedSwing() {
        mountSeasonal("ticon/mackinaw_city_mi-9075080-usa-noaa", "Mostly seasonal")
    }

    @Test fun partlySeasonalCaptionAndCalendarTakePrecedenceOverAMarkedSwing() {
        mountSeasonal("kartverket/SIE", "Partly seasonal")
    }

    private fun mountSeasonal(station: String, caption: String) {
        mount(rankedSwings(), StationKind.Tide, TimelineMode.CONTINUOUS, stationId = StationId(station))
        waitForRange(caption)
        compose.onNode(hasText("Range") and hasText(caption)).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Bigger than all but 2 of this fortnight’s 20 swings.").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("OK").performClick()
        waitForRange(caption)
        compose.onNodeWithTag("summary-glyph-▦", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("summary-glyph-↕", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun rangeMarksTheTopTenthAndTheBiggestButLeavesAnOrdinarySwingPlain() {
        val series = rankedSwings()
        mount(series, StationKind.CanadianTide, TimelineMode.CONTINUOUS)
        waitForRange("Beyond normal here")
        compose.onNodeWithTag("summary-glyph-↕", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { timeline.direct(series.events[5].time) }
        waitForRange("The fortnight’s biggest")
        compose.onNodeWithTag("summary-glyph-↕", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { timeline.direct(series.events[7].time) }
        waitForRange("high to low")
        compose.onNodeWithTag("summary-glyph-↕", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("summary-glyph-▦", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun waitForRange(caption: String) {
        val range = hasText("Range") and hasText(caption) and hasClickAction()
        compose.waitUntil(10_000) { compose.onAllNodes(range).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(range).assertIsDisplayed()
    }

    @Test fun moonJumpClosesTheSheetAndGoesToTheNightOfTheNextFullMoon() {
        mount(PredictionSeries.Derived(emptyList()), StationKind.DerivedGate, TimelineMode.CONTINUOUS)
        compose.onNodeWithText("Moon").performClick()
        val matcher = hasText("Next full Moon", substring = true) and hasClickAction()
        compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        val target = compose.onNode(matcher)
        target.performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isEmpty() }
        val full = searchMoonPhases(now, now.plus(Duration.ofDays(32))).first { it.phase == MoonPhaseName.FULL }
        compose.runOnIdle {
            val requested = timeline.state.move?.to ?: timeline.state.selected
            assertTrue(Duration.between(full.time, requested).abs() <= Duration.ofDays(1))
        }
    }

}
