package io.openwaters.slackwater.android.detail

import androidx.compose.ui.semantics.SemanticsPropertyKey
import io.openwaters.slackwater.android.core.timeline.Hodograph
import io.openwaters.slackwater.android.core.timeline.HodographPoint
import java.time.Duration
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*

/** A box on the hodograph's drawing, in dp. */
internal data class LabelBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun intersects(other: LabelBox) = left < other.right && other.left < right && top < other.bottom && other.top < bottom

    /** Whether a disc of [radius] on [x], [y] reaches into this box. */
    fun touches(x: Float, y: Float, radius: Float): Boolean {
        val dx = x - x.coerceIn(left, right)
        val dy = y - y.coerceIn(top, bottom)
        return dx * dx + dy * dy < radius * radius
    }
}

/** A disc the hodograph draws on its path: an hour dot, a stop, an alert's ring or the selected tip, in dp. */
internal data class HodographMark(val x: Float, val y: Float, val radius: Float)

/** An hour mark's label: its [text], centred on [x], [y] in dp, inside [box]. */
internal data class HourLabel(val text: String, val x: Float, val y: Float, val box: LabelBox)

/**
 * Where the hodograph's hour labels go, and what they must stay clear of: every mark on the path, the selected vector's
 * shaft and every word of the frame. Tests read it from the drawing's semantics.
 */
internal class HodographLayout(
    val labels: List<HourLabel>, val marks: List<HodographMark>, val frame: List<LabelBox>, val shaft: HodographShaft,
)

/** The laid-out hour labels and marks of the hodograph drawn in a node. */
internal val HodographLayoutKey = SemanticsPropertyKey<HodographLayout>("HodographLayout")

/** The drawn radius of each kind of mark, in dp, so the drawing and the layout agree. */
internal object HodographMarks {
    const val HOUR = 2.2f
    const val STOP = 5f
    /** An alert's ring, out to the edge of its stroke. */
    const val ALERT = 7.75f
    /** The selected tip's halo. */
    const val TIP = 8f
    const val LABEL_SIZE = 10f
    const val LABEL_OFFSET = 11f
    /**
     * How far off its dot a label may sit, nearest first: the far one clears the selected tip's halo when the selection
     * falls on the hour.
     */
    val LABEL_OFFSETS = listOf(LABEL_OFFSET, 19f)
    const val LABEL_HALF_HEIGHT = 7f
    const val RING_LABEL_SIZE = 9f
    const val COMPASS_SIZE = 11f
}

/**
 * Lays out the whole clock hours along the path (current charts §10). Each label sits [HodographMarks.LABEL_OFFSET] off
 * the path on the side away from the origin, or on the other side when that one would cover a mark, the selected
 * vector, a frame word or an earlier label, then a little farther out on either side, and is dropped only when every
 * place would. A place nearer another hour's dot than its own is refused too, so a label always names the dot beside
 * it. One cycle runs past twelve hours, so on a 12-hour clock the hour at both ends can read the same: the hours nearer
 * the selection are placed first, and a number already drawn is not drawn again. [measure] gives a text's width in dp
 * at a size.
 */
internal fun layoutHodograph(
    hodograph: Hodograph, g: HodographGeometry, width: Float, zone: ZoneId, locale: Locale, clock24: Boolean,
    compass: List<String>, unit: String, measure: (String, Float) -> Float,
): HodographLayout {
    fun mark(p: HodographPoint, radius: Float) = HodographMark(g.x(p.east), g.y(p.north), radius)
    val marks = hodograph.hours.map { mark(it, HodographMarks.HOUR) } +
        hodograph.stops.map { mark(it.point, HodographMarks.STOP) } +
        hodograph.alerts.map { mark(it, HodographMarks.ALERT) } +
        mark(hodograph.selected, HodographMarks.TIP)
    fun centred(text: String, x: Float, y: Float, size: Float): LabelBox {
        val half = measure(text, size) / 2
        return LabelBox(x - half, y - size * 0.7f, x + half, y + size * 0.7f)
    }
    val frame = frameWords(hodograph, g, compass, unit, locale).map { centred(it.text, it.x, it.y, it.size) }
    val shaft = HodographShaft(g.cx, g.cy, g.x(hodograph.selected.east), g.y(hodograph.selected.north))
    val dots = hodograph.hours.map { g.x(it.east) to g.y(it.north) }
    val hour = DateTimeFormatter.ofPattern(if (clock24) "H" else "h", locale)
    val placed = mutableListOf<HourLabel>()
    for (point in hodograph.hours.sortedBy { Duration.between(it.at, hodograph.selected.at).abs() }) {
        val text = hour.format(point.at.atZone(zone))
        if (placed.any { it.text == text }) continue
        val x = g.x(point.east); val y = g.y(point.north)
        val (nx, ny) = outward(hodograph.path, point, g)
        val half = measure(text, HodographMarks.LABEL_SIZE) / 2 + 1f
        val label = HodographMarks.LABEL_OFFSETS.flatMap { offset -> listOf(1f, -1f).map { side ->
            val lx = x + nx * side * offset
            val ly = y + ny * side * offset
            HourLabel(text, lx, ly, LabelBox(lx - half, ly - HodographMarks.LABEL_HALF_HEIGHT, lx + half,
                ly + HodographMarks.LABEL_HALF_HEIGHT))
        } }.firstOrNull { label ->
            val box = label.box
            val own = hypot(label.x - x, label.y - y)
            box.left >= 0 && box.right <= width && box.top >= g.top && box.bottom <= g.bottom &&
                marks.none { box.touches(it.x, it.y, it.radius) } && !box.crosses(shaft) &&
                frame.none { box.intersects(it) } && placed.none { box.intersects(it.box) } &&
                // A label nearer another hour's dot than its own would name that dot.
                dots.none { (dx, dy) -> (dx != x || dy != y) && hypot(label.x - dx, label.y - dy) < own + 2f }
        } ?: continue
        placed += label
    }
    return HodographLayout(placed, marks, frame, shaft)
}

