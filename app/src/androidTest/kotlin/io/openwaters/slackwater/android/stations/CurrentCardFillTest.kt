package io.openwaters.slackwater.android.stations

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import io.openwaters.slackwater.android.core.station.CardCurve
import io.openwaters.slackwater.android.core.station.CurveSample
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Current charts §15.1 and iOS `CurveDrawing.zeroFill` and `currentLine`: a current card fills its flood side blue,
 * fading to clear at slack, leaves the ebb side bare, and threads its line with the speed ramp.
 */
class CurrentCardFillTest {
    @get:Rule val compose = createComposeRule()

    private val start = Instant.parse("2026-12-07T00:00:00Z")
    private val end = start.plus(Duration.ofHours(12))
    // One flood peaking at 8 kn three hours in, one ebb at -8 kn nine hours in.
    private val samples = (0..144).map { step -> CurveSample(start.plus(Duration.ofMinutes(5L * step)), 8 * sin(2 * PI * step / 144)) }
    private val curve = CardCurve(start, end, start, samples, emptyList(), includesZero = true)

    private fun render(curve: CardCurve): androidx.compose.ui.graphics.PixelMap {
        compose.setContent {
            Box(Modifier.size(300.dp, 100.dp).background(Color.Black).testTag("card")) {
                CardCurveCanvas(curve, ZoneId.of("UTC"), approximate = false, valueText = { null }, ink = Color.White,
                    showAnnotations = false)
            }
        }
        return compose.onNodeWithTag("card").captureToImage().toPixelMap()
    }

    private fun y(curve: CardCurve, height: Int, v: Double) =
        (height * (1 - (v - curve.domain.start) / (curve.domain.endInclusive - curve.domain.start))).roundToInt()

    @Test fun floodSideIsBlueAndEbbSideIsBare() {
        val pixels = render(curve)
        fun y(v: Double) = y(curve, pixels.height, v)
        val floodX = pixels.width / 4
        val ebbX = pixels.width * 3 / 4
        // Halfway between the zero line and the curve, clear of both strokes.
        val flood = pixels[floodX, y(4.0)]
        val ebb = pixels[ebbX, y(-4.0)]
        assertTrue("flood fill is blue: $flood", flood.blue > flood.red + 0.05f && flood.blue > 0.05f)
        // It fades toward the zero line: stronger higher in the lobe, almost clear just above slack.
        val high = pixels[floodX, y(6.0)]
        val low = pixels[floodX, y(1.0)]
        assertTrue("fill fades toward zero: $high over $low", high.blue > low.blue + 0.03f && low.blue < 0.06f)
        assertEquals("ebb side is unfilled: $ebb", Color.Black, ebb)
        // The speed thread runs orange down the middle of the line at an 8 kn peak, where the line alone is yellow.
        val peak = (y(8.0) - 3..y(8.0) + 3).map { pixels[floodX, it] }.filter { it.red > 0.7f }
        assertTrue("line drawn at the peak", peak.isNotEmpty())
        assertTrue("thread is orange at 8 kn: $peak", peak.minOf { it.green } < 0.6f)
    }

    @Test fun aPastWindowShowsNoThreadThroughIt() {
        // Now is at the end, so everything is past, and a window covers the 8 kn flood peak (a 9 kn comfort current).
        val windowed = CardCurve(start, end, end, samples, emptyList(), includesZero = true,
            windows = listOf(io.openwaters.slackwater.android.core.station.CurveRun(start.plus(Duration.ofMinutes(150)), start.plus(Duration.ofMinutes(210)))))
        val pixels = render(windowed)
        val peakY = y(windowed, pixels.height, 8.0)
        // Above the curve's crest, where there is no fill: only the window's stroke can colour these rows.
        val run = (peakY - 4..peakY - 1).map { pixels[pixels.width / 4, it] }.filter { it.red + it.green + it.blue > 0.15f }
        assertTrue("window drawn at the peak", run.isNotEmpty())
        // Graph blue has little red: under a faded window, yellow or orange showing through would raise it.
        assertTrue("the faded window is blue, with no yellow or orange through it: $run", run.all { it.blue > it.red && it.red < 0.25f })
    }
}
