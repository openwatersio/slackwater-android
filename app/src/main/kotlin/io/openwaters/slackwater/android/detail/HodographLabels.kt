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
 * Where the hodograph's hour labels go, and what they must stay clear of: every mark on the path and every word of the
 * frame. Tests read it from the drawing's semantics.
 */
internal class HodographLayout(val labels: List<HourLabel>, val marks: List<HodographMark>, val frame: List<LabelBox>)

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
    const val LABEL_HALF_HEIGHT = 7f
    const val RING_LABEL_SIZE = 9f
    const val COMPASS_SIZE = 11f
}

/**
 * Lays out the whole clock hours along the path (current charts §10). Each label sits [HodographMarks.LABEL_OFFSET] off
 * the path on the side away from the origin, or on the other side when that one would cover a mark, a frame label or an
 * earlier label, and is dropped only when both sides would. One cycle runs past twelve hours, so on a 12-hour clock the
 * hour at both ends can read the same: the hours nearer the selection are placed first, and a number already drawn is
 * not drawn again. [measure] gives a text's width in dp at a size.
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
    val hour = DateTimeFormatter.ofPattern(if (clock24) "H" else "h", locale)
    val placed = mutableListOf<HourLabel>()
    for (point in hodograph.hours.sortedBy { Duration.between(it.at, hodograph.selected.at).abs() }) {
        val text = hour.format(point.at.atZone(zone))
        if (placed.any { it.text == text }) continue
        val x = g.x(point.east); val y = g.y(point.north)
        val (nx, ny) = outward(hodograph.path, point, g)
        val half = measure(text, HodographMarks.LABEL_SIZE) / 2 + 1f
        val label = listOf(1f, -1f).map { side ->
            val lx = x + nx * side * HodographMarks.LABEL_OFFSET
            val ly = y + ny * side * HodographMarks.LABEL_OFFSET
            HourLabel(text, lx, ly, LabelBox(lx - half, ly - HodographMarks.LABEL_HALF_HEIGHT, lx + half,
                ly + HodographMarks.LABEL_HALF_HEIGHT))
        }.firstOrNull { (_, _, _, box) ->
            box.left >= 0 && box.right <= width && marks.none { box.touches(it.x, it.y, it.radius) } &&
                frame.none { box.intersects(it) } && placed.none { box.intersects(it.box) }
        } ?: continue
        placed += label
    }
    return HodographLayout(placed, marks, frame)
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
