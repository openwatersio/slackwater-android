package io.openwaters.slackwater.android.widgets

import android.content.Context
import android.graphics.Bitmap
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Build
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
import io.openwaters.almanac.AlmanacOutOfRangeException
import io.openwaters.almanac.Observer
import io.openwaters.almanac.moonAltAz
import io.openwaters.almanac.moonIllumination
import io.openwaters.almanac.sunAltAz
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.detail.MoonLook
import io.openwaters.slackwater.android.detail.drawMoon
import io.openwaters.slackwater.android.detail.phaseIndex
import io.openwaters.slackwater.android.detail.skyColors
import java.time.Instant

private const val HEIGHT = 256
private const val DISC = 32
// Before API 31 the host cannot clip the column, but sends at most two orientations.
private fun skyWidth(api: Int) = if (api >= 31) 1 else 48
internal fun skyPixels(api: Int) = skyWidth(api) * HEIGHT + 2 * DISC * DISC

internal fun RemoteViews.paintSky(context: Context, station: StationIdentity, at: Instant, card: WidgetSize, bodies: Boolean) {
    val observer = Observer(station.latitude, station.longitude)
    val altitude = try {
        sunAltAz(at, observer).altDeg
    } catch (_: AlmanacOutOfRangeException) {
        // All three Almanac calls accept the same dates. Leave the plain card and its reading intact.
        return
    }
    val (top, bottom) = skyColors(altitude)
    val width = skyWidth(Build.VERSION.SDK_INT)
    val sky = Bitmap.createBitmap(width, HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(sky)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    fun gradient(from: Int, to: Int) {
        paint.shader = LinearGradient(0f, 0f, 0f, HEIGHT.toFloat(), from, to, Shader.TileMode.CLAMP)
        if (width == 1) canvas.drawPaint(paint)
        else canvas.drawRoundRect(0f, 0f, width.toFloat(), HEIGHT.toFloat(),
            16f * width / card.width, 16f * HEIGHT / card.height, paint)
    }
    gradient(top, bottom)
    gradient(0x0005122a, 0xcc05122a.toInt())
    setImageViewBitmap(R.id.widget_sky, sky)
    if (!bodies) return
    if (altitude >= 0) body(R.id.widget_sun, context.getString(R.string.panel_sun)) { drawCircle(Color(0xfff0c860), size.width * 0.375f) }
    if (moonAltAz(at, observer).altDeg >= 0) {
        val moon = moonIllumination(at)
        val phase = context.resources.getStringArray(R.array.panel_phases)[phaseIndex(moon.phase)]
        body(R.id.widget_moon, phase) { drawMoon(size.width, MoonLook(moon.fraction, moon.waxing, null)) }
    }
}

private fun RemoteViews.body(id: Int, description: String, draw: DrawScope.() -> Unit) {
    val bitmap = Bitmap.createBitmap(DISC, DISC, Bitmap.Config.ARGB_8888)
    CanvasDrawScope().draw(Density(2f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()),
        Size(DISC.toFloat(), DISC.toFloat()), draw)
    setImageViewBitmap(id, bitmap)
    setContentDescription(id, description)
    setViewVisibility(id, View.VISIBLE)
}
