package io.openwaters.slackwater.android.detail

import android.graphics.Bitmap
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Shader
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toPixelMap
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
import io.openwaters.slackwater.android.core.timeline.TimelineDay
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import org.junit.Rule
import org.junit.Test

/** TEMPORARY: logs the wash drawn both ways, and the mounted strip as a PNG, for CI's API 26 run. */
class SunWashDiagnosticTest {
    @get:Rule val compose = createComposeRule()

    private fun dump(name: String, bitmap: Bitmap) {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        val text = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        text.chunked(3000).forEachIndexed { i, chunk -> Log.i("SunWashDiag", "png $name ${Build.VERSION.SDK_INT} $i $chunk") }
        Log.i("SunWashDiag", "png $name end")
    }

    @Test fun logTheWashBothWays() {
        compose.setContent {
            Column {
                for ((tag, bitmapMask) in listOf("twoGradients" to false, "bitmapMask" to true)) {
                    Canvas(Modifier.testTag(tag).width(260.dp).height(120.dp)) {
                        drawIntoCanvas { canvas ->
                            val c = canvas.nativeCanvas
                            c.drawColor(0xff051229.toInt())
                            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
                            val color = 0x38a8cae0
                            val horizontal = LinearGradient(size.width * 0.25f, 0f, size.width * 0.75f, 0f,
                                intArrayOf(0, color, color, 0), floatArrayOf(0f, 0.2f, 0.8f, 1f), Shader.TileMode.CLAMP)
                            val top = size.height * 0.35f
                            val vertical = if (bitmapMask) washFade(top, size.height) else LinearGradient(0f, top, 0f,
                                size.height, android.graphics.Color.WHITE, 0, Shader.TileMode.CLAMP)
                            pen.shader = ComposeShader(horizontal, vertical, PorterDuff.Mode.DST_IN)
                            pen.isFilterBitmap = bitmapMask
                            c.drawRect(size.width * 0.25f, 0f, size.width * 0.75f, size.height, pen)
                        }
                    }
                }
                Box(Modifier.width(260.dp)) {
                    val selected = Instant.parse("2026-11-06T18:00:00Z")
                    TimelineCanvas(
                        StationIdentity(StationId("test"), "Test", "", Double.NaN, Double.NaN, StationKind.Current),
                        PredictionSeries.Current((-30..30).map { CurrentPoint(selected.plusSeconds(it * 3600L), 1.0) },
                            emptyList(), 90.0, 270.0),
                        listOf(TimelineDay(LocalDate.of(2026, 11, 6), sunrise = selected.minusSeconds(5 * 3600L),
                            sunset = selected.minusSeconds(2 * 3600L)),
                            TimelineDay(LocalDate.of(2026, 11, 7), sunrise = selected.plusSeconds(3 * 3600L))),
                        selected, selected, Modifier.testTag("strip"), showSky = false, controlsVisible = false)
                }
            }
        }
        for (tag in listOf("twoGradients", "bitmapMask", "strip")) {
            val image = compose.onNodeWithTag(tag).captureToImage()
            val pixels = image.toPixelMap()
            if (tag != "strip") for ((fx, fy) in listOf(0.1f to 0.2f, 0.5f to 0.2f, 0.5f to 0.7f, 0.3f to 0.2f)) {
                val p = pixels[(pixels.width * fx).toInt(), (pixels.height * fy).toInt()]
                Log.i("SunWashDiag", "$tag api ${Build.VERSION.SDK_INT} at $fx,$fy %.2f/%.2f/%.2f/%.2f"
                    .format(p.red, p.green, p.blue, p.alpha))
            }
            dump(tag, image.asAndroidBitmap())
        }
    }
}
