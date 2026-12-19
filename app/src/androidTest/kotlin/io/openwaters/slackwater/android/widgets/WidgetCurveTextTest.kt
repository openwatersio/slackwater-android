package io.openwaters.slackwater.android.widgets

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.station.CardCurve
import io.openwaters.slackwater.android.core.station.CurveExtreme
import io.openwaters.slackwater.android.core.station.CurveSample
import io.openwaters.slackwater.android.stations.drawCurve
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetCurveTextTest {
    @Test fun approximateSpeedLeavesTheWholeDirectionArrowVisible() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fonts = createFontFamilyResolver(context)
        val start = Instant.parse("2026-07-22T00:00:00Z")
        val end = start.plusSeconds(43200)
        val peak = start.plusSeconds(21600)
        val formatter = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC)
        for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
            val density = Density(2f, scale)
            val measurer = TextMeasurer(fonts, density, LayoutDirection.Ltr)
            for ((speed, bearing) in listOf(3.0 to 20.0, -3.0 to 215.0)) {
                val curve = CardCurve(start, end, start,
                    listOf(CurveSample(start, 0.0), CurveSample(peak, speed), CurveSample(end, 0.0)),
                    listOf(CurveExtreme(peak, speed, speed > 0, CurveExtreme.Kind.CURRENT, bearing)), true)
                fun render(label: String?): IntArray {
                    val bitmap = Bitmap.createBitmap(608, 190, Bitmap.Config.ARGB_8888)
                    CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(608f, 190f)) {
                        drawCurve(curve, measurer, formatter, true, { label }, Color.White,
                            approximateBackground = Color(0xff05122a))
                    }
                    return IntArray(608 * 190).also { bitmap.getPixels(it, 0, 608, 0, 0, 608, 190) }
                }
                val arrow = render(null)
                val both = render("3.0")
                val orange = 0xffef6f4a.toInt()
                val message = "font scale $scale, set $bearing"
                assertTrue(message, arrow.any { it == orange })
                assertTrue(message, arrow.indices.all { arrow[it] != orange || both[it] == orange })
                assertTrue(message, both.count { it == orange } > arrow.count { it == orange })
            }
        }
    }
}
