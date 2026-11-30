package io.openwaters.slackwater.android.detail

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.graphics.ColorUtils
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import io.openwaters.slackwater.android.core.timeline.ChartScene
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Scrubber §12.6 at slackwater-ios 8ae73ec: the fog takes the drawing back toward the canvas over the last six hours
 * before the end, reaching 85% at it, and leaves the strip before that untouched.
 */
class ChartFogTest {
    private val selected = Instant.parse("2026-06-01T12:00:00Z")
    private val sky = Color.rgb(87, 71, 105)

    /**
     * With [offscreen], the plot draws into a transparent buffer of its own that is then composited over the sky, as
     * the detail strip's offscreen graphics layer does; otherwise it draws straight over the sky in its own saveLayer.
     */
    private fun draw(end: Instant?, offscreen: Boolean = false): Bitmap {
        // 200 seconds per dp puts the end 100 dp right of the centre, at x=220 on a 240 dp strip.
        val series = PredictionSeries.Current(
            (-50..50).map { CurrentPoint(selected.plusSeconds(it * 400L), 1.0) }, emptyList(), 90.0, 270.0)
        val scene = ChartScene(series, emptyList(), 0.5, false, end)
        val bitmap = Bitmap.createBitmap(240 * 4, 420 * 4, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(sky)
        val layer = if (offscreen) Bitmap.createBitmap(240 * 4, 420 * 4, Bitmap.Config.ARGB_8888) else bitmap
        val canvas = Canvas(layer).apply { scale(4f, 4f) }
        ChartDrawing(canvas, 240f, selected, selected.minusSeconds(86400)).plot(scene, ChartScale(0f, 2f), emptyList(),
            ZoneOffset.UTC, Locale.US, DateTimeFormatter.ofPattern("HH:mm"), false, SpeedUnitKind.KNOTS,
            false, emptyList(), emptyList(), false, false, false, emptyList(), offscreen = offscreen)
        if (offscreen) {
            Canvas(bitmap).drawBitmap(layer, 0f, 0f, null)
            layer.recycle()
        }
        return bitmap
    }

    @Test fun fogThickensTowardTheEndAndLeavesEarlierWaterAlone() = checkFog(offscreen = false)

    @Test fun fogThinsThePlotsOwnOffscreenLayerTheSameWay() = checkFog(offscreen = true)

    private fun checkFog(offscreen: Boolean) {
        val end = selected.plusSeconds(20_000)
        val clear = draw(null, offscreen)
        val fogged = draw(end, offscreen)
        // Inside the water's fill, below the curve.
        val y = 225 * 4
        fun check(x: Double, fog: Double) {
            val drawn = clear.getPixel((x * 4).toInt(), y)
            val expected = ColorUtils.blendARGB(drawn, sky, fog.toFloat())
            val actual = fogged.getPixel((x * 4).toInt(), y)
            assertTrue("x=$x expected=${Integer.toHexString(expected)} actual=${Integer.toHexString(actual)}",
                listOf(Color::red, Color::green, Color::blue).all { abs(it(actual) - it(expected)) <= 3 })
        }
        // The fog starts six hours (108 dp) before the end, at x=112.
        check(60.0, 0.0)
        check(110.0, 0.0)
        check(166.0, 0.425)
        check(219.5, 0.85 * 107.5 / 108)
        assertTrue(clear.getPixel(166 * 4, y) != sky)
        clear.recycle()
        fogged.recycle()
    }
}
