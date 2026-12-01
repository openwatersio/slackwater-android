package io.openwaters.slackwater.android.detail

import android.graphics.*
import io.openwaters.slackwater.android.core.timeline.ChartStop
import io.openwaters.slackwater.android.core.timeline.Hodograph
import io.openwaters.slackwater.android.core.timeline.HodographPoint
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*

/**
 * Where a hodograph lands in the detail's chart box, in dp: a compass frame centred in the band between [top] and
 * [bottom], its outer ring [extentKnots] from the origin. Tests read the same geometry to find a point to sample.
 */
internal class HodographGeometry(width: Float, top: Float, bottom: Float, private val extentKnots: Double) {
    val radius = min(width / 2 - 34f, (bottom - top) / 2 - 18f).coerceAtLeast(24f)
    val cx = width / 2
    val cy = (top + bottom) / 2
    val knotsPerDp get() = extentKnots / radius
    fun x(east: Double) = cx + (east / extentKnots * radius).toFloat()
    fun y(north: Double) = cy - (north / extentKnots * radius).toFloat()
    /** The vector, in knots east and north, under a point of the drawing. */
    fun knots(px: Float, py: Float) = (px - cx) / radius * extentKnots to (cy - py) / radius * extentKnots

    companion object {
        /** The hodograph's band of the chart box: under the lead and commentary, down to the strip's own floor. */
        const val TOP = 162f
        const val BOTTOM = 413f
    }
}

private val windowBlue = 0xff38bdf8.toInt()
private val go = 0xff88b868.toInt()
private val yellow = 0xfff5c96b.toInt()
private val paper = Color.WHITE
private val navy = 0xff05122a.toInt()

private fun alpha(color: Int, a: Double) =
    Color.argb((255 * a.coerceIn(0.0, 1.0)).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))

/**
 * Draws the hodograph (current charts §10) on [c], in dp, [width] wide: rings at whole units of the reader's speed unit,
 * the compass points, the comfort threshold as a circle in the window blue, the path blue inside the circle and on the
 * speed ramp outside it, whole clock hours along it, the strip's stops where they fall, and the selected instant as a
 * vector from the origin. The past fades as it does on the strip.
 */
