package io.openwaters.slackwater.android.detail

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.TideRatePoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationKind
import io.openwaters.slackwater.android.core.timeline.SkyBody
import io.openwaters.slackwater.android.core.timeline.SkyFrame
import java.time.Instant
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The strip runs to the page's edges and its sky starts at the top of the page (scrubber §1). */
class ChartBleedTest {
    @get:Rule val compose = createComposeRule()
    // 20:00 UTC is just past Friday Harbor's midday, so the sky's top is a day blue.
    private val now = Instant.parse("2026-06-01T20:00:00Z")
    private val noon = SkyFrame(
        sun = SkyBody(x = 0.5, altitude = 30.0), moon = SkyBody(x = 0.25, altitude = 30.0),
        phase = 0.5, limbDegrees = 0.0, obscuration = 0.0, umbra = 0.0, wash = 0.0, stars = emptyList(),
    )

    private fun isDayBlue(color: Int) = Color.blue(color) > 100 && Color.blue(color) > Color.red(color) + 60

    @Test fun theSkyGradientStartsAtThePageTopAndStopsAtTheStripFloor() {
        val rise = 80f
        val floor = 413f
        val bitmap = Bitmap.createBitmap(240, (rise + floor + 40).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { translate(0f, rise) }
        ChartDrawing(canvas, 240f, now, now).sky(noon, 186f, 0.0, 0f, 0f, bodies = false, rise = rise, floor = floor)
        val pageTop = bitmap.getPixel(40, 1)
        val stripTop = bitmap.getPixel(40, rise.toInt() + 1)
        assertTrue("page top ${Integer.toHexString(pageTop)}", isDayBlue(pageTop))
        // One gradient spans the header and the strip, so the strip's top is already lighter than the page's.
        assertTrue(Color.green(stripTop) > Color.green(pageTop) + 10)
        assertEquals("nothing is painted below the floor", 0, Color.alpha(bitmap.getPixel(40, (rise + floor + 20).toInt())))
        bitmap.recycle()
    }

    @Test fun aMountedStripCrossesThePagePaddingAndPaintsTheSkyBehindTheHeader() {
        val fridayHarbor = StationIdentity(StationId("noaa/9449880"), "Friday Harbor", "", 48.5453, -123.0125, StationKind.Tide)
        val points = (-6..6).map { TidePoint(now.plusSeconds(it * 3600L), 1.0 + it * 0.05) }
        val series = PredictionSeries.Tide(points, points.map { TideRatePoint(it.time, 0.05) }, emptyList())
        val taps = mutableListOf<Offset>()
        compose.setContent {
            Column(Modifier.testTag("page").width(260.dp).padding(16.dp)) {
                Box(Modifier.testTag("header").height(60.dp)) { Text("Friday Harbor", color = androidx.compose.ui.graphics.Color.White) }
                TimelineCanvas(fridayHarbor, series, emptyList(), now, now, Modifier.testTag("plot"),
                    controlsVisible = false, bleed = 16.dp, pageTop = 16.dp,
                    inputModifier = { Modifier.pointerInput(Unit) { detectTapGestures { taps += it } } })
            }
        }
        // The strip takes touches in the padding it crosses, out to both edges of the page.
        compose.onNodeWithTag("page").performTouchInput { click(Offset(3f, 200.dp.toPx())) }
        compose.onNodeWithTag("page").performTouchInput { click(Offset(width - 3f, 200.dp.toPx())) }
        compose.runOnIdle {
            assertEquals(2, taps.size)
            assertEquals(3f, taps[0].x, 1f)
            assertEquals(with(compose.density) { 260.dp.toPx() } - 3f, taps[1].x, 1f)
        }
        compose.onNodeWithTag("plot").assertWidthIsEqualTo(260.dp)
        assertEquals(0.dp, compose.onNodeWithTag("plot").getUnclippedBoundsInRoot().left)
        // Building the sky scene searches for eclipses, which a cold emulator can take most of a minute to do.
        compose.waitUntil(60_000) {
            val corner = compose.onNodeWithTag("page").captureToImage().toPixelMap()[4, 4]
            corner.blue > 0.4f && corner.blue > corner.red + 0.25f
        }
        // The header draws over the sky: its white title is still on the page.
        val header = compose.onNodeWithTag("header").captureToImage().toPixelMap()
        assertTrue((0 until header.width).any { x -> (0 until header.height).any { y ->
            val pixel = header[x, y]
            pixel.red > 0.9f && pixel.green > 0.9f && pixel.blue > 0.9f
        } })
    }

    /**
     * A side safe area, such as a camera cutout in landscape: the strip paints on under it to the screen's edge, while
     * its box, and so its centre line, touch area and controls, stay on the page's content. The page pads the inset
     * inside its vertical scroll, which clips content 30 dp past its own width; 60 dp is past that allowance.
     */
    @Test fun theStripPaintsUnderASideInsetWhileItsCentreStaysOnTheContent() {
        val fridayHarbor = StationIdentity(StationId("noaa/9449880"), "Friday Harbor", "", 48.5453, -123.0125, StationKind.Tide)
        val points = (-6..6).map { TidePoint(now.plusSeconds(it * 3600L), 1.0 + it * 0.05) }
        val series = PredictionSeries.Tide(points, points.map { TideRatePoint(it.time, 0.05) }, emptyList())
        var layout by mutableStateOf(LayoutDirection.Ltr)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides layout) {
                Column(Modifier.testTag("page").width(300.dp).height(500.dp).verticalScroll(rememberScrollState())
                    .padding(start = 60.dp).padding(16.dp)) {
                    TimelineCanvas(fridayHarbor, series, emptyList(), now, now, Modifier.testTag("plot"),
                        controlsVisible = false, showSky = false, bleed = 16.dp, paintStart = 60.dp)
                }
            }
        }
        for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { layout = direction }
            compose.waitForIdle()
            val plot = compose.onNodeWithTag("plot").getUnclippedBoundsInRoot()
            // The content runs 76 dp to 284 dp from the start side; its centre, 180 dp, is the strip's.
            val centre = (plot.left + plot.right).value / 2
            assertEquals("$direction centre", if (direction == LayoutDirection.Ltr) 180f else 120f, centre, 0.5f)
            val page = compose.onNodeWithTag("page").captureToImage().toPixelMap()
            val y = with(compose.density) { 200.dp.toPx() }.toInt()
            val edge = with(compose.density) { 3.dp.toPx() }.toInt()
            val start = if (direction == LayoutDirection.Ltr) edge else page.width - 1 - edge
            val end = page.width - 1 - start
            // The sky's gradient runs top to bottom only, so the strip's paint is one colour across a row. The end
            // edge is inside the strip's own box; below the strip the window's background shows instead.
            fun same(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color) =
                abs(a.red - b.red) < 0.03f && abs(a.green - b.green) < 0.03f && abs(a.blue - b.blue) < 0.03f
            val painted = page[end, y]
            val below = with(compose.density) { 490.dp.toPx() }.toInt()
            assertTrue("$direction the end edge is paint, not background", !same(page[start, below], painted))
            assertTrue("$direction painted under the start inset", same(page[start, y], painted))
        }
    }

    /** The plot draws in a buffer of its own, and that buffer still holds the water's fill under a side inset. */
    @Test fun theWaterFillRunsUnderASideInset() {
        val narrows = StationIdentity(StationId("test"), "Test", "", 48.5, -123.0, StationKind.Current)
        val series = PredictionSeries.Current((-30..30).map { CurrentPoint(now.plusSeconds(it * 3600L), 1.0) },
            emptyList(), 90.0, 270.0)
        compose.setContent {
            Column(Modifier.testTag("page").width(300.dp).height(500.dp).padding(start = 60.dp).padding(16.dp)) {
                TimelineCanvas(narrows, series, emptyList(), now, now, Modifier.testTag("plot"),
                    controlsVisible = false, showSky = false, bleed = 16.dp, paintStart = 60.dp)
            }
        }
        compose.waitForIdle()
        val page = compose.onNodeWithTag("page").captureToImage().toPixelMap()
        // The 1 kn curve sits at plot y 176, and the flood fill's gradient below it is one colour across a row. The
        // strip's top is at the page's 16 dp padding.
        val y = with(compose.density) { (16 + 190).dp.toPx() }.toInt()
        val inset = page[with(compose.density) { 3.dp.toPx() }.toInt(), y]
        val content = page[with(compose.density) { 100.dp.toPx() }.toInt(), y]
        val sky = page[with(compose.density) { 3.dp.toPx() }.toInt(), with(compose.density) { (16 + 170).dp.toPx() }.toInt()]
        assertTrue("the fill differs from the sky above the curve", abs(content.blue - sky.blue) > 0.1f)
        assertEquals("the fill under the inset", content.blue, inset.blue, 0.03f)
        assertEquals("the fill under the inset", content.green, inset.green, 0.03f)
    }
}