/** The selected vector's shaft, from the origin to the tip, in dp. */
internal data class HodographShaft(val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
    companion object {
        /** Half the drawn stroke, with its round cap. */
        const val HALF_WIDTH = 1f
    }
}

/** Whether [shaft]'s stroke runs into this box. */
internal fun LabelBox.crosses(shaft: HodographShaft): Boolean {
    val length = hypot(shaft.x1 - shaft.x0, shaft.y1 - shaft.y0)
    val steps = max(1, ceil(length / 0.5f).toInt())
    return (0..steps).any { i ->
        val f = i.toFloat() / steps
        touches(shaft.x0 + (shaft.x1 - shaft.x0) * f, shaft.y0 + (shaft.y1 - shaft.y0) * f, HodographShaft.HALF_WIDTH)
    }
}

/** One of the frame's words, centred on [x], [y] in dp at [size]. */
internal data class FrameWord(val x: Float, val y: Float, val text: String, val size: Float)

/** The frame's words where the drawing puts them: each ring's speed and the four compass points, north first. */
internal fun frameWords(hodograph: Hodograph, g: HodographGeometry, compass: List<String>, unit: String, locale: Locale) =
    buildList {
        for (ring in hodograph.ringStep..hodograph.rings step hodograph.ringStep) {
            val r = (ring.toDouble() / hodograph.rings * g.radius).toFloat()
            add(FrameWord(g.cx - r * 0.6f - 2f, g.cy - r * 0.8f, String.format(locale, "%d %s", ring, unit),
                HodographMarks.RING_LABEL_SIZE))
        }
        val reach = g.radius + 11f
        add(FrameWord(g.cx, g.cy - reach, compass[0], HodographMarks.COMPASS_SIZE))
        add(FrameWord(g.cx + reach, g.cy, compass[1], HodographMarks.COMPASS_SIZE))
        add(FrameWord(g.cx, g.cy + reach, compass[2], HodographMarks.COMPASS_SIZE))
        add(FrameWord(g.cx - reach, g.cy, compass[3], HodographMarks.COMPASS_SIZE))
    }

/**
 * The unit normal to the drawn path at [point], on the side away from the origin. Where the path runs straight at the
 * origin, or the point lies on it, the side away from the origin is ill defined and the label goes above.
 */
private fun outward(path: List<HodographPoint>, point: HodographPoint, g: HodographGeometry): Pair<Float, Float> {
    val after = path.indexOfFirst { it.at > point.at }
    val a = path.getOrNull(if (after <= 0) max(0, path.size - 2) else after - 1) ?: return 0f to -1f
    val b = path.getOrNull(if (after <= 0) path.size - 1 else after) ?: return 0f to -1f
    val tx = g.x(b.east) - g.x(a.east)
    val ty = g.y(b.north) - g.y(a.north)
    val length = hypot(tx, ty)
    if (length < 1e-3f) return 0f to -1f
    var nx = -ty / length
    var ny = tx / length
    val rx = g.x(point.east) - g.cx
    val ry = g.y(point.north) - g.cy
    val along = nx * rx + ny * ry
    if (abs(along) < 1e-3f) { if (ny > 0) { nx = -nx; ny = -ny } } else if (along < 0) { nx = -nx; ny = -ny }
    return nx to ny
}