internal fun drawHodograph(
    c: Canvas, hodograph: Hodograph, geometry: HodographGeometry, width: Float, now: Instant, zone: ZoneId,
    locale: Locale, clock24: Boolean, unit: String, compass: List<String>,
) {
    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; textAlign = Paint.Align.CENTER }
    fun stroke(color: Int, weight: Float) { pen.style = Paint.Style.STROKE; pen.color = color; pen.strokeWidth = weight }
    fun fill(color: Int) { pen.style = Paint.Style.FILL; pen.color = color }
    fun label(text: String, x: Float, y: Float, size: Float, color: Int) {
        fill(color); pen.textSize = size; pen.setShadowLayer(1.4f, 0f, 0.7f, navy)
        c.drawText(text, x, y + size * 0.35f, pen); pen.clearShadowLayer()
    }
    val g = geometry
    // The frame sits on a dark disc, so its rings and labels keep their contrast over a daytime sky.
    fill(alpha(navy, 0.55)); c.drawCircle(g.cx, g.cy, g.radius + 4f, pen)
    // The frame: a ring at each whole unit, the two axes and the compass points, north up.
    for (ring in hodograph.ringStep..hodograph.rings step hodograph.ringStep) {
        val r = (ring.toDouble() / hodograph.rings * g.radius).toFloat()
        stroke(alpha(paper, 0.14), 1f); c.drawCircle(g.cx, g.cy, r, pen)
        label(String.format(locale, "%d %s", ring, unit), g.cx - r * 0.6f - 2f, g.cy - r * 0.8f, 9f, alpha(paper, 0.55))
    }
    stroke(alpha(paper, 0.14), 1f)
    c.drawLine(g.cx, g.cy - g.radius, g.cx, g.cy + g.radius, pen)
    c.drawLine(g.cx - g.radius, g.cy, g.cx + g.radius, g.cy, pen)
    val reach = g.radius + 11f
    label(compass[0], g.cx, g.cy - reach, 11f, alpha(paper, 0.7))
    label(compass[1], g.cx + reach, g.cy, 11f, alpha(paper, 0.7))
    label(compass[2], g.cx, g.cy + reach, 11f, alpha(paper, 0.7))
    label(compass[3], g.cx - reach, g.cy, 11f, alpha(paper, 0.7))
    // The comfort threshold, a circle on the origin in the window blue.
    if (hodograph.threshold > 0) {
        val r = (hodograph.threshold / hodograph.extentKnots * g.radius).toFloat()
        fill(alpha(windowBlue, 0.16)); c.drawCircle(g.cx, g.cy, r, pen)
        stroke(windowBlue, 1.5f); c.drawCircle(g.cx, g.cy, r, pen)
    }
    // The path: blue inside the circle, and yellow under the speed ramp outside it, as the strip draws its curve.
    pen.strokeCap = Paint.Cap.ROUND
    // Each sample segment splits at the strip's window edges and at now, so the colour changes exactly where the
    // strip's does, on the circle, and the past fades from now.
    fun along(a: HodographPoint, b: HodographPoint, f: Double) = HodographPoint(
        a.at.plusMillis(((b.at.toEpochMilli() - a.at.toEpochMilli()) * f).roundToLong()),
        a.east + (b.east - a.east) * f, a.north + (b.north - a.north) * f)
    for ((a, b) in hodograph.path.zipWithNext()) {
        val span = Duration.between(a.at, b.at).toMillis().toDouble()
        val cuts = sortedSetOf(0.0, 1.0)
        for (t in hodograph.windows.flatMap { listOf(it.first, it.second) } + now)
            if (t > a.at && t < b.at) cuts.add(Duration.between(a.at, t).toMillis() / span)
        for ((from, to) in cuts.zipWithNext()) {
            val p = along(a, b, from)
            val q = along(a, b, to)
            val middle = along(a, b, (from + to) / 2)
            val past = if (middle.at < now) 0.35 else 1.0
            val inside = hodograph.windows.any { middle.at >= it.first && middle.at <= it.second }
            stroke(alpha(if (inside) windowBlue else yellow, past), if (inside) 3.5f else 2.5f)
            c.drawLine(g.x(p.east), g.y(p.north), g.x(q.east), g.y(q.north), pen)
            if (!inside) {
                val ramp = ramp(middle.speed, tide = false)
                stroke(alpha(ramp, past * Color.alpha(ramp) / 255), 2f)
                c.drawLine(g.x(p.east), g.y(p.north), g.x(q.east), g.y(q.north), pen)
            }
        }
    }
    // Whole clock hours along the path, each labelled outward from the origin, skipping a label that would overlap.
    val hour = DateTimeFormatter.ofPattern(if (clock24) "H" else "h", locale)
    val placed = mutableListOf<RectF>()
    for (mark in hodograph.hours) {
        val x = g.x(mark.east); val y = g.y(mark.north)
        fill(alpha(paper, 0.9)); c.drawCircle(x, y, 2.2f, pen)
        val text = hour.format(mark.at.atZone(zone))
        val length = hypot(x - g.cx, y - g.cy)
        val (ux, uy) = if (length < 1f) 0f to -1f else (x - g.cx) / length to (y - g.cy) / length
        val lx = x + ux * 11f; val ly = y + uy * 11f
        pen.textSize = 10f
        val half = pen.measureText(text) / 2 + 1f
        val box = RectF(lx - half, ly - 7f, lx + half, ly + 7f)
        if (box.left < 0 || box.right > width || placed.any { RectF.intersects(it, box) }) continue
        placed += box
        label(text, lx, ly, 10f, alpha(paper, 0.8))
    }
    // The strip's stops where they fall: window edges on the circle in the window blue, maxima, and go green only for
    // a true slack, the one stop where the vector is zero.
    for (stop in hodograph.stops) {
        val x = g.x(stop.point.east); val y = g.y(stop.point.north)
        val ink = when (stop.mark.stop) {
            ChartStop.Slack -> go
            ChartStop.Open, ChartStop.Close -> windowBlue
            else -> paper
        }
        fill(navy); c.drawCircle(x, y, 5f, pen)
        fill(ink); c.drawCircle(x, y, 3.2f, pen)
    }
    // The person's alerts, a ring at each where it falls on the path, as the strip marks each one.
    for (alert in hodograph.alerts) {
        stroke(alpha(paper, 0.9), 1.5f); c.drawCircle(g.x(alert.east), g.y(alert.north), 7f, pen)
    }
    // The selected instant, a vector from the origin to the path.
    val tip = hodograph.selected
    stroke(paper, 2f); c.drawLine(g.cx, g.cy, g.x(tip.east), g.y(tip.north), pen)
    fill(alpha(paper, 0.3)); c.drawCircle(g.x(tip.east), g.y(tip.north), 8f, pen)
    fill(paper); c.drawCircle(g.x(tip.east), g.y(tip.north), 5f, pen)
}

/**
 * The instant on the path under a tap at [px], [py] dp: the nearest point within [HIT_DP] of the drawn path, or null
 * farther away, so a tap on the frame's empty space or the lead moves nothing.
 */
internal fun Hodograph.hit(geometry: HodographGeometry, px: Float, py: Float): HodographPoint? {
    val (east, north) = geometry.knots(px, py)
    val (point, knots) = nearest(east, north, tolerance = geometry.knotsPerDp * 4) ?: return null
    return point.takeIf { knots / geometry.knotsPerDp <= HIT_DP }
}

/** How far from the drawn path a tap still lands on it: half the 48 dp touch target. */
internal const val HIT_DP = 24.0
