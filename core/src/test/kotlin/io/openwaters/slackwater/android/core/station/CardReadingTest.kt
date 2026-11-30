package io.openwaters.slackwater.android.core.station

import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.ExtremeKind
import io.openwaters.slackwater.TideExtreme
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.TideRatePoint
import io.openwaters.slackwater.android.core.prediction.BoundedPredictions
import io.openwaters.slackwater.android.core.prediction.PredictionResult
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.StationCapabilities
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import java.time.Duration
import java.time.Instant
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class CardReadingTest {
    private val t0 = Instant.parse("2026-06-01T00:00:00Z")
    private val id = StationId("noaa/1")

    private fun at(minutes: Long) = t0.plus(Duration.ofMinutes(minutes))

    private fun ready(series: PredictionSeries, capabilities: StationCapabilities, hours: Long = 6) =
        PredictionResult.Ready(id, TimeSpan(t0, at(hours * 60)), "test", capabilities, series)

    // A rising tide from 1 m at t0 to 2 m at 6 h, high water at 6 h.
    private val tide = PredictionSeries.Tide(
        points = (0..36).map { TidePoint(at(it * 10L), 1.0 + it / 36.0) },
        rates = (0..36).map { TideRatePoint(at(it * 10L), 1.0 / 6) },
        events = listOf(TideExtreme(at(360), 2.0, ExtremeKind.HIGH)),
    )

    @Test fun aTideReadsItsHeightAndDirection() {
        val reading = cardReading(ready(tide, StationCapabilities.HARMONIC_TIDE), at(180)) as CardReading.Tide
        assertEquals(1.5, reading.heightMetres, 1e-9)
        assertTrue(reading.rising)
    }

    // A Canadian preview rounded to the centimetre: a flat high from 45 to 75 min, then a flat low from 2 h 30 min to 2 h 45 min.
    @Test fun aPreviewsFlatHighReadsRisingToItsMidpointAndFallingAfterIt() {
        val heights = listOf(1.0, 1.5, 1.9, 2.0, 2.0, 2.0, 1.9, 1.5, 1.0, 0.6, 0.5, 0.5, 0.6, 1.0)
        val preview = BoundedPredictions.tide(id, TimeSpan(t0, at(195)),
            heights.mapIndexed { i, h -> TidePoint(at(i * 15L), h) })
        assertTrue((cardReading(preview, at(50)) as CardReading.Tide).rising)
        // At the turn itself a card has no High state; it still reads Rising.
        assertTrue((cardReading(preview, at(60)) as CardReading.Tide).rising)
        assertFalse((cardReading(preview, at(70)) as CardReading.Tide).rising)
        assertEquals(2.0, (cardReading(preview, at(70)) as CardReading.Tide).heightMetres, 1e-9)
    }

    // A falling tide whose next low lies past the loaded span.
    @Test fun withNoLaterTurnLoadedATideReadsByTheSignOfItsRate() {
        val falling = PredictionSeries.Tide(
            points = (0..36).map { TidePoint(at(it * 10L), 2.0 - it / 36.0) },
            rates = (0..36).map { TideRatePoint(at(it * 10L), -1.0 / 6) },
            events = emptyList(),
        )
        assertFalse((cardReading(ready(falling, StationCapabilities.HARMONIC_TIDE), at(180)) as CardReading.Tide).rising)
    }

    @Test fun outsideCoverageOrWithoutADownloadThereIsNoReading() {
        assertEquals(CardReading.Unavailable, cardReading(ready(tide, StationCapabilities.HARMONIC_TIDE), at(400)))
        assertEquals(CardReading.NotDownloaded, cardReading(PredictionResult.Unavailable(PredictionResult.Reason.MISSING_DOWNLOAD), t0))
        assertEquals(CardReading.Unavailable, cardReading(PredictionResult.Unavailable(PredictionResult.Reason.INVALID_MODEL), t0))
    }

    @Test fun aDisjointResultReadsTheBlockCoveringTheMoment() {
        val early = ready(tide, StationCapabilities.ONLINE_CURRENT, hours = 2)
        val result = PredictionResult.Disjoint(listOf(early.copy(coverage = TimeSpan(at(240), at(360))), early))
        assertTrue(cardReading(result, at(60)) is CardReading.Tide)
        assertEquals(CardReading.Unavailable, cardReading(result, at(200)))
    }

    // A flood peaking at 2 kn on 090°, slack at 3 h, then ebb on 270°.
    private fun current(cross: Double = 0.0) = PredictionSeries.Current(
        points = (0..36).map {
            val major = 2.0 * Math.cos(Math.PI * it / 36.0)
            CurrentPoint(at(it * 10L), major, Math.hypot(major, cross), if (major >= 0) 90.0 else 270.0)
        },
        events = listOf(
            CurrentEvent(at(0), 2.0, CurrentEventKind.MAX_FLOOD, 90.0),
            CurrentEvent(at(180), 0.0, CurrentEventKind.SLACK),
            CurrentEvent(at(360), -2.0, CurrentEventKind.MAX_EBB, 270.0),
        ),
        floodBearing = 90.0, ebbBearing = 270.0,
    )

    @Test fun aCurrentReadsSpeedStateAndSet() {
        val flooding = cardReading(ready(current(), StationCapabilities.HARMONIC_CURRENT), at(60)) as CardReading.Current
        assertEquals(CardCurrentState.FLOODING, flooding.state)
        assertEquals(2.0 * Math.cos(Math.PI / 6), flooding.speedKnots, 1e-6)
        assertEquals(90.0, flooding.setDegrees!!, 1e-6)
        assertFalse(flooding.approximate)
        val ebbing = cardReading(ready(current(), StationCapabilities.HARMONIC_CURRENT), at(300)) as CardReading.Current
        assertEquals(CardCurrentState.EBBING, ebbing.state)
        assertEquals(270.0, ebbing.setDegrees!!, 1e-6)
    }

    @Test fun aLullReadsAsTheFloodOrEbbItWeakens() {
        // Flood weakens to 0.7 kn at 1 h and ebb to -0.7 kn at 3 h, neither reversing.
        val lulls = PredictionSeries.Current(
            points = (0..24).map { CurrentPoint(at(it * 10L), if (it <= 12) 1.5 - 0.8 * Math.cos(Math.PI * it / 6.0) else -1.5 + 0.8 * Math.cos(Math.PI * it / 6.0)) },
            events = listOf(CurrentEvent(at(60), 0.7, CurrentEventKind.MIN_FLOOD, 90.0), CurrentEvent(at(180), -0.7, CurrentEventKind.MIN_EBB, 270.0)),
            floodBearing = 90.0, ebbBearing = 270.0,
        )
        assertEquals(CardCurrentState.FLOODING, (cardReading(ready(lulls, StationCapabilities.HARMONIC_CURRENT), at(60)) as CardReading.Current).state)
        assertEquals(CardCurrentState.EBBING, (cardReading(ready(lulls, StationCapabilities.HARMONIC_CURRENT), at(180)) as CardReading.Current).state)
    }

    @Test fun onlyTrueSlackIsSlackWhenCrossFlowPersists() {
        val slack = cardReading(ready(current(), StationCapabilities.HARMONIC_CURRENT), at(180)) as CardReading.Current
        assertEquals(CardCurrentState.SLACK, slack.state)
        assertNull(slack.setDegrees)
        // A zero major axis with cross-flow is not a true slack; weak flow has a neutral set.
        val crossing = cardReading(ready(current(cross = 0.3), StationCapabilities.HARMONIC_CURRENT), at(180)) as CardReading.Current
        assertEquals(CardCurrentState.FLOODING, crossing.state)
        assertEquals(0.3, crossing.speedKnots, 1e-9)
        assertNotNull(crossing.setDegrees)
        val faint = cardReading(ready(current(cross = 0.04), StationCapabilities.HARMONIC_CURRENT), at(180)) as CardReading.Current
        assertEquals(CardCurrentState.FLOODING, faint.state)
        assertNull(faint.setDegrees)
    }

    @Test fun earlyAndBoundedCanadianModelsAreApproximate() {
        for (capabilities in listOf(StationCapabilities.PROVISIONAL_CURRENT, StationCapabilities.BOUNDED_CURRENT)) {
            assertTrue((cardReading(ready(current(), capabilities), at(60)) as CardReading.Current).approximate)
        }
        assertFalse((cardReading(ready(current(), StationCapabilities.FINAL_CURRENT), at(60)) as CardReading.Current).approximate)
    }

    @Test fun aDerivedGateReadsItsPhase() {
        val slacks = listOf(
            PredictionSeries.DerivedSlack(at(60), ExtremeKind.LOW),
            PredictionSeries.DerivedSlack(at(240), ExtremeKind.HIGH),
        )
        assertEquals(CardCurrentState.SLACK, derivedPhase(slacks, at(72)))
        assertEquals(CardCurrentState.FLOODING, derivedPhase(slacks, at(73)))
        // Toward a low-water slack the water ebbs; past the last high-water slack it ebbs too.
        assertEquals(CardCurrentState.EBBING, derivedPhase(slacks.take(1), at(0)))
        assertEquals(CardCurrentState.EBBING, derivedPhase(slacks, at(300)))
        assertNull(derivedPhase(emptyList(), at(0)))
        val result = ready(PredictionSeries.Derived(slacks), StationCapabilities.DERIVED_TIMING)
        assertEquals(CardReading.Derived(CardCurrentState.FLOODING), cardReading(result, at(120)))
    }

    /** Issue #76: with no slack in its span, a derived gate reads its phase from the nearest slacks outside it. */
    @Test fun aDerivedGateWithNoSlackInItsSpanReadsItsNeighboursPhase() {
        val before = PredictionSeries.DerivedSlack(at(-120), ExtremeKind.HIGH)
        val after = PredictionSeries.DerivedSlack(at(480), ExtremeKind.LOW)
        val gap = PredictionSeries.Derived(emptyList(), before, after)
        val result = ready(gap, StationCapabilities.DERIVED_TIMING)
        // Toward a low-water slack past the span's end, the water ebbs.
        assertEquals(CardReading.Derived(CardCurrentState.EBBING), cardReading(result, at(180)))
        // Within the slack window of a slack just outside the span, it reads Slack.
        val near = PredictionSeries.Derived(emptyList(), after = PredictionSeries.DerivedSlack(at(370), ExtremeKind.LOW))
        assertEquals(CardReading.Derived(CardCurrentState.SLACK), cardReading(ready(near, StationCapabilities.DERIVED_TIMING), at(360)))
        // A slack before the span alone still gives the phase that follows it.
        val pastHigh = PredictionSeries.Derived(emptyList(), before = before)
        assertEquals(CardReading.Derived(CardCurrentState.EBBING),
            cardReading(ready(pastHigh, StationCapabilities.DERIVED_TIMING), at(180)))
        // A neighbour counts within 30 hours of the reading, whatever span was loaded, and not past that.
        val edge = PredictionSeries.Derived(emptyList(), after = PredictionSeries.DerivedSlack(at(180 + 30 * 60), ExtremeKind.LOW))
        assertEquals(CardReading.Derived(CardCurrentState.EBBING), cardReading(ready(edge, StationCapabilities.DERIVED_TIMING), at(180)))
        assertEquals(CardReading.Unavailable, cardReading(ready(edge, StationCapabilities.DERIVED_TIMING), at(179)))
        val early = PredictionSeries.Derived(emptyList(), before = PredictionSeries.DerivedSlack(at(-30 * 60), ExtremeKind.HIGH))
        assertEquals(CardReading.Derived(CardCurrentState.EBBING), cardReading(ready(early, StationCapabilities.DERIVED_TIMING), at(0)))
        assertEquals(CardReading.Unavailable, cardReading(ready(early, StationCapabilities.DERIVED_TIMING), at(1)))
        // With nothing either side there is still no phase to give.
        assertEquals(CardReading.Unavailable, cardReading(ready(PredictionSeries.Derived(emptyList()), StationCapabilities.DERIVED_TIMING), at(180)))
    }

    @Test fun nonFiniteNumbersReadAsUnavailable() {
        val broken = tide.copy(points = tide.points.map { it.copy(heightMetres = Double.NaN) })
        assertEquals(CardReading.Unavailable, cardReading(ready(broken, StationCapabilities.FITTED_TIDE), at(180)))
        val fast = current().copy(points = current().points.map { it.copy(magnitudeKnots = Double.POSITIVE_INFINITY) })
        assertEquals(CardReading.Unavailable, cardReading(ready(fast, StationCapabilities.FINAL_CURRENT), at(60)))
    }

    @Test fun aHeightTooLargeForFeetCannotBeShownInEitherUnit() {
        assertTrue(heightShowsInEitherUnit(heightInMetres(8.4, imperial = true)))
        assertEquals(8.4, heightInUnit(heightInMetres(8.4, imperial = true), imperial = true), 1e-12)
        // Finite in metres, but feet overflow, which formatHeightValue cannot print.
        assertFalse(heightShowsInEitherUnit(1e308))
        assertFalse(heightShowsInEitherUnit(Double.NaN))
    }

    @Test fun aHeightIsReadInTheLocaleItIsPrintedIn() {
        val german = Locale.GERMANY
        assertEquals(2.5, requireNotNull(parseHeightValue("2,5", german)), 0.0)
        // What the editor shows reads back as the same number.
        assertEquals(8.4, requireNotNull(parseHeightValue(formatHeightValue(8.4 * 0.3048, true, german), german)), 0.0)
        assertEquals(2.5, requireNotNull(parseHeightValue("2.5", german)), 0.0)
        assertEquals(2.5, requireNotNull(parseHeightValue(" 2.5 ", Locale.US)), 0.0)
        assertEquals(-0.5, requireNotNull(parseHeightValue("-0,5", german)), 0.0)
        // Swedish prints a true minus sign.
        val swedish = Locale.forLanguageTag("sv-SE")
        assertEquals(-0.5, requireNotNull(parseHeightValue(formatHeightValue(-0.5, false, swedish), swedish)), 0.0)
        // Hebrew and Arabic can put a bidi mark before the minus sign, and Arabic can print its own digits.
        for (tag in listOf("he-IL", "ar-EG", "fa-IR")) {
            val locale = Locale.forLanguageTag(tag)
            assertEquals(tag, -0.3, requireNotNull(parseHeightValue(formatHeightValue(-0.3, false, locale), locale)), 0.0)
        }
        assertEquals(-0.3, requireNotNull(parseHeightValue("‎-0.30", Locale.forLanguageTag("he-IL"))), 0.0)
        assertEquals(10.0, requireNotNull(parseHeightValue("10", Locale.US)), 0.0)
        // In English a comma groups digits, which a height never does.
        assertNull(parseHeightValue("2,5", Locale.US))
        assertNull(parseHeightValue("1e3", Locale.US))
        assertNull(parseHeightValue("1.000,5", german))
        assertNull(parseHeightValue("NaN", Locale.US))
        assertNull(parseHeightValue("", german))
        assertNull(parseHeightValue("-", german))
    }

    @Test fun valuesFormatInTheChosenUnits() {
        assertEquals("4.2", formatHeightValue(1.28, imperial = true, Locale.US))
        assertEquals("1.28", formatHeightValue(1.28, imperial = false, Locale.US))
        assertEquals("0.00", formatHeightValue(-0.004, imperial = false, Locale.US))
        assertEquals("-0.01", formatHeightValue(-0.005, imperial = false, Locale.US))
        assertEquals("1,28", formatHeightValue(1.28, imperial = false, Locale.GERMANY))
        assertEquals("1.5", formatSpeedValue(1.45, SpeedUnitKind.KNOTS, Locale.US))
        assertEquals("2.8", formatSpeedValue(1.5, SpeedUnitKind.KILOMETRES_PER_HOUR, Locale.US))
        assertEquals("0.8", formatSpeedValue(1.5, SpeedUnitKind.METRES_PER_SECOND, Locale.US))
        assertEquals("SW", formatSet(225.0, asBearing = false))
        assertEquals("225°", formatSet(225.0, asBearing = true))
        assertEquals("005°", formatSet(4.6, asBearing = true))
        assertEquals("000°", formatSet(359.6, asBearing = true))
    }

    @Test fun theCardSpanCoversOneAndAHalfSwingsBackAndTwoAndAHalfAhead() {
        val span = cardSpan(t0)
        assertEquals(Duration.ofSeconds((6.21 * 3600 * 1.5).toLong()), Duration.between(span.start, t0))
        assertEquals(Duration.ofSeconds((6.21 * 3600 * 2.5).toLong()), Duration.between(t0, span.end))
    }

    /** List §6.2: moving water whose set is unknown reads its full speed with no phase or set. */
    @Test fun aSpeedWithoutADirectionReadsAsRotationWithNoPhase() {
        val points = io.openwaters.slackwater.android.core.downloads.fillUnknownAxis(listOf(
            CurrentPoint(at(0), 1.0, 1.0, 135.0),
            CurrentPoint(at(15), 0.0, 1.2, null, magnitudeIsKnown = true),
            CurrentPoint(at(30), 1.0, 1.0, 135.0),
        ))
        val result = BoundedPredictions.current(id, TimeSpan(at(0), at(30)), points, 135.0, 315.0)
        val unknown = cardReading(result, at(15)) as CardReading.Current
        assertTrue(unknown.directionUnknown)
        assertNull(unknown.setDegrees)
        assertEquals(1.2, unknown.speedKnots, 1e-9)
        // Between a known sample and the bearingless one, the set is still unknown.
        assertTrue((cardReading(result, at(5)) as CardReading.Current).directionUnknown)
        val known = cardReading(result, at(0)) as CardReading.Current
        assertFalse(known.directionUnknown)
        assertEquals(135.0, known.setDegrees!!, 1e-9)
    }

    /** A bearingless speed whose chart estimate is clamped to its own speed is still of unknown set, at and beside it. */
    @Test fun aClampedBearinglessSpeedStillReadsAsRotation() {
        fun unknownAt(points: List<CurrentPoint>, vararg minutes: Long) {
            val result = BoundedPredictions.current(id, TimeSpan(points.first().time, points.last().time),
                io.openwaters.slackwater.android.core.downloads.fillUnknownAxis(points), 135.0, 315.0)
            for (m in minutes) assertTrue("at $m", (cardReading(result, at(m)) as CardReading.Current).directionUnknown)
        }
        val unknown = CurrentPoint(at(15), 0.0, 1.0, null, magnitudeIsKnown = true)
        // Its neighbours interpolate to 2 kn, so the estimate is clamped to its 1 kn: speed equals magnitude.
        unknownAt(listOf(CurrentPoint(at(0), 2.0, 2.0, 135.0), unknown, CurrentPoint(at(30), 2.0, 2.0, 135.0)), 15, 20)
        // At a block's end it has no known sample on one side, and its estimate is 0.
        unknownAt(listOf(CurrentPoint(at(0), 2.0, 2.0, 135.0), unknown), 15)
        unknownAt(listOf(unknown.copy(time = at(0)), unknown), 0, 10, 15)
    }
}
