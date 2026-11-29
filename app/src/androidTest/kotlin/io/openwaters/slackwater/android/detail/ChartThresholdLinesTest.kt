package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import java.time.Instant
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Scrubber §17 scenario 23 at slackwater-ios e8e3c13: the threshold pair on the mounted detail strip. */
class ChartThresholdLinesTest {
    @get:Rule val compose = createComposeRule()
    private val selected = Instant.parse("2026-11-06T18:00:00Z")
    private var density = 1f

    // A steady 1 kn flood keeps the curve high in the plot. Below zero the plot is bare canvas, and above it the
    // flood fill lies beneath the curve.
    private val series = PredictionSeries.Current(
        (-30..30).map { CurrentPoint(selected.plusSeconds(it * 3600L), 1.0) }, emptyList(), 90.0, 270.0,
    )

    private fun capture(): PixelMap = compose.onNodeWithTag("thresholdPlot").captureToImage().toPixelMap()

    // The plot's columns from 20 to 80 dp, clear of the riding and now dots at the centre. The strip is 413 dp tall
    // without a reach row, and any text-scale growth sits above the plot.
    private fun PixelMap.row(y: Double): List<Color> {
        val py = (height - (413 - y) * density).roundToInt().coerceIn(0, height - 1)
        return (20..80).map { this[(it * density).roundToInt(), py] }
    }

    private fun List<Color>.blue() = map { it.blue }.average()

    // Pixel rows from 2 dp either side of [y], wide enough for a 1 dp stroke at any density.
    private fun band(y: Double) = (-4..4).map { y + it / 2.0 }

    /**
     * A 75% graph-blue line within the band at plot y [y]: on bare canvas a row that is blue throughout, and over the
     * flood fill a row clearly bluer than the fill 4 dp either side of it.
     */
    private fun PixelMap.lineAt(y: Double) = band(y).any { at ->
        val row = row(at)
        row.all { it.blue > .6f && it.red < .3f } &&
            (row.blue() - row(y - 4).blue() > .15 && row.blue() - row(y + 4).blue() > .15)
    }

    /** Whether any row of the bare lower half, from just below zero to the plot floor, holds a blue line. */
    private fun PixelMap.lowerLine() = (250..317).any { y -> row(y.toDouble()).all { it.blue > .6f && it.red < .3f } }

    /** The dashed zero line: foam at 35%, so some of its dashes are much lighter than the canvas. */
    private fun PixelMap.zeroLine() = band(245.0).any { y -> row(y).any { it.red > .25f && it.blue < .6f } }

    /** The plot y of the 1 kn curve: the reddest row of the upper half, since the curve is the only warm ink there. */
    private fun PixelMap.curveY() = (173..240).maxBy { y -> row(y.toDouble()).map { it.red }.average() }

    /** The plot y of [speed] at a fitted half-span of [half], as `ChartScale.y` places it. */
    private fun y(speed: Double, half: Double) = 245 - 72 * speed / half

    @Test fun thePairFollowsTheThresholdBothWaysAndTheZeroLineReturnsWhenItIsOff() {
        val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Current)
        var threshold by mutableDoubleStateOf(0.5)
        compose.setContent {
            density = LocalDensity.current.density
            Box(Modifier.width(260.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, selected, Modifier.testTag("thresholdPlot"),
                    thresholdKnots = threshold, showSky = false, controlsVisible = false)
            }
        }
        var pixels = capture()
        for (speed in listOf(0.5, -0.5)) assertTrue("Expected a line at $speed kn", pixels.lineAt(y(speed, 1.05)))
        assertFalse("Expected no zero line with the pair", pixels.zeroLine())

        // While the scale glides out to a raised threshold, the lower line rides the plot floor rather than vanishing.
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { threshold = 2.0 }
        compose.mainClock.advanceTimeBy(64)
        assertTrue("Expected the lower line during the glide", capture().lowerLine())
        compose.mainClock.autoAdvance = true

        // Above the day's peak the fit widens to hold the pair, which lands inside the plot.
        pixels = capture()
        for (speed in listOf(2.0, -2.0)) assertTrue("Expected a line at $speed kn", pixels.lineAt(y(speed, 2.1)))
        assertFalse("Expected the old line gone", pixels.lineAt(y(-0.5, 2.1)))
        assertFalse("Expected no zero line with the pair", pixels.zeroLine())

        // Lowering the threshold refits even though the held scale would still hold the new fit.
        compose.runOnIdle { threshold = 1.5 }
        pixels = capture()
        for (speed in listOf(1.5, -1.5)) assertTrue("Expected a line at $speed kn", pixels.lineAt(y(speed, 1.575)))
        assertFalse("Expected the old line gone", pixels.lineAt(y(-2.0, 1.575)))

        // Off returns the dashed zero line and the curve's own fit, which the held rule alone would keep wider.
        compose.runOnIdle { threshold = 0.0 }
        pixels = capture()
        assertTrue("Expected the dashed zero line with the threshold off", pixels.zeroLine())
        assertFalse("Expected no pair with the threshold off", pixels.lowerLine())
        assertEquals("Expected the curve at the 1.05 kn fit", y(1.0, 1.05), pixels.curveY().toDouble(), 3.0)
        assertTrue(abs(pixels.curveY() - y(1.0, 1.575)) > 6)
    }
}
