package io.openwaters.slackwater.android.widgets

import android.graphics.Bitmap
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.openwaters.almanac.Observer
import io.openwaters.almanac.moonAltAz
import io.openwaters.almanac.moonIllumination
import io.openwaters.almanac.sunAltAz
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.detail.MoonLook
import io.openwaters.slackwater.android.detail.drawMoon
import io.openwaters.slackwater.android.detail.skyColors
import java.time.Instant

private const val HEIGHT = 256
private const val DISC = 32
internal const val SKY_PIXELS = HEIGHT + 2 * DISC * DISC

internal fun RemoteViews.paintSky(station: StationIdentity, at: Instant, bodies: Boolean) {
    val observer = Observer(station.latitude, station.longitude)
    val altitude = sunAltAz(at, observer).altDeg
    val (top, bottom) = skyColors(altitude)
    // Every column is identical. Stretch one column so launcher sizes leave room for the curve.
    val sky = Bitmap.createBitmap(1, HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(sky)
    val paint = Paint()
    fun gradient(from: Int, to: Int) {
        paint.shader = LinearGradient(0f, 0f, 0f, HEIGHT.toFloat(), from, to, Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
    }
    gradient(top, bottom)
    gradient(0x0005122a, 0xcc05122a.toInt())
    setImageViewBitmap(R.id.widget_sky, sky)
    if (!bodies) return
    if (altitude >= 0) body(R.id.widget_sun) { drawCircle(Color(0xfff0c860), size.width * 0.375f) }
    if (moonAltAz(at, observer).altDeg >= 0) {
        val moon = moonIllumination(at)
        body(R.id.widget_moon) { drawMoon(size.width, MoonLook(moon.fraction, moon.waxing, null)) }
    }
}

private fun RemoteViews.body(id: Int, draw: DrawScope.() -> Unit) {
    val bitmap = Bitmap.createBitmap(DISC, DISC, Bitmap.Config.ARGB_8888)
    CanvasDrawScope().draw(Density(2f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()),
        Size(DISC.toFloat(), DISC.toFloat()), draw)
    setImageViewBitmap(id, bitmap)
    setViewVisibility(id, View.VISIBLE)
}
