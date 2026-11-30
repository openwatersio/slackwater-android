package io.openwaters.slackwater.android.detail

import android.os.SystemClock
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
import io.openwaters.slackwater.TideExtreme
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.TideRatePoint
import io.openwaters.slackwater.android.core.prediction.ChartModel
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.station.formatHeightValue
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test

/**
 * Scrubber §9.1: the tide lead reads the engine-exact height, not the graph's interpolation. A neighbouring week
 * arriving under a strip at rest rebuilds the scene but not the moment, so the lead keeps the exact height rather
 * than dropping back to the interpolated one until the model is asked again, and takes its state from the new scene.
 */
class LeadReadingReplacementTest {
    @get:Rule val compose = createComposeRule()
    private val selected = Instant.parse("2026-11-06T18:00:00Z")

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
        ?.config?.getOrElseNullable(SemanticsProperties.StateDescription) { null }

    @Test fun aNewWeekUnderAnUnchangedMomentKeepsTheExactHeightAndTakesTheNewState() {
        val locale = InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.locales[0]
        val exact = formatHeightValue(1.5, false, locale)
        val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Tide)
        var series by mutableStateOf(tide())
        // Once held, the model answers only when released, so any frame that does not hold its exact height shows.
        var hold: CountDownLatch? = null
        val asked = AtomicInteger()
        val model = ChartModel.Tide { at, _, _ ->
            hold?.await(10, TimeUnit.SECONDS)
            asked.incrementAndGet()
            listOf(TidePoint(at, 1.5))
        }
        compose.setContent {
            Box(Modifier.width(260.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, selected, chartModel = model, showSky = false,
                    controlsVisible = false, inputModifier = { spoken ->
                        Modifier.testTag("leadTestStrip").semantics { stateDescription = spoken }
                    })
            }
        }
        compose.waitUntil(10_000) { lead()?.split(", ")?.getOrNull(1) == exact }
        val rising = lead()!!.split(", ")[0]
        val latch = CountDownLatch(1)
        hold = latch
        val answered = asked.get()
        compose.mainClock.autoAdvance = false
        val frames = try {
            compose.runOnUiThread { series = tide(append = true) }
            (1..10).map { compose.mainClock.advanceTimeByFrame(); lead()?.split(", ")?.take(2) }
        } finally {
            latch.countDown()
            compose.mainClock.autoAdvance = true
        }
        val held = frames.distinct().single()
        assertEquals("The lead left the exact height when a week loaded", exact, held?.get(1))
        assertNotEquals("The lead kept the old week's state word", rising, held?.get(0))
        // The model is asked again for the new scene, and its answer reads the same.
        compose.waitUntil(10_000) { asked.get() > answered }
        compose.waitForIdle()
        assertEquals(held, lead()?.split(", ")?.take(2))
    }

    /** A moment past the loaded samples has no reading, so a week that covers it shows its own until the model answers. */
    @Test fun aWeekThatCoversAMomentWithNoReadingShowsItsOwnValue() {
        val locale = InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.locales[0]
        val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Tide)
        val short = listOf(TidePoint(selected.minusSeconds(7200), 0.6), TidePoint(selected.minusSeconds(3600), 0.8))
        var series by mutableStateOf(PredictionSeries.Tide(short, short.map { TideRatePoint(it.time, 0.2) }, emptyList()))
        var hold: CountDownLatch? = null
        val asked = AtomicInteger()
        val model = ChartModel.Tide { at, _, _ ->
            hold?.await(10, TimeUnit.SECONDS)
            asked.incrementAndGet()
            listOf(TidePoint(at, 1.5))
        }
        compose.setContent {
            Box(Modifier.width(260.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, selected, chartModel = model, showSky = false,
                    controlsVisible = false, inputModifier = { spoken ->
                        Modifier.testTag("leadTestStrip").semantics { stateDescription = spoken }
                    })
            }
        }
        // The worker reads no samples at the uncovered moment, so it never asks the model and nothing on screen shows it
        // has finished. Its read takes well under this; a wait too short could only let a blank carry go unseen.
        compose.waitUntil(10_000) { lead() != null }
        SystemClock.sleep(500)
        compose.waitForIdle()
        assertEquals("The model was asked with no samples at the moment", 0, asked.get())
        val latch = CountDownLatch(1)
        hold = latch
        compose.mainClock.autoAdvance = false
        val frames = try {
            compose.runOnUiThread { series = tide() }
            (1..10).map { compose.mainClock.advanceTimeByFrame(); lead()?.split(", ")?.getOrNull(1) }
        } finally {
            latch.countDown()
            compose.mainClock.autoAdvance = true
        }
        assertEquals("The covering week's value was blanked", listOf(formatHeightValue(1.0, false, locale)), frames.distinct())
    }
}
