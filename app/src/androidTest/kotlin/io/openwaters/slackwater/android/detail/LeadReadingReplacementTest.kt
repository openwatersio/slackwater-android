package io.openwaters.slackwater.android.detail

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.ExtremeKind
import io.openwaters.slackwater.HarmonicConstituent
import io.openwaters.slackwater.HeightOffset
import io.openwaters.slackwater.Station
import io.openwaters.slackwater.SubordinateTideStation
import io.openwaters.slackwater.TideExtreme
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.TideRatePoint
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.prediction.ChartModel
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.prediction.SubordinateTideKnots
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.station.formatHeightValue
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Scrubber §9.1: the tide lead reads the engine-exact height at the selected moment, not the graph's interpolation.
 * A harmonic or fitted model answers on the frame that shows it: when the page opens, through a drag, and when a new
 * week loads under the moment. A subordinate model answers on the frame from its turns once they are found for the
 * loaded window (#247); until then it is asked off the main thread, so its lead shows the interpolation until the
 * answer lands. Off the main thread, the test models answer only once released, so a frame that waits for another
 * thread's answer shows the interpolated height.
 */
class LeadReadingReplacementTest {
    @get:Rule val compose = createComposeRule()
    private val selected = Instant.parse("2026-11-06T18:00:00Z")
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val locale get() = context.resources.configuration.locales[0]
    private val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Tide)
    private val offMain = CountDownLatch(1)
    private val askedOnMain = AtomicInteger()
    private val askedOffMain = AtomicInteger()
    /** The moments a subordinate engine was asked for off the main thread. */
    private val askedOffMainAt = CopyOnWriteArrayList<Instant>()
    /** The moments the off-main lead worker has finished with, in order. */
    private val worked = CopyOnWriteArrayList<Instant>()

    @After fun release() = offMain.countDown()

    /** The model's height, 1.50 m at [selected] and a centimetre more for each minute after it. */
    private fun exact(at: Instant) = 1.5 + (at.epochSecond - selected.epochSecond) / 60 * 0.01

    private fun model(subordinate: Boolean) = ChartModel.Tide(subordinate) { at, _, _ ->
        if (Looper.myLooper() == Looper.getMainLooper()) askedOnMain.incrementAndGet() else {
            offMain.await(30, TimeUnit.SECONDS)
            askedOffMain.incrementAndGet()
        }
        listOf(TidePoint(at, exact(at)))
    }

    /**
     * Interpolated, the samples read 1.00 m at [selected], rising by their rate. With [append] the series runs on an
     * hour further and brings a low after [selected], so the new scene reads falling toward it.
     */
    private fun tide(append: Boolean = false): PredictionSeries.Tide {
        val points = listOf(
            TidePoint(selected.minusSeconds(3600), 0.8),
            TidePoint(selected, 1.0),
            TidePoint(selected.plusSeconds(3600), 1.2),
        ) + if (append) listOf(TidePoint(selected.plusSeconds(7200), 1.4)) else emptyList()
        val turns = if (append) listOf(TideExtreme(selected.plusSeconds(7200), 0.5, ExtremeKind.LOW)) else emptyList()
        return PredictionSeries.Tide(points, points.map { TideRatePoint(it.time, 0.2) }, turns)
    }

    private fun lead() = compose.onAllNodes(hasTestTag("leadTestStrip")).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrElseNullable(SemanticsProperties.StateDescription) { null }?.split(", ")

    private fun show(series: () -> PredictionSeries, subordinate: Boolean = false, moment: () -> Instant = { selected }) {
        val model = model(subordinate)
        compose.setContent {
            Box(Modifier.width(260.dp)) {
                TimelineCanvas(station, series(), emptyList(), moment(), selected, chartModel = model, showSky = false,
                    controlsVisible = false, onLeadWorked = { worked += it }, inputModifier = { spoken ->
                        Modifier.testTag("leadTestStrip").semantics { stateDescription = spoken }
                    })
            }
        }
    }

    @Test fun theFirstFramesReadTheExactHeight() {
        compose.mainClock.autoAdvance = false
        show({ tide() })
        val frames = (1..5).map { compose.mainClock.advanceTimeByFrame(); lead()?.getOrNull(1) }
        assertEquals("An opening frame did not read the exact height", listOf(formatHeightValue(1.5, false, locale)),
            frames.distinct())
    }

    @Test fun aDragReadsTheExactHeightOnEveryFrame() {
        var moment by mutableStateOf(selected)
        compose.mainClock.autoAdvance = false
        show({ tide() }, moment = { moment })
        compose.mainClock.advanceTimeByFrame()
        // A drag moves the selection a little on every frame, here a minute, across the samples' interpolation, whose
        // 1.00 to 1.07 m never rounds to the model's 1.51 to 1.70 m.
        val frames = (1..20).map { minute ->
            compose.runOnUiThread { moment = selected.plusSeconds(minute * 60L) }
            compose.mainClock.advanceTimeByFrame()
            lead()?.getOrNull(1)
        }
        val expected = (1..20).map { minute -> formatHeightValue(exact(selected.plusSeconds(minute * 60L)), false, locale) }
        assertEquals("A frame of the drag did not read the exact height", expected, frames)
    }

    @Test fun aNewWeekUnderAnUnchangedMomentKeepsTheExactHeightAndTakesTheNewState() {
        var series by mutableStateOf(tide())
        compose.mainClock.autoAdvance = false
        show({ series })
        compose.mainClock.advanceTimeByFrame()
        assertEquals("The first week's lead did not read rising", context.getString(R.string.card_rising), lead()!![0])
        compose.runOnUiThread { series = tide(append = true) }
        val frames = (1..10).map { compose.mainClock.advanceTimeByFrame(); lead()?.take(2) }
        assertEquals("A frame after the week loaded left the exact height or did not read falling toward the new low",
            listOf(listOf(context.getString(R.string.card_falling), formatHeightValue(1.5, false, locale))), frames.distinct())
    }

    /** A moment past the loaded samples has no reading, so a week that covers it reads the exact height on its first frame. */
    @Test fun aWeekThatCoversAMomentWithNoReadingReadsTheExactHeight() {
        val short = listOf(TidePoint(selected.minusSeconds(7200), 0.6), TidePoint(selected.minusSeconds(3600), 0.8))
        var series by mutableStateOf<PredictionSeries>(PredictionSeries.Tide(short, short.map { TideRatePoint(it.time, 0.2) }, emptyList()))
        compose.mainClock.autoAdvance = false
        show({ series })
        compose.mainClock.advanceTimeByFrame()
        assertFalse("A moment with no samples showed a value", lead()!!.contains(context.getString(R.string.spoken_metres)))
        assertEquals("The model was asked at a moment with no samples", 0, askedOnMain.get() + askedOffMain.get())
        compose.runOnUiThread { series = tide() }
        val frames = (1..5).map { compose.mainClock.advanceTimeByFrame(); lead()?.getOrNull(1) }
        assertEquals("A frame of the covering week did not read the exact height", listOf(formatHeightValue(1.5, false, locale)),
            frames.distinct())
    }

    /**
     * On a subordinate station, a week that covers a moment that had no reading shows its own value while the model
     * is asked, never the blank reading of the moment before it.
     */
    @Test fun aWeekThatCoversASubordinateMomentWithNoReadingShowsItsOwnValue() {
        val short = listOf(TidePoint(selected.minusSeconds(7200), 0.6), TidePoint(selected.minusSeconds(3600), 0.8))
        var series by mutableStateOf<PredictionSeries>(PredictionSeries.Tide(short, short.map { TideRatePoint(it.time, 0.2) }, emptyList()))
        show({ series }, subordinate = true)
        // The worker reads no samples at the uncovered moment, so it never asks the model and nothing on screen shows it
        // has finished. It reports the moment once it has, after keeping or dropping the blank reading.
        compose.waitUntil(10_000) { selected in worked }
        compose.waitForIdle()
        assertFalse("A moment with no samples showed a value", lead()!!.contains(context.getString(R.string.spoken_metres)))
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { series = tide() }
        val frames = (1..10).map { compose.mainClock.advanceTimeByFrame(); lead()?.getOrNull(1) }
        assertEquals("A frame of the covering week did not read its own value", listOf(formatHeightValue(1.0, false, locale)),
            frames.distinct())
    }

    /**
     * A subordinate station whose turns aren't found is asked off the main thread, so its first frames read the
     * interpolation (#247).
     */
    @Test fun aSubordinateStationIsAskedOffTheMainThread() {
        compose.mainClock.autoAdvance = false
        show({ tide() }, subordinate = true)
        val frames = (1..5).map { compose.mainClock.advanceTimeByFrame(); lead()?.getOrNull(1) }
        assertEquals("A subordinate station's opening frame did not read the interpolation",
            listOf(formatHeightValue(1.0, false, locale)), frames.distinct())
        offMain.countDown()
        compose.mainClock.autoAdvance = true
        compose.waitUntil(10_000) { lead()?.getOrNull(1) == formatHeightValue(1.5, false, locale) }
        assertEquals("A subordinate station's model was asked on the main thread", 0, askedOnMain.get())
    }

    /**
     * #247: once a subordinate station's turns are found for the loaded window, a drag reads the engine's exact height on
     * every frame from them, with the engine itself never asked on the main thread and its off-main answer held back.
     * The station's heights run near 10 m, so they never round like the samples' 1.00 to 1.07 m.
     */
    @Test fun aSubordinateStationReadsTheExactHeightOnEveryFrameOnceItsTurnsAreFound() {
        fun reference(scale: Double) = Station(listOf(HarmonicConstituent("M2", 1.2 * scale, 40.0),
            HarmonicConstituent("K1", 0.4 * scale, 120.0)), 10.0 * scale)
        val engine = SubordinateTideStation(reference(1.0), 1800.0, -2400.0, HeightOffset.Fixed(0.2, -0.1))
        fun exactAt(at: Instant) = formatHeightValue(engine.heights(at, at.plusSeconds(1), 1.0).first().heightMetres, false, locale)
        val model = ChartModel.Tide(subordinate = true, turns = { from, to, known ->
            SubordinateTideKnots.find(engine, reference(SubordinateTideKnots.REFERENCE_SCALE), true, from, to, known)
        }) { from, to, step ->
            if (Looper.myLooper() == Looper.getMainLooper()) askedOnMain.incrementAndGet() else {
                offMain.await(30, TimeUnit.SECONDS)
                askedOffMain.incrementAndGet()
                askedOffMainAt += from
            }
            engine.heights(from, to, step)
        }
        var moment by mutableStateOf(selected)
        compose.setContent {
            Box(Modifier.width(260.dp)) {
                TimelineCanvas(station, tide(), emptyList(), moment, selected, chartModel = model, showSky = false,
                    controlsVisible = false, onLeadWorked = { worked += it }, inputModifier = { spoken ->
                        Modifier.testTag("leadTestStrip").semantics { stateDescription = spoken }
                    })
            }
        }
        // With the engine's off-main answer held back, only the turns can bring the exact height.
        compose.waitUntil(10_000) { lead()?.getOrNull(1) == exactAt(selected) }
        compose.mainClock.autoAdvance = false
        val frames = (1..20).map { minute ->
            compose.runOnUiThread { moment = selected.plusSeconds(minute * 60L) }
            compose.mainClock.advanceTimeByFrame()
            lead()?.getOrNull(1)
        }
        assertEquals("A frame of the drag did not read the exact height", (1..20).map { exactAt(selected.plusSeconds(it * 60L)) },
            frames)
        assertEquals("The engine was asked on the main thread", 0, askedOnMain.get())
        // Released, the engine answers at most the opening moment, if it was asked before the turns were found, and is
        // not asked for the drag's last moment, which the turns reach. Nothing on screen shows the worker has moved on,
        // so the test waits for it to report that last moment, which it handles after any earlier ask.
        offMain.countDown()
        compose.mainClock.autoAdvance = true
        compose.waitUntil(10_000) { worked.lastOrNull() == selected.plusSeconds(20 * 60L) }
        assertTrue("The engine was asked off the main thread for a moment the turns reach: $askedOffMainAt",
            askedOffMainAt.size <= 1 && askedOffMainAt.all { it == selected })
    }

    /**
     * A week arriving under a subordinate station's unchanged moment keeps the exact height its model gave there while
     * the model is asked again for the new scene, and takes its state from the new scene.
     */
    @Test fun aNewWeekUnderASubordinateStationKeepsTheExactHeightWhileItIsAskedAgain() {
        var series by mutableStateOf(tide())
        // The model answers its first call at once and holds the next until released, so a frame that waits for the
        // new scene's answer shows the interpolated height.
        val second = CountDownLatch(1)
        val asked = AtomicInteger()
        val model = ChartModel.Tide(subordinate = true) { at, _, _ ->
            if (asked.incrementAndGet() > 1) second.await(30, TimeUnit.SECONDS)
            listOf(TidePoint(at, exact(at)))
        }
        compose.setContent {
            Box(Modifier.width(260.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, selected, chartModel = model, showSky = false,
                    controlsVisible = false, onLeadWorked = { worked += it }, inputModifier = { spoken ->
                        Modifier.testTag("leadTestStrip").semantics { stateDescription = spoken }
                    })
            }
        }
        val height = formatHeightValue(1.5, false, locale)
        try {
            compose.waitUntil(10_000) { lead()?.getOrNull(1) == height }
            compose.mainClock.autoAdvance = false
            compose.runOnUiThread { series = tide(append = true) }
            val frames = (1..10).map { compose.mainClock.advanceTimeByFrame(); lead()?.take(2) }
            assertEquals("A frame after the week loaded left the exact height or did not read falling toward the new low",
                listOf(listOf(context.getString(R.string.card_falling), height)), frames.distinct())
        } finally {
            second.countDown()
            compose.mainClock.autoAdvance = true
        }
        // The model is asked again for the new scene, and its answer reads the same. The first scene's worker reported
        // the moment once, so the new scene's answer has landed when it is reported a second time.
        compose.waitUntil(10_000) { worked.count { it == selected } >= 2 }
        compose.waitForIdle()
        assertEquals("The model was not asked again for the new scene", 2, asked.get())
        assertEquals(listOf(context.getString(R.string.card_falling), height), lead()?.take(2))
    }
}
