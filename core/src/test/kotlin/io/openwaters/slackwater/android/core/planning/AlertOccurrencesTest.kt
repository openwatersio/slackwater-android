package io.openwaters.slackwater.android.core.planning

import io.openwaters.slackwater.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.StationId
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.*

class AlertOccurrencesTest {
    private val id = StationId("noaa:fixture")
    private val zone = ZoneId.of("America/Vancouver")
    private fun t(minutes: Long) = Instant.EPOCH.plusSeconds(minutes * 60)
    private val hour = TimeSpan(t(0), t(60))
    private var requested: TimeSpan? = null

    private fun resolve(
        trigger: AlertTrigger, series: PredictionSeries, span: TimeSpan = hour,
        threshold: Double = 0.5, once: Instant? = null, lead: Long = 0, sun: SunWindow? = null,
        capability: StationCapabilities = StationCapabilities.HARMONIC_CURRENT,
    ): List<AlertOccurrence> {
        val repository = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose): PredictionResult {
                assertEquals(PredictionPurpose.ALERT, purpose)
                requested = span
                return PredictionResult.Ready(id, span, "fixture", capability, series)
            }
        }
        val rule = AlertRule(stationId = id, trigger = trigger, once = once, leadSeconds = lead, sun = sun)
        // This fixture repository returns synchronously.
        val block = suspend { OccurrenceResolver.resolve(rule, repository, span, zone, 49.0, -123.0, threshold) }
        var answer: Result<List<AlertOccurrence>>? = null
        block.startCoroutine(object : Continuation<List<AlertOccurrence>> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<List<AlertOccurrence>>) { answer = result }
        })
        return requireNotNull(answer).getOrThrow()
    }

    private fun <T> run(block: suspend () -> T): T {
        var answer: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) { answer = result }
        })
        return requireNotNull(answer).getOrThrow()
    }

    private fun repository(series: PredictionSeries?) = object : PredictionRepository {
        override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose): PredictionResult =
            series?.let { PredictionResult.Ready(id, span, "fixture", StationCapabilities.HARMONIC_CURRENT, it) }
                ?: PredictionResult.Unavailable(PredictionResult.Reason.MISSING_DOWNLOAD)
    }

    private fun resolution(rule: AlertRule, series: PredictionSeries?, span: TimeSpan, threshold: Double = 0.5, now: Instant = span.start) =
        run { OccurrenceResolver.resolveRule(rule, repository(series), span, zone, 49.0, -123.0, threshold, now) }

    /** A ten-minute curve of [speed] by minute, with true slacks at [slackMinutes]. */
    private fun curve(minutes: LongProgression, slackMinutes: List<Long>, speed: (Long) -> Double) = PredictionSeries.Current(
        minutes.map { CurrentPoint(t(it), speed(it)) }, slackMinutes.map { CurrentEvent(t(it), 0.0, CurrentEventKind.SLACK) }, null, null,
    )

    /** Windows around slacks at minutes 560 and 950, each about 50 minutes long under half a knot. */
    private val twoWindows = curve(300L..1300L step 10, listOf(560, 950)) { m ->
        (if (m < 755) (m - 560) / 50.0 else (950 - m) / 50.0).coerceIn(-1.0, 1.0)
    }

    private fun window(once: Instant?) = AlertRule(stationId = id, trigger = AlertTrigger.SlackWindowOpens, once = once)

    @Test fun aOneTimeWindowAlertWatchesTheNextOpeningWhenNoWindowContainsItsMoment() {
        val openings = resolution(window(null), twoWindows, TimeSpan(t(300), t(1300))).occurrences.map { it.event }
        assertEquals(2, openings.size)
        // Pressed at minute 720, between the windows and nearer the first one, seen at minute 660.
        val selected = resolution(window(t(720)), twoWindows, TimeSpan(t(660), t(1300)))
        assertEquals(listOf(openings[1]), selected.occurrences.map { it.event })
        assertTrue(selected.selectionAhead)
    }

    @Test fun aOneTimeWindowAlertWatchesTheWindowContainingItsMomentOverANearerOpening() {
        // A window from about minute 596 to 894, then another opening at about 986.
        val series = curve(400L..1200L step 10, listOf(745, 1010)) { m ->
            when {
                m < 600 -> -1.0
                m < 900 -> if (m < 745) -0.2 else 0.2
                m < 990 -> 1.0
                m < 1040 -> if (m < 1010) 0.2 else -0.2
                else -> -1.0
            }
        }
        val openings = resolution(window(null), series, TimeSpan(t(400), t(1200))).occurrences
        assertEquals(2, openings.size)
        val first = openings[0]
        // Pressed at 880, inside the long window and nearer the second opening.
        val early = resolution(window(t(880)), series, TimeSpan(t(500), t(1200)))
        assertEquals(listOf(first.event), early.occurrences.map { it.event })
        val later = resolution(window(t(880)), series, TimeSpan(t(860), t(1200)))
        assertTrue("the passed opening is not retargeted", later.occurrences.isEmpty())
        assertTrue("the selected window is still open", later.selectionAhead)
        assertFalse(resolution(window(t(880)), series, TimeSpan(t(900), t(1200))).selectionAhead)
    }

    @Test fun aWindowLongerThanSixHoursKeepsItsRuleUntilItCloses() {
        // Open from about minute 596 to 1394: past six hours after a press at 620.
        val series = curve(400L..1600L step 10, listOf(1000)) { m ->
            when {
                m < 600 -> -1.0
                m < 1400 -> if (m < 1000) -0.2 else 0.2
                else -> 1.0
            }
        }
        val pressed = window(t(620))
        val late = resolution(pressed, series, TimeSpan(t(1000), t(1600)))
        assertTrue(late.occurrences.isEmpty())
        assertTrue("still open at minute 1000, past the six hours", late.selectionAhead)
        assertFalse(resolution(pressed, series, TimeSpan(t(1400), t(1600))).selectionAhead)
        // Open for a day: the close lies past the predictions loaded around the moment.
        val day = curve(400L..2400L step 10, listOf(1000)) { m ->
            when {
                m < 600 -> -1.0
                m < 2200 -> if (m < 1000) -0.2 else 0.2
                else -> 1.0
            }
        }
        assertTrue(resolution(pressed, day, TimeSpan(t(2000), t(2400))).selectionAhead)
        assertFalse(resolution(pressed, day, TimeSpan(t(2210), t(2400))).selectionAhead)
    }

    @Test fun aWindowRunningPastThePredictionsIsOpenOnlyThroughTheirLastSample() {
        // The predictions end at minute 800 inside a window that opened at about 596.
        val series = curve(400L..800L step 10, listOf(700)) { m -> if (m < 600) -1.0 else if (m < 700) -0.2 else 0.2 }
        val opening = resolution(window(null), series, TimeSpan(t(400), t(800))).occurrences.single()
        assertNull(opening.end)
        assertEquals(listOf(opening.event), resolution(window(t(780)), series, TimeSpan(t(400), t(1000))).occurrences.map { it.event })
        // A moment after the last sample is not inside that window.
        assertTrue(resolution(window(t(900)), series, TimeSpan(t(400), t(1000))).occurrences.isEmpty())
        assertTrue(resolution(window(t(780)), series, TimeSpan(t(700), t(1000))).selectionAhead)
        assertFalse(resolution(window(t(780)), series, TimeSpan(t(801), t(1000))).selectionAhead)
    }

    @Test fun aWindowAlertWaitsWhileTheComfortCurrentIsOff() {
        val pressed = t(560)
        val held = resolution(window(pressed), twoWindows, TimeSpan(t(400), t(1300)), threshold = 0.0)
        assertEquals(RuleState.HELD, held.state)
        assertTrue(held.occurrences.isEmpty())
        // Restored, it watches its window again.
        assertEquals(RuleState.ACTIVE, resolution(window(pressed), twoWindows, TimeSpan(t(400), t(1300))).state)
        // Saved while Off, it follows the true slack while Off, and waits for review when the setting comes back.
        val chosenOff = window(pressed).copy(windowWasOff = true)
        val slack = resolution(chosenOff, twoWindows, TimeSpan(t(400), t(1300)), threshold = 0.0).occurrences.single()
        assertEquals(t(560), slack.event)
        assertTrue(slack.noWindow)
        assertEquals(RuleState.HELD, resolution(chosenOff, twoWindows, TimeSpan(t(400), t(1300)), now = t(500)).state)
        assertEquals(RuleState.REVIEW_DUE, resolution(chosenOff, twoWindows, TimeSpan(t(400), t(1300)), now = t(560)).state)
        assertTrue(resolution(chosenOff.copy(slackNeedsReview = true, enabled = false), twoWindows, TimeSpan(t(400), t(1300)),
            threshold = 0.0).occurrences.isEmpty())
    }

    @Test fun aCurrentAlertWithTheWindowOffReportsWhenThePredictionsHoldNoTrueSlack() {
        val noSlack = curve(300L..1300L step 10, emptyList()) { 1.0 }
        val span = TimeSpan(t(400), t(1200))
        assertEquals(RuleState.NO_SLACK, resolution(window(null), noSlack, span, threshold = 0.0).state)
        assertEquals(RuleState.NO_SLACK, resolution(window(t(600)).copy(windowWasOff = true), noSlack, span, threshold = 0.0).state)
        assertEquals(RuleState.ACTIVE, resolution(window(null), twoWindows, span, threshold = 0.0).state)
        assertEquals(RuleState.ACTIVE, resolution(window(null), noSlack, span).state)
        assertEquals(RuleState.UNAVAILABLE, resolution(window(null), null, span, threshold = 0.0).state)
    }

    @Test fun theEditorFindsAOneTimeWindowsOpeningAfterItsMomentHasPassed() {
        fun availability(rule: AlertRule, series: PredictionSeries?, now: Instant, threshold: Double = 0.5) = run {
            OccurrenceResolver.openingAvailability(rule, repository(series), zone, 49.0, -123.0, threshold, now)
        }
        val second = resolution(window(null), twoWindows, TimeSpan(t(300), t(1300))).occurrences[1].event
        val pressed = window(t(720))
        val opening = availability(pressed, twoWindows, now = t(730))
        assertEquals(OpeningAvailability.Available(second), opening)
        assertTrue(opening.allowsSave(t(730), 1800))
        // As delivery accepts it: an advance reminder until the opening, one at the opening through its minute.
        assertFalse(opening.allowsSave(second.plusSeconds(20), 1800))
        assertTrue(opening.allowsSave(second.plusSeconds(20), 0))
        assertFalse(opening.allowsSave(second.plusSeconds(60), 0))
        assertEquals(OpeningAvailability.Held, availability(pressed, twoWindows, t(730), threshold = 0.0))
        assertEquals(OpeningAvailability.WaitingForStation, availability(pressed, null, t(730)))
        assertTrue(OpeningAvailability.WaitingForStation.allowsSave(t(730), 1800))
        val calm = curve(300L..1300L step 10, emptyList()) { 1.0 }
        assertEquals(OpeningAvailability.Unavailable, availability(pressed, calm, t(730)))
        assertEquals(OpeningAvailability.NotAWindow, availability(window(null), twoWindows, t(730)))
    }

    private fun current(vararg speeds: Double, slackMinutes: List<Long>) = PredictionSeries.Current(
        speeds.mapIndexed { index, speed -> CurrentPoint(t(index * 10L), speed) },
        slackMinutes.map { CurrentEvent(t(it), 0.0, CurrentEventKind.SLACK) }, null, null,
    )

    @Test fun sampledOverReversalsKeepTheirObservedWindowEvenBelowOneSampleStep() {
        val series = current(-2.0, 2.0, slackMinutes = listOf(5))
        val event = resolve(AlertTrigger.SlackWindowOpens, series).single()
        assertEquals(t(3), event.event)
        assertEquals(t(6), event.end)
        assertFalse(event.noWindow)
        val off = resolve(AlertTrigger.SlackWindowOpens, series, threshold = 0.0).single()
        assertEquals(t(5), off.event)
        assertNull(off.end)
        assertTrue(off.noWindow)
        val outside = current(-2.0, 2.0, slackMinutes = listOf(12))
        val uncovered = resolve(AlertTrigger.SlackWindowOpens, outside).single()
        assertTrue(uncovered.noWindow)
        assertEquals(t(12), uncovered.event)
    }

    @Test fun clippedEdgesNeverBecomeObservedOpeningsOrClosings() {
        val clippedStart = current(-0.2, 0.2, 2.0, slackMinutes = listOf(5))
        assertTrue(resolve(AlertTrigger.SlackWindowOpens, clippedStart).isEmpty())
        val clippedEnd = current(-1.0, -0.2, 0.2, slackMinutes = listOf(15))
        val opening = resolve(AlertTrigger.SlackWindowOpens, clippedEnd).single()
        assertEquals(t(6), opening.event)
        assertNull(opening.end)
        assertFalse(opening.noWindow)
    }

    @Test fun currentPeaksAndDerivedSlacksRequireMatchingSeries() {
        val series = current(-1.0, 2.0, slackMinutes = emptyList()).copy(events = listOf(
            CurrentEvent(t(7), -1.0, CurrentEventKind.MAX_EBB),
            CurrentEvent(t(48), 2.0, CurrentEventKind.MAX_FLOOD),
        ))
        assertEquals(t(7), resolve(AlertTrigger.CurrentPeak(false), series).single().event)
        assertEquals(t(48), resolve(AlertTrigger.CurrentPeak(true), series).single().event)
        assertTrue(resolve(AlertTrigger.Slack, series).isEmpty())
        assertTrue(resolve(AlertTrigger.CurrentPeak(true), series, capability = StationCapabilities.ONLINE_CURRENT).isEmpty())
        val derived = PredictionSeries.Derived(listOf(PredictionSeries.DerivedSlack(t(10), ExtremeKind.HIGH)))
        assertEquals(t(10), resolve(AlertTrigger.Slack, derived).single().event)
        assertTrue(resolve(AlertTrigger.SlackWindowOpens, derived).isEmpty())
    }

    @Test fun directionAndMetresDetermineCrossingsAndExactSamplesCountOnce() {
        val series = PredictionSeries.Tide(listOf(0.0, 1.0, 1.0, 2.0, 0.0).mapIndexed { i, height ->
            TidePoint(t(10L * i), height)
        }, emptyList(), emptyList())
        val up = resolve(AlertTrigger.TideCrossing(1.0, true), series).single()
        assertEquals(t(10), up.event)
        assertEquals(1.0, up.heightM!!, 0.0)
        assertEquals(t(35), resolve(AlertTrigger.TideCrossing(1.0, false), series).single().event)
        assertTrue(resolve(AlertTrigger.TideCrossing(1.0, true), series, TimeSpan(t(11), t(39))).isEmpty())
        assertEquals(TimeSpan(t(10), t(40)), requested)
    }

    @Test fun dailyRanksCompareTheEntireLocalDayIncludingTheRepeatedHour() {
        val midnight = Instant.parse("2025-11-02T07:00:00Z")
        val next = Instant.parse("2025-11-03T08:00:00Z")
        fun hour(index: Long) = midnight.plusSeconds(index * 3600)
        val series = PredictionSeries.Tide(emptyList(), emptyList(), listOf(
            TideExtreme(hour(1), 2.0, ExtremeKind.HIGH), TideExtreme(hour(2), -1.0, ExtremeKind.LOW),
            TideExtreme(hour(13), 4.0, ExtremeKind.HIGH), TideExtreme(hour(24), -2.0, ExtremeKind.LOW),
        ))
        val morning = TimeSpan(hour(1), hour(3))
        assertTrue(resolve(AlertTrigger.TideExtreme(true, true), series, morning).isEmpty())
        assertEquals(TimeSpan(midnight, next), requested)
        assertEquals(hour(1), resolve(AlertTrigger.TideExtreme(true), series, morning).single().event)
        assertEquals(hour(2), resolve(AlertTrigger.TideExtreme(false), series, morning).single().event)
        val day = TimeSpan(midnight, next.minusSeconds(1))
        assertEquals(hour(13), resolve(AlertTrigger.TideExtreme(true, true), series, day).single().event)
        assertEquals(hour(24), resolve(AlertTrigger.TideExtreme(false, true), series, day).single().event)
    }

    @Test fun onceChoosesNearestMinuteIncludingSixHourBoundary() {
        fun slack(time: Instant) = PredictionSeries.DerivedSlack(time, ExtremeKind.LOW)
        val series = PredictionSeries.Derived(listOf(slack(t(5).plusSeconds(59)), slack(t(45).plusSeconds(4))))
        val result = resolve(AlertTrigger.Slack, series, once = t(43), lead = 120).single()
        assertEquals(t(45), result.event)
        assertEquals(t(43), result.fire)
        assertEquals("${result.ruleId}.${t(45).epochSecond}", result.key)
        assertEquals(t(45), resolve(AlertTrigger.Slack, series, once = t(405)).single().event)
        assertTrue(resolve(AlertTrigger.Slack, series, once = t(406)).isEmpty())
    }

    @Test fun aOnceRuleCannotMoveToAnotherOpeningWhenTheHorizonAdvances() {
        val points = listOf(680L to -1.0, 700L to 0.0, 720L to 0.0, 740L to 1.0,
            1050L to 1.0, 1070L to 0.0, 1090L to 0.0, 1110L to -1.0)
        val series = PredictionSeries.Current(points.map { (minute, speed) -> CurrentPoint(t(minute), speed) },
            listOf(720L, 1090L).map { CurrentEvent(t(it), 0.0, CurrentEventKind.SLACK) }, null, null)
        val trigger = AlertTrigger.SlackWindowOpens
        val once = t(720)
        assertEquals(t(690), resolve(trigger, series, TimeSpan(t(600), t(1200)), once = once).single().event)
        assertTrue(resolve(trigger, series, TimeSpan(t(705), t(1200)), once = once).isEmpty())
    }

    @Test fun sunFiltersApplyToTheEventEvenWhenItsReminderFiresAtNight() {
        val start = Instant.parse("2026-06-21T07:00:00Z")
        val span = TimeSpan(start, start.plusSeconds(86400))
        val slacks = (0..1440 step 5).map { minute ->
            PredictionSeries.DerivedSlack(start.plusSeconds(minute * 60L), ExtremeKind.LOW)
        }
        val series = PredictionSeries.Derived(slacks)
        val daylight = resolve(AlertTrigger.Slack, series, span, lead = 43200, sun = SunWindow.DAYLIGHT)
        assertTrue(daylight.any { it.event == start.plusSeconds(43200) && it.fire == start })
        assertFalse(daylight.any { it.event == start })
        val golden = resolve(AlertTrigger.Slack, series, span, sun = SunWindow.GOLDEN_HOUR)
        val blue = resolve(AlertTrigger.Slack, series, span, sun = SunWindow.BLUE_HOUR)
        assertTrue(golden.isNotEmpty() && blue.isNotEmpty())
        assertTrue(daylight.map { it.event }.containsAll(golden.map { it.event }))
        assertTrue(blue.none { b -> daylight.any { it.event == b.event } })
    }

    @Test fun aRescheduledSlackAlertKeepsEachOccurrenceKey() {
        // Alerts §4: harmonic current slacks come from fixed UTC-day searches, so a later pass names the same slacks.
        val f = java.io.File(System.getProperty("predictionFixtures"), "currents-parity.json")
            .bufferedReader().use { com.google.gson.JsonParser.parseReader(it).asJsonObject }.getAsJsonObject("harmonic")
        val station = CurrentStation(f.getAsJsonArray("constituents").map { it.asJsonObject }.map {
            HarmonicConstituent(it["name"].asString, it["amplitude"].asDouble, it["phase"].asDouble)
        }, f["floodDirection"].asDouble, f["ebbDirection"].asDouble, f["offset"].asDouble)
        val engine = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose): PredictionResult =
                PredictionResult.Ready(id, span, "fixture", StationCapabilities.HARMONIC_CURRENT, EngineAdapter.current(station, span))
        }
        val rule = window(null)
        // The padded query of a 05:55Z pass starts the day before; later passes start on the day itself or mid-day.
        val now = Instant.parse("2026-06-01T05:55:00Z")
        val week = now.plusSeconds(7 * 86400L)
        fun keys(from: Instant) = run { OccurrenceResolver.resolve(rule, engine, TimeSpan(from, week), zone, 49.0, -123.0, 0.0) }
        val found = keys(now)
        val slacks = station.slacks(now, week).map { it.time.truncatedTo(java.time.temporal.ChronoUnit.MINUTES) }
        assertTrue(slacks.isNotEmpty() && found.all { it.noWindow })
        assertEquals(slacks, found.map { it.event })
        for (later in listOf(now.plusSeconds(720), Instant.parse("2026-06-02T11:37:00Z"))) {
            assertEquals("from $later", found.filter { it.event >= later }.map { it.key }, keys(later).map { it.key })
        }
    }

    @Test fun eclipseOccurrenceUsesFirstUmbralContact() {
        val span = TimeSpan(Instant.parse("2026-03-03T00:00:00Z"), Instant.parse("2026-03-04T00:00:00Z"))
        val event = resolve(AlertTrigger.Eclipse, PredictionSeries.Derived(emptyList()), span).single()
        val first = io.openwaters.almanac.lunarEclipses(span.start, span.end).single().u1!!
        assertEquals(first.truncatedTo(java.time.temporal.ChronoUnit.MINUTES), event.event)
    }
}
