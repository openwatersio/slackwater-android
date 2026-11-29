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
import java.time.Instant
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Scrubber scenario 36 on the mounted chart, over its live daytime sky, flood fill and speed ramp. Offsets are in dp
 * from the slack instant at 200 seconds per dp; the strip is centred two hours before slack, 36 dp to its left.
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

    private fun capture(threshold: Double, nowOffsets: List<Double>, check: (Plot, Double) -> Unit) {
        var now by mutableStateOf(selected)
        compose.setContent {
            density = LocalDensity.current.density
            Box(Modifier.width(240.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, now, Modifier.testTag("plot"),
                    thresholdKnots = threshold, controlsVisible = false)
            }
        }
        for (nowOffset in nowOffsets) {
            now = slack.plusSeconds((nowOffset * 200).toLong())
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("detailSkyReady")).fetchSemanticsNodes().isNotEmpty() }
            check(Plot(compose.onNodeWithTag("plot").captureToImage().toPixelMap(), nowOffset), nowOffset)
        }
    }

    private inner class Plot(val pixels: PixelMap, val nowOffset: Double) {
        private fun x(offset: Double) = (pixels.width / 2f + (36 + offset) * density).toInt()
        // The fit puts the 8 kn sample two hours out 72 dp above zero, with 5% headroom.
        private fun y(offset: Double, below: Double) =
            pixels.height - (168 * density).roundToInt() - ((offset * 72 / (36 * 1.05) - below) * density).roundToInt()

        /** The stroke's own pixel, half a dp into the fill beneath it, and the sky and fill 6 dp clear of it. */
        fun stroke(offset: Double) = pixels[x(offset), y(offset, 0.5)]
        fun sky(offset: Double, at: Double = 1.0) = pixels[x(offset), y(offset, -at)]
        fun fill(offset: Double, at: Double = 1.0) = pixels[x(offset), y(offset, at)]

        fun future(offset: Double) = offset > nowOffset
        fun describe(offset: Double, color: Color) = "now=$nowOffset x=$offset ${color.hex()}"

        /** A stroke at full strength in the future, or its 35% past fade, which tints the fill toward its ink. */
        fun ink(offset: Double, expected: Ink): Boolean {
            val color = stroke(offset)
            if (future(offset)) return expected.matches(color)
            val ground = fill(offset, 6.0)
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
        capture(4.0, listOf(-72.0, 10.5, 72.0)) { plot, _ ->
            for (side in listOf(-1, 1)) {
                // The window spans ±18 dp, the green stroke ±3 dp, and it joins the blue without a break.
                var offset = .25
                while (offset <= 17.5) {
                    val at = side * offset
                    val ink = if (offset < 3) Ink.GREEN else Ink.BLUE
                    // The now dot's 6 dp halo breaks this steep curve within about 4 dp of now.
                    if (offset !in 2.75..3.25 && abs(at - plot.nowOffset) > 4.5) assertTrue("Expected $ink at ${plot.describe(at, plot.stroke(at))}", plot.ink(at, ink))
                    offset += .25
                }
                for (gap in listOf(19.0, 19.4)) {
                    val at = side * gap
                    assertTrue("Cap is not clear at ${plot.describe(at, plot.stroke(at))}", plot.gap(at))
                }
                val ramp = side * 22.0
                assertTrue("Missing speed ramp at ${plot.describe(ramp, plot.stroke(ramp))}", plot.ink(ramp, Ink.YELLOW))
            }
        }
    }

    @Test fun withComfortCurrentOffTheGreenStrokeBreaksFromTheCurveOnBothSides() {
        capture(0.0, listOf(-72.0, 72.0)) { plot, _ ->
            for (side in listOf(-1, 1)) {
                for (offset in listOf(.5, 1.5, 2.5)) {
                    val at = side * offset
                    assertTrue("Expected green at ${plot.describe(at, plot.stroke(at))}", plot.ink(at, Ink.GREEN))
                }
                for (gap in listOf(4.0, 4.4)) {
                    val at = side * gap
                    assertTrue("Cap is not clear at ${plot.describe(at, plot.stroke(at))}", plot.gap(at))
                }
                val curve = side * 7.0
                assertTrue("Missing curve at ${plot.describe(curve, plot.stroke(curve))}", plot.ink(curve, Ink.YELLOW))
            }
        }
    }
}
