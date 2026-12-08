package io.openwaters.slackwater.android.detail

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import io.openwaters.slackwater.ExtremeKind
import io.openwaters.slackwater.TideExtreme
import io.openwaters.slackwater.TidePoint
import io.openwaters.slackwater.TideRatePoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import io.openwaters.slackwater.android.core.timeline.ChartScene
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Scrubber §12.3: a low's reading hangs above its dot whatever the turn's height. A low at the top of the plot, such
 * as the dip in a double high, prints its reading above the plot's top in full.
 */
class ChartTopReadingTest {
    private val selected = Instant.parse("2026-12-08T12:00:00Z")
    private val sky = Color.rgb(6, 24, 44)

    private fun draw(offscreen: Boolean): Bitmap {
        // A dip to 2.95 m at the centre of a 240 dp strip, with the water rising either side of it.
        val points = (-36..36).map { step ->
            val hours = step / 6.0
            TidePoint(selected.plusSeconds(step * 600L), 2.95 + 0.01 * hours * hours)
        }
        val series = PredictionSeries.Tide(points, points.map { TideRatePoint(it.time, 0.0) },
            listOf(TideExtreme(selected, 2.95, ExtremeKind.LOW)))
        val scene = ChartScene(series, emptyList(), 0.0, false)
        val bitmap = Bitmap.createBitmap(240 * 4, 420 * 4, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(sky)
        val layer = if (offscreen) Bitmap.createBitmap(240 * 4, 420 * 4, Bitmap.Config.ARGB_8888) else bitmap
        val canvas = Canvas(layer).apply { scale(4f, 4f) }
        ChartDrawing(canvas, 240f, selected, selected.minusSeconds(86400)).plot(scene, ChartScale(2f, 1f), emptyList(),
            ZoneOffset.UTC, Locale.US, DateTimeFormatter.ofPattern("HH:mm"), false, SpeedUnitKind.KNOTS,
            false, emptyList(), emptyList(), false, false, false, emptyList(), offscreen = offscreen)
        if (offscreen) {
            Canvas(bitmap).drawBitmap(layer, 0f, 0f, null)
            layer.recycle()
        }
        return bitmap
    }

    @Test fun aLowAtThePlotTopPrintsItsReadingAboveIt() = check(offscreen = false)

    @Test fun aLowAtThePlotTopPrintsItsReadingAboveItInTheOffscreenLayer() = check(offscreen = true)

    private fun check(offscreen: Boolean) {
        val bitmap = draw(offscreen)
        // The dot sits at y 176.6, so the reading's digits run from about y 140 to y 152, centred on x 120.
        fun inked(top: Int, bottom: Int) = (top * 4 until bottom * 4).any { y ->
            ((120 - 16) * 4 until (120 + 16) * 4).any { x -> bitmap.getPixel(x, y) != sky }
        }
        assertTrue("the reading's upper digits are drawn", inked(138, 146))
        assertTrue("the reading's lower digits are drawn", inked(146, 154))
        bitmap.recycle()
    }
}
