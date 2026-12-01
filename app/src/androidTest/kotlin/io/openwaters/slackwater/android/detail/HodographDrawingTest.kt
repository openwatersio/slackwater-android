package io.openwaters.slackwater.android.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.timeline.ChartScene
import io.openwaters.slackwater.android.core.timeline.Hodograph
import io.openwaters.slackwater.android.core.timeline.HodographPoint
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test

/**
 * The hodograph on the mounted detail chart (current charts §10). Every sample point comes from the drawing's own
 * geometry and the laid-out size, so it holds at any density and width CI runs.
 */
class HodographDrawingTest {
    @get:Rule val compose = createComposeRule()
    private val origin = Instant.parse("2026-11-06T00:00:00Z")
    private val period = Hodograph.CYCLE.seconds.toDouble()
    private val threshold = 1.2
    // Half a cycle in, the vector points due west, so the selected vector lies along the west axis.
    private val selected = origin.plusSeconds((period * 3.5).roundToLong())
    private var density = 1f
    private var fontScale = 1f

    /** An ellipse 1.6 kn east–west and 1.0 kn north–south, so the path dips inside the 1.2 kn circle and out again. */
    private val series = PredictionSeries.Current((0..72 * 60).map { minute ->
        val phase = 2 * PI * minute * 60 / period
        val east = 1.6 * cos(phase)
        val north = 1.0 * sin(phase)
        CurrentPoint(origin.plusSeconds(minute * 60L), east, hypot(east, north), (Math.toDegrees(atan2(east, north)) + 360) % 360)
    }, emptyList(), 90.0, 270.0, hasCrossAxis = true, rotary = true)

    private fun PixelMap.at(x: Float, y: Float): Color =
        this[(x * density).roundToInt().coerceIn(0, width - 1), (y * density).roundToInt().coerceIn(0, height - 1)]

    @Test fun theHodographDrawsItsCircleItsPathAndTheSelectedVector() {
        val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Current, timezone = "UTC")
        compose.setContent {
            density = LocalDensity.current.density
            fontScale = LocalDensity.current.fontScale
            Box(Modifier.width(320.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, selected, thresholdKnots = threshold,
                    showSky = false, controlsVisible = false, hodograph = true)
            }
        }
        val node = compose.onNodeWithTag("detailHodograph")
        val pixels = node.captureToImage().toPixelMap()
        val hodograph = Hodograph.of(ChartScene(series, emptyList(), threshold, false), selected, ZoneOffset.UTC, threshold,
            SpeedUnitKind.KNOTS)!!
        val extra = (160f * (fontScale - 1)).coerceAtLeast(0f)
        val g = HodographGeometry(pixels.width / density, HodographGeometry.TOP + extra, HodographGeometry.BOTTOM + extra,
            hodograph.extentKnots)
        fun describe(c: Color) = "%.2f/%.2f/%.2f".format(c.red, c.green, c.blue)

        // The selected instant's tip, a white disc.
        val tip = pixels.at(g.x(hodograph.selected.east), g.y(hodograph.selected.north))
        assertTrue("Expected white at the selected tip, got ${describe(tip)}", tip.red > .85f && tip.green > .85f && tip.blue > .85f)

        // The threshold circle, in the window blue, where it runs clear of the path and the axes: 70° from east,
        // where the ellipse lies inside it.
        val angle = Math.toRadians(70.0)
        val ring = pixels.at(g.x(threshold * cos(angle)), g.y(threshold * sin(angle)))
        assertTrue("Expected the window blue on the circle, got ${describe(ring)}", ring.blue > ring.red + .3f)

        // The path ahead of now, clear of hour marks, stops and the tip: blue inside the circle, warm outside it.
        fun clear(p: HodographPoint) = p.at > selected.plusSeconds(1800) &&
            hodograph.hours.none { Duration.between(it.at, p.at).abs() < Duration.ofMinutes(20) } &&
            hodograph.stops.none { Duration.between(it.point.at, p.at).abs() < Duration.ofMinutes(20) } &&
            abs(p.north) > 0.15 && abs(p.east) > 0.15
        val inside = hodograph.path.first { clear(it) && it.speed < threshold - 0.15 }
        val outside = hodograph.path.first { clear(it) && it.speed > threshold + 0.2 }
        val blue = pixels.at(g.x(inside.east), g.y(inside.north))
        assertTrue("Expected blue on the path inside the circle at ${inside.at}, got ${describe(blue)}", blue.blue > blue.red + .3f)
        val warm = pixels.at(g.x(outside.east), g.y(outside.north))
        assertTrue("Expected the ramp's yellow on the path outside the circle at ${outside.at}, got ${describe(warm)}",
            warm.red > warm.blue + .25f && warm.green > .5f)

        // TalkBack reads the selected vector, its direction and then its speed, over the hodograph as over the strip.
        compose.onNode(hasContentDescription("W, 1.6, knots", substring = true)).assertExists()
    }

    @Test fun aTapOnThePathPicksItsInstantAndATapAwayFromItPicksNothing() {
        val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Current, timezone = "UTC")
        val taps = mutableListOf<Instant?>()
        compose.setContent {
            density = LocalDensity.current.density
            fontScale = LocalDensity.current.fontScale
            Box(Modifier.width(320.dp)) {
                TimelineCanvas(station, series, emptyList(), selected, selected, thresholdKnots = threshold,
                    showSky = false, controlsVisible = false, hodograph = true, hodographInput = { _, hit ->
                        Modifier.pointerInput(Unit) { detectTapGestures { taps += hit(it) } }
                    })
            }
        }
        val node = compose.onNodeWithTag("detailHodograph")
        val widthDp = node.fetchSemanticsNode().size.width / density
        val hodograph = Hodograph.of(ChartScene(series, emptyList(), threshold, false), selected, ZoneOffset.UTC, threshold,
            SpeedUnitKind.KNOTS)!!
        val extra = (160f * (fontScale - 1)).coerceAtLeast(0f)
        val g = HodographGeometry(widthDp, HodographGeometry.TOP + extra, HodographGeometry.BOTTOM + extra, hodograph.extentKnots)
        // Three hours ahead the water runs north-east of the origin, well clear of the selected vector and the cycle's ends.
        val target = hodograph.path.first { it.at >= selected.plus(Duration.ofHours(3)) }
        node.performTouchInput { click(Offset(g.x(target.east) * density, g.y(target.north) * density)) }
        // The far corner of the chart box, beyond the outer ring, holds no water.
        node.performTouchInput { click(Offset(4 * density, (HodographGeometry.TOP + extra + 4) * density)) }
        compose.waitForIdle()
        assertEquals(2, taps.size)
        assertTrue("Expected the tap to pick ${target.at}, got ${taps[0]}",
            Duration.between(target.at, taps[0]).abs() <= Duration.ofMinutes(3))
        assertNull("Expected nothing away from the path", taps[1])
    }
}
