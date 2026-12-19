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
    @Test fun slackTimeRowKeepsPeakArrowsOnShortWideCards() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val start = Instant.EPOCH
        val slack = start.plusSeconds(43200)
        val end = start.plusSeconds(86400)
        val samples = (0..8).map { CurveSample(start.plusSeconds(it * 10800L), listOf(0.0, -2.0, 0.0, 2.0)[it % 4]) }
        val peaks = listOf(CurveExtreme(samples[3].time, 2.0, true, CurveExtreme.Kind.CURRENT, 0.0),
            CurveExtreme(samples[5].time, -2.0, false, CurveExtreme.Kind.CURRENT, 180.0))
        val curve = CardCurve(start, end, start.plusSeconds(21600), samples, peaks, true, slacks = listOf(slack))
        val density = Density(2f)
        val measurer = TextMeasurer(createFontFamilyResolver(context), density, LayoutDirection.Ltr)
        for (height in listOf(104, 112, 122)) {
            val bitmap = Bitmap.createBitmap(468, height, Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(468f, height.toFloat())) {
                drawCurve(curve, measurer, DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC),
                    true, { "2.0" }, Color.White, annotationBackground = Color(0xff05122a))
            }
            for (x in listOf(175, 292)) {
                assertTrue("height=$height, peak=$x", (10 until 68).any { y ->
                    (x - 10..x + 10).any { bitmap.getPixel(it, y) == 0xffef6f4a.toInt() }
                })
            }
        }
    }

    @Test fun wideCurrentKeepsASlackTimeBesideTheEbb() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val start = Instant.EPOCH
        val slack = start.plusSeconds(43200)
        val end = start.plusSeconds(86400)
        val samples = (0..8).map { CurveSample(start.plusSeconds(it * 10800L), listOf(0.0, -2.0, 0.0, 2.0)[it % 4]) }
        val curve = CardCurve(start, end, start.plusSeconds(21600), samples, emptyList(), true, slacks = listOf(slack))
        val density = Density(2f)
        val measurer = TextMeasurer(createFontFamilyResolver(context), density, LayoutDirection.Ltr)
        val bitmap = Bitmap.createBitmap(468, 90, Bitmap.Config.ARGB_8888)
        CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(468f, 90f)) {
            drawCurve(curve, measurer, DateTimeFormatter.ofPattern("hh:mm a", java.util.Locale.US).withZone(ZoneOffset.UTC),
                false, { null }, Color.White, annotationBackground = Color(0xff05122a))
        }
        assertTrue((190..278).any { x -> bitmap.getPixel(x, 70) == 0xff05122a.toInt() })
    }

    @Test fun slackTimesClearMeasuredAndSchematicMarkers() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val start = Instant.EPOCH
        val slack = start.plusSeconds(21600)
        val end = start.plusSeconds(43200)
        for (scale in listOf(1f, 2f)) for (schematic in listOf(false, true)) {
            val density = Density(2f, scale)
            val measurer = TextMeasurer(createFontFamilyResolver(context), density, LayoutDirection.Ltr)
            val curve = CardCurve(start, end, start,
                listOf(CurveSample(start, -3.0), CurveSample(slack, 0.0), CurveSample(end, 3.0)),
                emptyList(), true, schematic, slacks = listOf(slack))
            fun hasLabel(height: Int): Boolean {
                val bitmap = Bitmap.createBitmap(248, height, Bitmap.Config.ARGB_8888)
                CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(248f, height.toFloat())) {
                    drawCurve(curve, measurer, DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC),
                        false, { null }, Color.White, annotationBackground = Color(0xff05122a))
                }
                return (0 until height).any { y -> (80..168).any { x -> bitmap.getPixel(x, y) == 0xff05122a.toInt() } }
            }
            assertTrue(!hasLabel(50))
            assertTrue(hasLabel(240))
        }
    }

    @Test fun anUnprintableLowDoesNotDisplaceThePreviousHighTime() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val density = Density(2f)
        val measurer = TextMeasurer(createFontFamilyResolver(context), density, LayoutDirection.Ltr)
        val start = Instant.EPOCH
        val high = start.plusSeconds(14400)
        val low = start.plusSeconds(28800)
        val end = start.plusSeconds(43200)
        val curve = CardCurve(start, end, start.plusSeconds(21600),
            listOf(CurveSample(start, 0.0), CurveSample(high, 2.0), CurveSample(low, 0.0), CurveSample(end, 2.0)),
            listOf(CurveExtreme(high, 2.0, true, CurveExtreme.Kind.TIDE),
                CurveExtreme(low, 0.0, false, CurveExtreme.Kind.TIDE)), false)
        val bitmap = Bitmap.createBitmap(248, 112, Bitmap.Config.ARGB_8888)
        CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(248f, 112f)) {
            drawCurve(curve, measurer, DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC),
                false, { null }, Color.White, annotationBackground = Color(0xff05122a))
        }
        assertTrue((60..105).any { x -> bitmap.getPixel(x, 92) == 0xff05122a.toInt() })
    }

    @Test fun lowTideTimeClearsTheTroughOrYieldsToIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val start = Instant.EPOCH
        val low = start.plusSeconds(21600)
        val end = start.plusSeconds(43200)
        val curve = CardCurve(start, end, start,
            listOf(CurveSample(start, 2.0), CurveSample(low, 0.0), CurveSample(end, 2.0)),
            listOf(CurveExtreme(low, 0.0, false, CurveExtreme.Kind.TIDE)), false)
        for (scale in listOf(1f, 2f)) {
            val density = Density(2f, scale)
            val measurer = TextMeasurer(createFontFamilyResolver(context), density, LayoutDirection.Ltr)
            fun render(height: Int): Bitmap {
                val bitmap = Bitmap.createBitmap(248, height, Bitmap.Config.ARGB_8888)
                CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(248f, height.toFloat())) {
                    drawCurve(curve, measurer, DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC),
                        false, { "0.0" }, Color.White, annotationBackground = Color(0xff05122a))
                }
                return bitmap
            }
            // The 140 × 110 dp widget leaves just 124 × 25 dp for the graph.
            val short = render(50)
            val navy = 0xff05122a.toInt()
            assertTrue((0 until 50).none { y -> (80..168).any { x -> short.getPixel(x, y) == navy } })
            assertTrue(short.getPixel(124, 32) == 0xfffbbf24.toInt())
            val tall = render(320)
            assertTrue((80..168).any { x -> tall.getPixel(x, 300) == navy })
        }
    }

    @Test fun daytimeHighTimePrintsOverNavyInsteadOfTheTideFill() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val density = Density(2f)
        val measurer = TextMeasurer(createFontFamilyResolver(context), density, LayoutDirection.Ltr)
        val start = Instant.EPOCH
        val high = start.plusSeconds(21600)
        val end = start.plusSeconds(43200)
        val curve = CardCurve(start, end, start,
            listOf(CurveSample(start, 0.0), CurveSample(high, 2.0), CurveSample(end, 0.0)),
            listOf(CurveExtreme(high, 2.0, true, CurveExtreme.Kind.TIDE)), false)
        val bitmap = Bitmap.createBitmap(248, 112, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff2a4a6f.toInt())
        CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(248f, 112f)) {
            drawCurve(curve, measurer, DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC),
                false, { "2.0" }, Color.White, annotationBackground = Color(0xff05122a))
        }
        // At 56 dp the high's value would overlap its time. Keep the dot, not a lone pointer.
        val navy = 0xff05122a.toInt()
        assertTrue((35..60).none { y -> (115..133).any { x -> bitmap.getPixel(x, y) == navy } })
        val row = (90..158).map { bitmap.getPixel(it, 92) }
        assertTrue(row.contains(0xff05122a.toInt()))
        assertTrue(row.any { android.graphics.Color.green(it) > 180 })
    }

    @Test fun speedLeavesTheWholeDirectionArrowVisible() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fonts = createFontFamilyResolver(context)
        val start = Instant.parse("2026-07-22T00:00:00Z")
        val end = start.plusSeconds(43200)
        val peak = start.plusSeconds(21600)
        val formatter = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC)
        for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
            val density = Density(2f, scale)
            val measurer = TextMeasurer(fonts, density, LayoutDirection.Ltr)
            for (approximate in listOf(true, false)) for ((speed, bearing) in listOf(3.0 to 20.0, -3.0 to 215.0)) {
                val curve = CardCurve(start, end, start,
                    listOf(CurveSample(start, 0.0), CurveSample(peak, speed), CurveSample(end, 0.0)),
                    listOf(CurveExtreme(peak, speed, speed > 0, CurveExtreme.Kind.CURRENT, bearing)), true)
                fun render(label: String?, height: Int = 190): IntArray {
                    val bitmap = Bitmap.createBitmap(608, height, Bitmap.Config.ARGB_8888)
                    CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(608f, height.toFloat())) {
                        drawCurve(curve, measurer, formatter, approximate, { label }, Color.White,
                            annotationBackground = Color(0xff05122a))
                    }
                    return IntArray(608 * height).also { bitmap.getPixels(it, 0, 608, 0, 0, 608, height) }
                }
                val arrow = render(null)
                if (scale == 2f && approximate) {
                    val short = render(null, 112)
                    assertTrue(short.any { it == 0xffef6f4a.toInt() })
                    assertTrue(short.contentEquals(render("3.0", 112)))
                }
                val both = render("3.0")
                val textInk = if (approximate) 0xffef6f4a.toInt() else android.graphics.Color.WHITE
                val message = "approximate=$approximate, font scale $scale, set $bearing"
                assertTrue(message, arrow.any { it == textInk })
                assertTrue(message, arrow.indices.all { arrow[it] != textInk || both[it] == textInk })
                val navy = 0xff05122a.toInt()
                assertTrue(message, both.indices.any { both[it] == navy && arrow[it] != navy })
                assertTrue(message, both.count { it == textInk } > arrow.count { it == textInk })
            }
        }
    }
}
