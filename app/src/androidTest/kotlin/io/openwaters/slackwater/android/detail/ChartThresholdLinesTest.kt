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
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Scrubber §17 scenario 23 at slackwater-ios 8ae73ec: the threshold pair on the mounted detail strip. */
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

    /**
     * The pixel row, fractional, of plot y [y]. The strip is [STRIP_DP] tall without a reach row and any text-scale
     * growth sits above the plot, so the plot keeps its place from the strip's bottom edge.
     */
    private fun PixelMap.py(y: Double) = height - (STRIP_DP - y) * density

    private fun PixelMap.rowAt(y: Double) = floor(py(y)).toInt().coerceIn(0, height - 1)

    /**
     * Every pixel column from 8% to 31% of the strip's width: the left side of the plot, clear of the riding and now
     * dots at the centre.
     */
    private val PixelMap.columns get() = (width * 0.08).roundToInt()..(width * 0.31).roundToInt()

    /**
     * The pixel rows a 1 dp stroke centred within half a pixel of plot y [y] touches. At density 1 a stroke on a
     * whole dp straddles two rows and inks neither fully, so a stroke is read from the ink it leaves across all of
     * them rather than from any one row.
     */
    private fun PixelMap.footprint(y: Double): IntRange {
        val centre = py(y)
        return floor(centre - density / 2 - 0.5).toInt().coerceAtLeast(0)..
            (ceil(centre + density / 2 + 0.5).toInt() - 1).coerceAtMost(height - 1)
    }

    /** What lies under a stroke at plot y [y] in column [x]: the mean of the rows 4 dp either side of it. */
    private fun PixelMap.under(x: Int, y: Double, channel: (Color) -> Float) =
        (channel(this[x, rowAt(y - 4)]) + channel(this[x, rowAt(y + 4)])) / 2

    /**
     * How many pixel rows' worth of the pair's graph blue at [PAIR_OPACITY] column [x] holds around plot y [y], over
     * whatever lies beneath. A dot's whole 1 dp stroke is [density] rows.
     */
    private fun PixelMap.blueInk(x: Int, y: Double): Double {
        val base = under(x, y) { it.blue }
        return footprint(y).sumOf { (this[x, it].blue - base).toDouble() } / (PAIR_OPACITY * (GRAPH_BLUE - base))
    }

    /**
     * A dotted blue line centred on plot y [y], with no warm ink (the curve) in its rows: its 1 dp dots every 4 dp
     * leave blue ink averaging at least a quarter of a whole stroke across the columns, and gaps in at least a sixth
     * of them.
     */
    private fun PixelMap.strokeAt(y: Double): Boolean {
        if (!columns.all { x -> footprint(y).all { this[x, it].red < .3f } }) return false
        val ink = columns.map { blueInk(it, y) }
        return ink.average() >= 0.25 * density && ink.count { it < 0.2 * density } >= ink.size / 6
    }

    /** Plot ys from 2 dp either side of [y], a pixel row apart, so a stroke a little off its mark is still found. */
    private fun band(y: Double): List<Double> {
        val rows = ceil(2 * density).toInt()
        return (-rows..rows).map { y + it / density }
    }

    private fun PixelMap.lineAt(y: Double) = band(y).any { strokeAt(it) }

    /** Whether any row of the bare lower half, from just below zero to the plot floor, holds a blue line. */
    private fun PixelMap.lowerLine() = (0..(67 * density).toInt()).any { strokeAt(250.0 + it / density) }

    /**
     * The dashed zero line: foam at 35% in 1 dp dashes. Some column of it holds most of a whole dash's light ink, and
     * that ink is grey rather than the pair's blue.
     */
    private fun PixelMap.zeroLine() = band(ZERO_Y).any { y ->
        (columns.first..columns.last).any { x ->
            val red = footprint(y).sumOf { (this[x, it].red - under(x, y) { c -> c.red }).toDouble() }
            val blue = footprint(y).sumOf { (this[x, it].blue - under(x, y) { c -> c.blue }).toDouble() }
            red >= 0.6 * 0.35 * (1 - under(x, y) { it.red }) * density && blue <= 1.5 * red
        }
    }

    /**
     * The plot y of the 1 kn curve above the threshold: the reddest pixel row of the upper half, since the curve is
     * its only warm ink.
     */
    private fun PixelMap.curveY(): Double {
        val row = (rowAt(173.0)..rowAt(240.0)).maxBy { r -> columns.map { this[it, r].red }.average() }
        return STRIP_DP - (height - row - 0.5) / density
    }

    /**
     * The plot y of the 1 kn curve below the threshold, where the whole day is one slack window and the curve draws in
     * opaque graph blue 3.5 dp wide: the middle of the upper half's rows that hold it across the strip's right side,
     * which is ahead of now and so at full opacity. The pair's dotted blue and the fill's gradient stay under its mean
     * blue there.
     */
    private fun PixelMap.windowCurveY(): Double {
        val right = (width * 0.69).roundToInt()..(width * 0.92).roundToInt()
        val rows = (rowAt(173.0)..rowAt(240.0)).filter { r -> right.map { this[it, r].blue }.average() > .9 }
        assertTrue("Expected the window curve's opaque blue in the upper half", rows.isNotEmpty())
        return STRIP_DP - (height - rows.average() - 0.5) / density
    }

    /**
     * Where the strongest blue line clear of the curve's warm ink lies and how much of a stroke its columns hold on
     * average, for a failure message.
     */
    private fun PixelMap.strongest(): String {
        val (y, ink) = (0..(144 * density).toInt()).map { 173.0 + it / density }
            .filter { y -> columns.all { x -> footprint(y).all { this[x, it].red < .3f } } }
            .map { y -> y to columns.map { blueInk(it, y) }.average() }.maxByOrNull { it.second } ?: (Double.NaN to 0.0)
        return "strongest blue line at plot y %.1f with %.2f of %.2f rows on average, %dx%d px"
            .format(y, ink, density, width, height)
    }

    /** The plot y of [speed] at a fitted half-span of [half], as the strip places it. */
    private fun y(speed: Double, half: Double) = ChartScale(0f, half.toFloat()).y(speed).toDouble()

    /** The mean red, green and blue, and the least blue, of each pixel row within 5 dp of plot y [y]. */
    private fun PixelMap.rowsNear(y: Double) = (rowAt(y - 5)..rowAt(y + 5)).joinToString(" ") { r ->
        val row = columns.map { this[it, r] }
        "%d:%.2f/%.2f/%.2f/%.2f".format(r, row.map { it.red }.average(), row.map { it.green }.average(),
            row.map { it.blue }.average(), row.minOf { it.blue })
    }

    private fun PixelMap.assertLine(speed: Double, half: Double) = assertTrue(
        "Expected a line at $speed kn, at plot y ${y(speed, half)} (row %.1f); ${strongest()}; rows ${rowsNear(y(speed, half))}"
            .format(py(y(speed, half))),
        lineAt(y(speed, half)),
    )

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
        for (speed in listOf(0.5, -0.5)) pixels.assertLine(speed, 1.05)
        assertFalse("Expected no zero line with the pair", pixels.zeroLine())

        // While the scale glides out to a raised threshold, the lower line rides the plot floor rather than vanishing.
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { threshold = 2.0 }
        compose.mainClock.advanceTimeBy(64)
        capture().let { assertTrue("Expected the lower line during the glide; ${it.strongest()}", it.lowerLine()) }
        compose.mainClock.autoAdvance = true

        // Above the day's peak the fit widens to hold the pair, which lands inside the plot.
        pixels = capture()
        for (speed in listOf(2.0, -2.0)) pixels.assertLine(speed, 2.1)
        assertFalse("Expected the old line gone", pixels.lineAt(y(-0.5, 2.1)))
        assertFalse("Expected no zero line with the pair", pixels.zeroLine())

        // Lowering the threshold refits even though the held scale would still hold the new fit.
        compose.runOnIdle { threshold = 1.5 }
        pixels = capture()
        for (speed in listOf(1.5, -1.5)) pixels.assertLine(speed, 1.575)
        assertFalse("Expected the old line gone", pixels.lineAt(y(-2.0, 1.575)))
        // The settled 2.0 and 1.5 kn pairs land on the same rows, so the curve shows which fit is in force.
        assertEquals("Expected the curve at the 1.575 kn fit", y(1.0, 1.575), pixels.windowCurveY(), 3.0)

        // Off returns the dashed zero line and the curve's own fit, which the held rule alone would keep wider.
        compose.runOnIdle { threshold = 0.0 }
        pixels = capture()
        assertTrue("Expected the dashed zero line with the threshold off", pixels.zeroLine())
        assertFalse("Expected no pair with the threshold off", pixels.lowerLine())
        assertEquals("Expected the curve at the 1.05 kn fit", y(1.0, 1.05), pixels.curveY(), 3.0)
        assertTrue(abs(pixels.curveY() - y(1.0, 1.575)) > 6)
    }

    // Scrubber §12.3: a rotary station's curve is a projection of water that may never cross the axis, so it keeps the
    // dashed zero line with the threshold on and draws no pair; the hodograph carries the threshold as a circle.
    @Test fun aRotaryStationKeepsTheZeroLineAndDrawsNoPair() {
        val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Current)
        compose.setContent {
            density = LocalDensity.current.density
            Box(Modifier.width(260.dp)) {
                TimelineCanvas(station, series.copy(rotary = true), emptyList(), selected, selected,
                    Modifier.testTag("thresholdPlot"), thresholdKnots = 0.5, showSky = false, controlsVisible = false)
            }
        }
        val pixels = capture()
        assertTrue("Expected the dashed zero line at a rotary station", pixels.zeroLine())
        assertFalse("Expected no pair at a rotary station", pixels.lineAt(y(-0.5, 1.05)))
        assertFalse("Expected no pair at a rotary station", pixels.lowerLine())
    }

    private companion object {
        /** `TimelineCanvas`'s strip height without a reach row or text-scale growth. */
        const val STRIP_DP = 413.0

        /** Where `ChartScale` puts zero with the pair centred on it. */
        val ZERO_Y = ChartScale(0f, 1f).y(0.0).toDouble()

        /** The blue channel of the graph blue the pair is drawn in. */
        const val GRAPH_BLUE = 0xf8 / 255.0
    }
}
