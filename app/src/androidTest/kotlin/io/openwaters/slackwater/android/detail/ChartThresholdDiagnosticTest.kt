package io.openwaters.slackwater.android.detail

import android.graphics.Paint
import android.graphics.Path
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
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
import kotlin.math.roundToInt
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

/** TEMPORARY: reports how API 26 inks the upper threshold line under variations. Removed before the PR is ready. */
class ChartThresholdDiagnosticTest {
    @get:Rule val compose = createComposeRule()
    private val selected = Instant.parse("2026-11-06T18:00:00Z")
    private var density = 1f
    private val series = PredictionSeries.Current(
        (-30..30).map { CurrentPoint(selected.plusSeconds(it * 3600L), 1.0) }, emptyList(), 90.0, 270.0,
    )
    private val station = StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Current)
    private val upper = 245.0 - 72 * 2 / 2.1
    private val lower = 245.0 + 72 * 2 / 2.1

    private fun PixelMap.row(y: Double) = (height - (413.0 - y) * density).toInt()

    /** Each row from 4 dp above to 4 dp below plot y [y]: its mean blue over the left quarter of the strip. */
    private fun PixelMap.rows(y: Double): String {
        val columns = (width * 0.08).roundToInt()..(width * 0.31).roundToInt()
        return (row(y - 4)..row(y + 4)).joinToString(" ") { r ->
            "%d:%.2f".format(r, columns.map { this[it, r].blue }.average())
        }
    }

    private fun report(name: String) {
        val pixels = compose.onNodeWithTag("plot").captureToImage().toPixelMap()
        fail("DIAG $name density=$density ${pixels.width}x${pixels.height} upper(${pixels.row(upper)}) " +
            "${pixels.rows(upper)} | lower(${pixels.row(lower)}) ${pixels.rows(lower)}")
    }

    private fun chart(threshold: () -> Double, software: Boolean = false) = compose.setContent {
        density = LocalDensity.current.density
        val view = LocalView.current
        if (software) SideEffect { view.setLayerType(View.LAYER_TYPE_SOFTWARE, null) }
        Box(Modifier.width(260.dp)) {
            TimelineCanvas(station, series, emptyList(), selected, selected, Modifier.testTag("plot"),
                thresholdKnots = threshold(), showSky = false, controlsVisible = false)
        }
    }

    @Test fun chartStartingAtTwoKnots() {
        chart({ 2.0 }); compose.waitForIdle(); report("chartStartingAtTwoKnots")
    }

    @Test fun chartStartingAtTwoKnotsInSoftware() {
        chart({ 2.0 }, software = true); compose.waitForIdle(); report("chartStartingAtTwoKnotsInSoftware")
    }

    @Test fun chartRaisedToTwoKnots() {
        var threshold by mutableDoubleStateOf(0.5)
        chart({ threshold }); compose.waitForIdle()
        compose.runOnIdle { threshold = 2.0 }; compose.waitForIdle(); report("chartRaisedToTwoKnots")
    }

    private val blue = 0xff38bdf8.toInt()
    private val navy = 0xff05122a.toInt()

    /** The chart's plot steps alone: a layer from 155, water from 210 down, and the pair. */
    private fun synthetic(
        layer: Boolean, fill: Int, cap: Paint.Cap = Paint.Cap.ROUND, weight: Float = 1f, bounds: Int = 0,
        rect: Boolean = false, aa: Boolean = true, node: Boolean = false,
    ) =
        compose.setContent {
            density = LocalDensity.current.density
            Box(Modifier.width(260.dp).height(413.dp).background(Color(navy)).testTag("plot"))
            Canvas(Modifier.width(260.dp).height(413.dp).then(if (node) Modifier.graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen } else Modifier)) {
                drawIntoCanvas { canvas ->
                    val c = canvas.nativeCanvas
                    val pen = Paint(if (aa) Paint.ANTI_ALIAS_FLAG else 0).apply { strokeCap = cap }
                    c.save(); c.scale(density, density)
                    val top = when (bounds) {
                        1 -> kotlin.math.floor(155f * density) / density
                        2 -> 0f
                        else -> 155f
                    }
                    val saved = when {
                        !layer -> c.save()
                        bounds == 3 -> c.saveLayer(null, null)
                        bounds == 4 -> c.save().also { c.clipRect(0f, 155f, 260f, 413f); c.saveLayer(null, null) }
                        else -> c.saveLayer(0f, top, 260f, 413f, null)
                    }
                    val water = Path().apply { moveTo(-10f, 210f); lineTo(270f, 210f); lineTo(270f, 413f); lineTo(-10f, 413f); close() }
                    pen.color = navy
                    when (fill) {
                        1 -> c.drawRect(0f, 210f, 260f, 413f, pen)
                        2 -> { c.save(); c.clipPath(water); c.drawRect(0f, 155f, 260f, 413f, pen); c.restore() }
                        3 -> c.drawRect(0f, 155f, 260f, 413f, pen)
                    }
                    pen.color = android.graphics.Color.argb(191, 0x38, 0xbd, 0xf8); pen.strokeWidth = weight
                    for (y in listOf(upper, lower)) {
                        val f = y.toFloat()
                        if (rect) c.drawRect(-1f, f - weight / 2, 261f, f + weight / 2, pen)
                        else c.drawLine(-1f, f, 261f, f, pen)
                    }
                    c.restoreToCount(saved); c.restore()
                }
            }
        }.also { compose.waitForIdle() }

    @Test fun layerRectFill() { synthetic(true, 1); report("layerRectFill") }
    @Test fun layerClipFill() { synthetic(true, 2); report("layerClipFill") }
    @Test fun layerNoFill() { synthetic(true, 0); report("layerNoFill") }
    @Test fun layerOpaqueUnderLine() { synthetic(true, 3); report("layerOpaqueUnderLine") }
    @Test fun noLayerRectFill() { synthetic(false, 1); report("noLayerRectFill") }
    @Test fun layerButtCap() { synthetic(true, 1, Paint.Cap.BUTT); report("layerButtCap") }
    @Test fun layerWiderLine() { synthetic(true, 1, weight = 1.5f); report("layerWiderLine") }
    /** The daylight wash's two-gradient ComposeShader: a band mid-strip, transparent at the strip's left quarter. */
    @Test fun composeShaderWash() {
        compose.setContent {
            density = LocalDensity.current.density
            Canvas(Modifier.width(260.dp).height(413.dp).background(Color(navy)).testTag("plot")) {
                drawIntoCanvas { canvas ->
                    val c = canvas.nativeCanvas
                    c.save(); c.scale(density, density)
                    val band = android.graphics.Color.argb(56, 0xa8, 0xca, 0xe0)
                    val horizontal = android.graphics.LinearGradient(120f, 0f, 200f, 0f,
                        intArrayOf(0, band, band, 0), floatArrayOf(0f, .2f, .8f, 1f), android.graphics.Shader.TileMode.CLAMP)
                    val vertical = android.graphics.LinearGradient(0f, 155f, 0f, 413f, android.graphics.Color.WHITE, 0,
                        android.graphics.Shader.TileMode.CLAMP)
                    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = android.graphics.Color.WHITE
                        shader = android.graphics.ComposeShader(horizontal, vertical, android.graphics.PorterDuff.Mode.DST_IN)
                    }
                    c.drawRect(0f, 155f, 260f, 413f, pen); c.restore()
                }
            }
        }
        compose.waitForIdle()
        val pixels = compose.onNodeWithTag("plot").captureToImage().toPixelMap()
        val r = pixels.row(200.0)
        fail("DIAG composeShaderWash left %.2f/%.2f/%.2f band %.2f/%.2f/%.2f".format(
            pixels[pixels.width / 8, r].red, pixels[pixels.width / 8, r].green, pixels[pixels.width / 8, r].blue,
            pixels[(pixels.width * 0.62).toInt(), r].red, pixels[(pixels.width * 0.62).toInt(), r].green,
            pixels[(pixels.width * 0.62).toInt(), r].blue))
    }

    @Test fun nodeOffscreen() { synthetic(false, 0, node = true); report("nodeOffscreen") }
    @Test fun nodeOffscreenRectFill() { synthetic(false, 1, node = true); report("nodeOffscreenRectFill") }

    @Test fun layerPixelAligned() { synthetic(true, 1, bounds = 1); report("layerPixelAligned") }
    @Test fun layerFromTop() { synthetic(true, 1, bounds = 2); report("layerFromTop") }
    @Test fun layerUnbounded() { synthetic(true, 1, bounds = 3); report("layerUnbounded") }
    @Test fun layerUnboundedInClip() { synthetic(true, 1, bounds = 4); report("layerUnboundedInClip") }
    @Test fun layerRectStroke() { synthetic(true, 1, rect = true); report("layerRectStroke") }
    @Test fun layerAliasedLine() { synthetic(true, 1, aa = false); report("layerAliasedLine") }
}
