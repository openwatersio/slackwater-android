package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.timeline.ChartScene
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Scrubber scenario 36 on the mounted chart, over its live daytime sky, flood fill and speed ramp. Offsets are in dp
 * from the slack instant at 200 seconds per dp; the strip is centred two hours before slack, 36 dp to its left. Each
 * sample is placed from the strip as laid out and judged by where its pixel's centre really falls, so the checks hold
 * at any display size and density, down to one pixel per dp.
 */
class MountedSlackCapsTest {
    @get:Rule val compose = createComposeRule()
    private val slack = Instant.parse("2026-06-01T20:00:00Z")
    private val selected = slack.minusSeconds(7200)
    private val station = StationIdentity(StationId("fixture"), "Fixture", "", 47.3, -122.5, StationKind.Current)
    private val series = PredictionSeries.Current(
        listOf(-1, 0, 1).map { CurrentPoint(slack.plusSeconds(it * 7200L), it * 8.0) },
        listOf(CurrentEvent(slack, 0.0, CurrentEventKind.SLACK)), null, null,
    )
    private var density = 1f
    private var fontScale = 1f

    private fun capture(threshold: Double, nowOffsets: List<Double>, check: (Plot) -> Unit) {
        var now by mutableStateOf(selected)
        compose.setContent {
            density = LocalDensity.current.density
            fontScale = LocalDensity.current.fontScale
            Box(Modifier.width(240.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, now, Modifier.testTag("plot"),
                    thresholdKnots = threshold, controlsVisible = false)
            }
        }
        val scene = ChartScene(series, emptyList(), threshold, true)
        for (nowOffset in nowOffsets) {
            now = slack.plusSeconds((nowOffset * 200).toLong())
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("detailSkyReady")).fetchSemanticsNodes().isNotEmpty() }
            check(Plot(compose.onNodeWithTag("plot").captureToImage().toPixelMap(), scene, nowOffset))
        }
    }

    /** A pixel read near the curve, with where its centre falls: [offset] along the curve and [depth] square to it. */
    private class Sample(val color: Color, val offset: Double, val depth: Double)

    /**
     * Reads the captured strip in the geometry it was laid out in: its width, the vertical fit the strip holds for the
     * scene, and the display's density. Depths are measured square to the curve, positive into the fill, so a sample
     * keeps its place along the curve however steep the curve is.
     */
    private inner class Plot(val pixels: PixelMap, val scene: ChartScene, val nowOffset: Double) {
        private val width = pixels.width / density
        private val scale = scene.fit(selected, width, false)
        // TimelineCanvas lowers the plot by this much at larger font sizes.
        private val extra = (160f * (fontScale - 1)).coerceAtLeast(0f)
        private val lead = Duration.between(selected, slack).seconds / 200.0
        private val pixel = 1.0 / density

        /** The curve at [offset] dp from slack, in dp from the strip's top left. */
        private fun curve(offset: Double): Pair<Double, Double> {
            val value = scene.at(slack.plusMillis((offset * 200_000).roundToLong()))!!
            return width / 2 + lead + offset to scale.y(value).toDouble() + extra
        }

        /** The curve's unit direction at [offset], left to right. Its normal (-y, x) points down, into the fill. */
        private fun direction(offset: Double): Pair<Double, Double> {
            val (ax, ay) = curve(offset - .25)
            val (bx, by) = curve(offset + .25)
            val length = hypot(bx - ax, by - ay)
            return (bx - ax) / length to (by - ay) / length
        }

        /**
         * The pixel nearest [depth] dp square to the curve at [offset]. Of the pixels within a pixel of that point
         * along the curve, the one whose centre is closest to that depth, so at a coarse density the sample stays on
         * its side of the fill's anti-aliased edge.
         */
        private fun sample(offset: Double, depth: Double): Sample {
            val (x, y) = curve(offset)
            val (dx, dy) = direction(offset)
            val (nx, ny) = -dy to dx
            val targetX = ((x + nx * depth) * density).toInt()
            val targetY = ((y + ny * depth) * density).toInt()
            val candidates = (-2..2).flatMap { i -> (-2..2).map { j -> targetX + i to targetY + j } }.map { (px, py) ->
                val rx = (px + .5) * pixel - x
                val ry = (py + .5) * pixel - y
                Triple(px to py, rx * dx + ry * dy, rx * nx + ry * ny)
            }
            val (at, along, square) = candidates.filter { abs(it.second) <= pixel }.minBy { abs(it.third - depth) }
            return Sample(pixels[at.first, at.second], offset + along * dx, square)
        }

        /**
         * The rows the strip draws its reference lines on: the threshold pair when the comfort current is on, or the
         * dashed zero line when it is Off.
         */
        private val lines = (scene.thresholdLines?.let { listOf(it, -it) } ?: listOf(0.0)).map { scale.y(it) + extra }

        /**
         * [depth], or deeper in steps of a dp until the point is 2 dp clear of every reference line, so a line never
         * tints the sky or fill a sample is compared with.
         */
        private fun offLines(offset: Double, depth: Double): Double {
            val (_, y) = curve(offset)
            val (dx, _) = direction(offset)
            var at = depth
            while (lines.any { abs(y + dx * at - it) < 2 }) at += Math.signum(depth)
            return at
        }

        /**
         * The stroke half a dp into the fill beneath it, and the sky and fill beside it: 1 dp clear, or a reference
         * [at] dp clear and off the reference lines.
         */
        fun stroke(offset: Double) = sample(offset, .5)
        fun sky(offset: Double, at: Double = 1.0) = sample(offset, if (at > 1) offLines(offset, -at) else -at).color
        fun fill(offset: Double, at: Double = 1.0) = sample(offset, if (at > 1) offLines(offset, at) else at).color

        /**
         * Whether [offset] is at least [margin] dp from [edge], and at least two and a half pixels from it along the
         * curve. Android 8's renderer feathers a butt end or join across more than a pixel and a half.
         */
        fun clear(offset: Double, edge: Double, margin: Double): Boolean {
            val (dx, _) = direction(offset)
            return abs(offset - edge) >= maxOf(margin, 2.5 * pixel * dx)
        }

        fun future(offset: Double) = offset > nowOffset
        fun describe(sample: Sample) =
            "now=$nowOffset x=${"%.2f".format(sample.offset)} depth=${"%.2f".format(sample.depth)} ${sample.color.hex()} " +
                "at ${pixels.width}x${pixels.height} px, density $density"

        /** A stroke at full strength in the future, or its 35% past fade, which tints the fill toward its ink. */
        fun ink(sample: Sample, expected: Ink): Boolean {
            val color = sample.color
            if (future(sample.offset)) return expected.matches(color)
            val ground = fill(sample.offset, 6.0)
            return !expected.matches(color) && when (expected) {
                Ink.GREEN -> color.green - ground.green > .1f && color.green > color.blue
                Ink.BLUE -> color.blue - ground.blue > .1f && color.blue > color.green
                Ink.YELLOW -> color.red - ground.red > .1f && color.red > color.blue
            }
        }

        /** Nothing is drawn: the sky above the curve and the fill beneath it carry on as they are 6 dp away. */
        fun gap(offset: Double) = close(sky(offset), sky(offset, 6.0)) && close(fill(offset), fill(offset, 6.0))
    }

    private enum class Ink(val matches: (Color) -> Boolean) {
        GREEN({ it.green > .6f && it.red < .7f && it.blue < .55f }),
        BLUE({ it.blue > .85f && it.green > .62f && it.red < .4f }),
        YELLOW({ it.red > .85f && it.green > .4f && it.blue < .6f }),
    }

    private fun close(a: Color, b: Color) = abs(a.red - b.red) < .06f && abs(a.green - b.green) < .06f && abs(a.blue - b.blue) < .06f
    private fun Color.hex() = "#%02x%02x%02x".format((red * 255).roundToInt(), (green * 255).roundToInt(), (blue * 255).roundToInt())

    @Test fun windowCapsBreakOnlyAgainstTheSpeedRampAndGreenJoinsBlueInFutureAndPast() {
        // Future, a window that crosses now, and past.
        capture(4.0, listOf(-72.0, 10.5, 72.0)) { plot ->
            for (side in listOf(-1, 1)) {
                // The window spans ±18 dp, the green stroke ±3 dp, and it joins the blue without a break.
                var offset = .25
                var checked = 0
                while (offset <= 17.5) {
                    val stroke = plot.stroke(side * offset)
                    val at = abs(stroke.offset)
                    val ink = if (at < 3) Ink.GREEN else Ink.BLUE
                    // The now dot's 6 dp halo breaks this steep curve within about 4 dp of now.
                    val clear = plot.clear(at, 0.0, .25) && plot.clear(at, 3.0, .25) && plot.clear(at, 18.0, .5)
                    if (clear && abs(stroke.offset - plot.nowOffset) > 4.5) {
                        assertTrue("Expected $ink at ${plot.describe(stroke)}", plot.ink(stroke, ink))
                        checked++
                    }
                    offset += .25
                }
                assertTrue("Too few stroke samples ($checked) at now=${plot.nowOffset}", checked >= 12)
                // The colour samples keep clear of the join, so check the join itself carries ink, whatever its mix.
                val seam = side * 3.0
                assertTrue("Green breaks from blue at ${plot.describe(plot.stroke(seam))}", !plot.gap(seam))
                for (gap in listOf(19.0, 19.4)) {
                    val at = side * gap
                    assertTrue("Cap is not clear at ${plot.describe(plot.stroke(at))}", plot.gap(at))
                }
                val ramp = plot.stroke(side * 22.0)
                assertTrue("Missing speed ramp at ${plot.describe(ramp)}", plot.ink(ramp, Ink.YELLOW))
            }
        }
    }

    @Test fun withComfortCurrentOffTheGreenStrokeBreaksFromTheCurveOnBothSides() {
        capture(0.0, listOf(-72.0, 72.0)) { plot ->
            for (side in listOf(-1, 1)) {
                var checked = 0
                for (offset in (1..11).map { it * .25 }) {
                    val stroke = plot.stroke(side * offset)
                    val at = abs(stroke.offset)
                    if (plot.clear(at, 0.0, .25) && plot.clear(at, 3.0, .25)) {
                        assertTrue("Expected green at ${plot.describe(stroke)}", plot.ink(stroke, Ink.GREEN))
                        checked++
                    }
                }
                // At one pixel per dp only a column or two of the 6 dp stroke is clear of both its joins.
                assertTrue("No green sample clear of the stroke's joins at now=${plot.nowOffset}", checked >= 1)
                for (gap in listOf(4.0, 4.4)) {
                    val at = side * gap
                    assertTrue("Cap is not clear at ${plot.describe(plot.stroke(at))}", plot.gap(at))
                }
                val curve = plot.stroke(side * 7.0)
                assertTrue("Missing curve at ${plot.describe(curve)}", plot.ink(curve, Ink.YELLOW))
            }
        }
    }
}
