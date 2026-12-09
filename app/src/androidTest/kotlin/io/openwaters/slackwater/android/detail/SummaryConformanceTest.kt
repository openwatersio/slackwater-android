package io.openwaters.slackwater.android.detail

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.openwaters.slackwater.*
import io.openwaters.almanac.*
import io.openwaters.slackwater.android.R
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
                      stationId: StationId = StationId("fixture"), sunsetAfter: Long = 21600) {
        val station = StationIdentity(stationId, "Fixture Pass", "", 49.1, -123.2, kind, timezone = zone.id)
        val repository = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose) =
                PredictionResult.Ready(id, span, "fixture", StationCapabilities.HARMONIC_CURRENT, series)
        }
        timeline = DetailTimeline(TimelineController(now, zone, window, 40.0, mode, initialSelection = now,
            reduceMotion = true), null, repository, station, zone, series, listOf(TimelineDay(date,
            sunrise = now.minusSeconds(7200), sunset = now.plusSeconds(sunsetAfter))))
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
        val next = hasTestTag("sun-next-event") and hasClickAction()
        compose.waitUntil(30_000) { compose.onAllNodes(next).fetchSemanticsNodes().isNotEmpty() }
        // The card is one button that reads where it goes: its direction, the event, the session's day and the time.
        compose.onNode(next and hasText("Next event", substring = true) and hasText("Sunset", substring = true) and hasText("Today", substring = true))
            .assertExists()
        compose.onNode(next).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(now.plusSeconds(21600), timeline.state.selected) }
    }

    @Test fun theSunTileRoundsDaylightToTheNearestMinute() {
        // Sunrise two hours before now, sunset 6 h 0 min 45 s after: 8 h 0 min 45 s reads as 8 h 1 min, as the sheet rounds.
        mount(PredictionSeries.Derived(emptyList()), StationKind.DerivedGate, TimelineMode.CONTINUOUS, sunsetAfter = 21645)
        compose.onNodeWithText("8 h 1 min daylight").assertExists()
    }

    @Test fun sunSheetListsTheDaysMomentsAsButtonsAndEndsWithDaylight() {
        mount(PredictionSeries.Derived(emptyList()), StationKind.DerivedGate, TimelineMode.CONTINUOUS)
        val strings = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(strings.getString(R.string.panel_sun)).performScrollTo().performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("sun-daylight").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(strings.getString(R.string.sun_activity)).assertExists()
        // Every moment Almanac finds here today is a button that says what it does, and the previous sunset and the
        // next one, from the timeline, are too.
        val observer = Observer(49.1, -123.2)
        val start = date.atStartOfDay(zone).toInstant()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant()
        val found = sunEvents(start, end, observer).map { it.kind }
        assertEquals(9, found.size)
        // At 49°N in November the day reaches every edge, so all fifteen moments have a row, in the order of the day.
        val moments = listOf("astroDawn", "nauticalDawn", "morningBlueStart", "civilDawn", "morningBlueEnd", "rise", "morningGoldenEnd",
            "transit", "eveningGoldenStart", "set", "eveningBlueStart", "civilDusk", "eveningBlueEnd", "nauticalDusk", "astroDusk")
            .map { "sun-event-$it" }
        val tags = moments + listOf("sun-previous-event", "sun-next-event", "sun-aphelion", "sun-perihelion")
        for (tag in tags) {
            val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
            val click = node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsActions.OnClick) { null }
            assertEquals("$tag action", strings.getString(R.string.panel_show_time), click?.label)
        }
        // The rows run in the order of the day, Daylight last, its sunrise-to-sunset span in hours and minutes.
        fun top(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
        val order = moments + "sun-daylight"
        assertEquals(order, order.sortedBy(::top))
        val daylight = Duration.between(sunEvents(start, end, observer).first { it.kind == SunEventKind.RISE }.time,
            sunEvents(start, end, observer).first { it.kind == SunEventKind.SET }.time)
        val minutes = (daylight.seconds + 30) / 60
        val locale = strings.resources.configuration.locales[0]
        val expectedDaylight = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).formatMeasures(
            Measure(minutes / 60, MeasureUnit.HOUR),
            Measure(minutes % 60, MeasureUnit.MINUTE),
        )
        compose.onNodeWithTag("sun-daylight").assert(hasText(expectedDaylight))
        // The orbit's ends read their names, dates and distances.
        compose.onNode(hasTestTag("sun-perihelion") and hasContentDescription(strings.getString(R.string.panel_perihelion), substring = true)
            and hasContentDescription("km", substring = true)).assertExists()
    }

    @Test fun aSunMomentsExplanationOpensWithoutMovingTheTimeline() {
        mount(PredictionSeries.Derived(emptyList()), StationKind.DerivedGate, TimelineMode.CONTINUOUS)
        compose.onNodeWithText("Sun").performScrollTo().performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("sun-info-nauticalDawn").fetchSemanticsNodes().isNotEmpty() }
        val strings = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNode(hasTestTag("sun-info-nauticalDawn") and hasContentDescription(
            strings.getString(R.string.panel_explain, strings.getString(R.string.panel_naut_dawn)))).performScrollTo().performClick()
        compose.onNodeWithText(strings.getString(R.string.sun_def_naut_dawn)).assertExists()
        compose.runOnIdle { assertEquals(now, timeline.state.move?.to ?: timeline.state.selected) }
        compose.onNode(hasText(strings.getString(android.R.string.ok)) and hasAnyAncestor(hasTestTag("sun-explanation"))).performClick()
        // The row itself jumps to its moment.
        val dawn = sunEvents(date.atStartOfDay(zone).toInstant(), date.plusDays(1).atStartOfDay(zone).toInstant(), Observer(49.1, -123.2))
            .first { it.kind == SunEventKind.NAUTICAL_DAWN }.time
        compose.onNodeWithTag("sun-event-nauticalDawn").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(dawn, timeline.state.move?.to ?: timeline.state.selected) }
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
        val matcher = hasTestTag("moon-next-full") and hasClickAction()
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

    @Test fun moonSheetRowsAreGroupedAndSayWhatTheyOpen() {
        mount(PredictionSeries.Derived(emptyList()), StationKind.DerivedGate, TimelineMode.CONTINUOUS)
        compose.onNodeWithText("Moon").performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("moon-next-solar").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("moon-tide-label").assertExists()
        val strings = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        // Each row with a time is one button whose action names what it does. Rise and set are rows with a time only
        // on a day the Moon does rise or set here.
        val events = moonEvents(date.atStartOfDay(zone).toInstant(), date.plusDays(1).atStartOfDay(zone).toInstant(), Observer(49.1, -123.2))
        val horizon = listOfNotNull("moon-rise".takeIf { events.any { it.kind == MoonEventKind.RISE } },
            "moon-set".takeIf { events.any { it.kind == MoonEventKind.SET } })
        for (tag in horizon + listOf("moon-next-full", "moon-next-new", "moon-next-solar", "moon-perigee", "moon-apogee")) {
            val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
            val click = node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsActions.OnClick) { null }
            assertEquals("$tag action", strings.getString(R.string.panel_show_time), click?.label)
        }
        // The next full moon falls in the selected year, so its date leaves the year out; the next solar eclipse
        // seen from here does not.
        val year = date.year.toString()
        fun spoken(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config
            .getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.joinToString(" ")
        val full = searchMoonPhases(now, now.plus(Duration.ofDays(32))).first { it.phase == MoonPhaseName.FULL }
        assertEquals(date.year, full.time.atZone(zone).year)
        assertFalse(spoken("moon-next-full"), spoken("moon-next-full").contains(year))
        val solar = nextSolarEclipse(now, Observer(49.1, -123.2))
        assertTrue(solar.peak.atZone(zone).year != date.year)
        assertTrue(spoken("moon-next-solar"), spoken("moon-next-solar").contains(solar.peak.atZone(zone).year.toString()))
        // The orbit's ends are labelled and read as "closest" and "farthest" with their dates.
        compose.onNode(hasTestTag("moon-perigee") and hasContentDescription(strings.getString(R.string.moon_closest_on, "").trim(), substring = true)).assertExists()
        compose.onNode(hasTestTag("moon-apogee") and hasContentDescription(strings.getString(R.string.moon_farthest_on, "").trim(), substring = true)).assertExists()
    }

    @Test fun theOrbitsFarthestLabelGoesToApogee() {
        mount(PredictionSeries.Derived(emptyList()), StationKind.DerivedGate, TimelineMode.CONTINUOUS)
        compose.onNodeWithText("Moon").performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("moon-apogee").fetchSemanticsNodes().isNotEmpty() }
        // The apogee nearest the selected instant falls inside this timeline's window; the perigee falls before it.
        val apogee = moonApsides(now.minus(Duration.ofDays(31)), now.plus(Duration.ofDays(31)))
            .filter { it.kind == MoonApsisKind.APOGEE }.minBy { Duration.between(it.time, now).abs() }
        assertTrue(apogee.time > window.start)
        compose.onNodeWithTag("moon-apogee").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("moon-apogee").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle {
            val requested = timeline.state.move?.to ?: timeline.state.selected
            assertTrue("apogee ${apogee.time}, requested $requested", Duration.between(apogee.time, requested).abs() <= Duration.ofMinutes(1))
        }
    }
}
