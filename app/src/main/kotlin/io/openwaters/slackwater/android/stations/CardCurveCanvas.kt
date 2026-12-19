package io.openwaters.slackwater.android.stations

import io.openwaters.slackwater.TidePoint
import android.text.format.DateFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import io.openwaters.slackwater.android.core.map.speedThreadArgb
import io.openwaters.slackwater.android.core.station.CardCurve
import io.openwaters.slackwater.android.core.station.CardCurveStyle
import io.openwaters.slackwater.android.core.station.CurveExtreme
import io.openwaters.slackwater.android.core.station.CurveRun
import io.openwaters.slackwater.android.core.station.HangingReading
import io.openwaters.slackwater.android.core.station.InkBox
import io.openwaters.slackwater.android.core.station.InkSize
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

// List §6.4 colours: a tide line in sky blue, a current in yellow outside its slack windows and blue inside, slack
// in go green, tide highs teal and lows amber. A current's flood fill and speed thread follow current charts §15.1
// and iOS `CurveDrawing.zeroFill` and `currentLine`.
private val GraphLine = Color(0xFF38BDF8)
private val CurrentLine = Color(0xFFF5C96B)
private val GoGreen = Color(0xFF88B868)
private val GraphHigh = Color(0xFF2DD4BF)
private val GraphLow = Color(0xFFFBBF24)
private val Uncertain = Color(0xFFEF6F4A)
private const val PAST_LINE_OPACITY = 0.35f
private const val FILL_OPACITY = 0.18f
/** A current's flood fill at its strongest, where it starts to fade toward the zero line. */
private const val CURRENT_FILL_OPACITY = 0.5f
private const val SPEED_THREAD_DP = 2f
/** iOS `CurveStyle.haloGap`: the clearance the yellow line leaves beyond a window or slack run's round end. */
private const val HALO_GAP_DP = 2.5f
private const val LINE_WIDTH_DP = 2.5f
private const val RUN_WIDTH_DP = 3.5f
private const val NOW_DOT_DP = 7f
private const val TIME_FONT_SP = 10f
private const val VALUE_FONT_SP = 14f
private const val GLYPH_FONT_SP = 12f
/** The axis row's centre above the canvas bottom, and the clear strip below the plot it sits in. */
private const val TIME_BASELINE_DP = 10f
private const val TIME_LABEL_SPACE_DP = 6f

internal fun axisTimeColor(axisInk: CardCurve.AxisInk?, ink: Color): Color = when (axisInk) {
    CardCurve.AxisInk.HIGH -> GraphHigh
    CardCurve.AxisInk.LOW -> GraphLow
    CardCurve.AxisInk.SLACK -> GoGreen
    null -> ink
}

/** The station's clock in the reader's locale, as the card's times print. */
fun cardTimeFormatter(locale: Locale, zone: ZoneId): DateTimeFormatter =
    DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "jm"), locale).withZone(zone)

/**
 * Draws [curve] behind a card's text: the line with its past faded, tide turns as dots with hanging readings, a
 * current's slack windows and slack strokes, a derived gate's slack dots, thinned axis times and the now dot.
 * [valueText] formats an extreme's printed number; null prints only its pointer.
 */
@Composable
fun CardCurveCanvas(
    curve: CardCurve,
    zone: ZoneId,
    approximate: Boolean,
    valueText: (CurveExtreme) -> String?,
    ink: Color,
    modifier: Modifier = Modifier,
    showAnnotations: Boolean = true,
) {
    val measurer = rememberTextMeasurer()
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale, zone) { cardTimeFormatter(locale, zone) }
    Canvas(modifier.fillMaxSize()) {
        drawCurve(curve, measurer, formatter, approximate, valueText, ink, showAnnotations)
    }
}

private fun TextLayoutResult.inkSize() = InkSize(size.width.toFloat(), size.height.toFloat())

internal fun DrawScope.drawCurve(
    curve: CardCurve,
    measurer: TextMeasurer,
    formatter: DateTimeFormatter,
    approximate: Boolean,
    valueText: (CurveExtreme) -> String?,
    ink: Color,
    showAnnotations: Boolean = true,
    live: List<TidePoint> = emptyList(),
    annotationBackground: Color = Color.Unspecified,
) {
    if (curve.samples.size < 2 || size.width <= 0f) return
    val dp = density
    val spanMillis = Duration.between(curve.start, curve.end).toMillis().toFloat()
    val widthPx = size.width
    val dpPerHour = widthPx / dp / (spanMillis / 3_600_000f)
    val widget = annotationBackground != Color.Unspecified
    val timeStyle = TextStyle(fontSize = TIME_FONT_SP.sp, fontWeight = FontWeight.Medium)
    val candidates = if (showAnnotations) curve.axisMoments(dpPerHour) else emptyList()
    fun timeInset(height: Int) = if (widget) maxOf(TIME_BASELINE_DP * dp, height / 2f) else TIME_BASELINE_DP * dp
    // Leave room for slack times beside the ebb, keeping at least two marker diameters for the plot.
    val timeRow = if (widget && curve.includesZero) candidates.maxOfOrNull {
        val height = measurer.measure(formatter.format(it), timeStyle).size.height
        timeInset(height) + height / 2f
    } else null
    val originalHeight = (size.height - TIME_LABEL_SPACE_DP * dp).coerceAtLeast(0f)
    val plotHeight = when {
        !showAnnotations -> size.height
        timeRow != null && size.height - timeRow >= 2 * (NOW_DOT_DP + 2) * dp -> size.height - timeRow
        else -> originalHeight
    }
    val padding = (curve.domain.endInclusive - curve.domain.start) * CardCurveStyle.DOMAIN_PAD_FRACTION
    val lo = live.minOfOrNull { it.heightMetres }?.let { minOf(curve.domain.start, it - padding) } ?: curve.domain.start
    val hi = live.maxOfOrNull { it.heightMetres }?.let { maxOf(curve.domain.endInclusive, it + padding) } ?: curve.domain.endInclusive
    fun x(t: Instant) = Duration.between(curve.start, t).toMillis() / spanMillis * widthPx
    fun y(v: Double, height: Float = plotHeight) = (height * (1 - (v - lo) / (hi - lo))).toFloat()
    val nowX = x(curve.now)

    fun pathOver(from: Instant, to: Instant): Path = Path().apply {
        moveTo(x(from), y(curve.valueAt(from)))
        for (s in curve.samples) if (s.time > from && s.time < to) lineTo(x(s.time), y(s.value))
        lineTo(x(to), y(curve.valueAt(to)))
    }
    val line = pathOver(curve.samples.first().time, curve.samples.last().time)

    // The past is context: everything left of now is drawn at reduced strength.
    fun split(draw: DrawScope.(past: Boolean) -> Unit) {
        clipRect(right = nowX) { draw(true) }
        clipRect(left = nowX) { draw(false) }
    }

    // The area under the curve, closed to the zero line for a current and to the bottom for a tide.
    val baseY = if (curve.includesZero) y(0.0) else size.height
    val area = Path().apply {
        addPath(line)
        lineTo(x(curve.samples.last().time), baseY)
        lineTo(x(curve.samples.first().time), baseY)
        close()
    }
    val lineColor = if (curve.includesZero && !curve.schematic) CurrentLine else GraphLine
    if (curve.includesZero) {
        // A current fills only its flood side, in graph blue fading to clear at slack: below the zero line the area
        // lies over the ebb, where a tide chart never fills. The fade spans the larger half of the plot, so its rate
        // does not depend on how strong the flood is against the ebb.
        val half = maxOf(baseY, plotHeight - baseY)
        clipRect(bottom = baseY) {
            drawPath(area, Brush.verticalGradient(0f to GraphLine.copy(alpha = CURRENT_FILL_OPACITY), 1f to GraphLine.copy(alpha = 0f),
                startY = baseY - half, endY = baseY))
        }
    } else drawPath(area, lineColor.copy(alpha = FILL_OPACITY))
    if (curve.includesZero || (lo < 0 && 0 < hi)) {
        drawLine(ink.copy(alpha = 0.35f), Offset(0f, y(0.0)), Offset(widthPx, y(0.0)), strokeWidth = dp,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(dp, 3 * dp)))
    }
    // Slack windows as blue runs over the yellow line, and slack as a short green stroke centred on its zero.
    val measured = curve.includesZero && !curve.schematic
    val windows = if (measured) curve.drawnWindows(dpPerHour) else emptyList()
    val halfStroke = Duration.ofMillis((CardCurveStyle.SHORTEST_SLACK_STROKE / dpPerHour / 2 * 3_600_000).toLong())
    val strokes = if (measured) curve.slacks.map { CurveRun(it.minus(halfStroke), it.plus(halfStroke)) } else emptyList()
    // The yellow line and its thread stop short of every window and slack run, past its round end by iOS's halo gap,
    // so neither shows through a run faded into the past and yellow never touches the run's colour.
    val clearance = (RUN_WIDTH_DP / 2 + HALO_GAP_DP) * dp
    val runBands = Path().apply {
        for (run in windows + strokes) addRect(Rect(x(run.start) - clearance, 0f, x(run.end) + clearance, size.height))
    }
    fun DrawScope.offRuns(draw: DrawScope.() -> Unit) =
        if (windows.isEmpty() && strokes.isEmpty()) draw() else clipPath(runBands, ClipOp.Difference) { draw() }
    split { past -> offRuns { drawPath(line, lineColor.copy(alpha = if (past) PAST_LINE_OPACITY else 1f), style = Stroke(LINE_WIDTH_DP * dp, cap = StrokeCap.Round)) } }
    // The speed thread: the absolute speed ramp down the middle of the current line, so a strong run shows orange to
    // red. It is clear at slack.
    if (measured) {
        val stops = curve.samples.map { (x(it.time) / widthPx).coerceIn(0f, 1f) to Color(speedThreadArgb(it.value)) }
        if (stops.size >= 2) {
            val thread = Brush.horizontalGradient(*stops.toTypedArray(), startX = 0f, endX = widthPx)
            split { past -> offRuns { drawPath(line, thread, alpha = if (past) PAST_LINE_OPACITY else 1f, style = Stroke(SPEED_THREAD_DP * dp, cap = StrokeCap.Round)) } }
        }
    }
    if (measured) {
        split { past ->
            val alpha = if (past) PAST_LINE_OPACITY else 1f
            for (run in windows) drawPath(pathOver(run.start, run.end), GraphLine.copy(alpha = alpha), style = Stroke(RUN_WIDTH_DP * dp, cap = StrokeCap.Round))
            for (run in strokes) drawPath(pathOver(run.start, run.end), GoGreen.copy(alpha = alpha), style = Stroke(RUN_WIDTH_DP * dp, cap = StrokeCap.Round))
        }
    }

    if (!showAnnotations) return

    // Axis times, thinned so they clear both edges and each other, each in its turn's ink.
    // Thinned by the widest time as it will actually print, so large text never overlaps or clips.
    val widest = candidates.maxOfOrNull { measurer.measure(formatter.format(it), timeStyle).size.width }?.let { it / dp + 4f } ?: 0f
    // The same edge the thinning keeps, so a window whose opening cannot print names its slack instead.
    val edge = maxOf(CardCurveStyle.AXIS_EDGE_MARGIN, widest / 2)
    val printableFrom = curve.start.plusMillis((edge * dp / widthPx * spanMillis).toLong())
    val moments = curve.axisMoments(dpPerHour, printableFrom)
    val claimFrom = if (curve.axisTimesAreTurns) curve.now else null
    // A widget's opaque time backing must clear the trace and dots, even between sparse samples.
    fun coversGraph(box: InkBox): Boolean {
        val radius = CardCurveStyle.DOT_RADIUS * dp
        val span = (box.left - radius)..(box.right + radius)
        if (curve.schematic && y(0.0) + radius >= box.top && curve.slacks.any { x(it) in span }) return true
        if (curve.extremes.any { it.kind == CurveExtreme.Kind.TIDE && x(it.time) in span && y(it.value) + radius >= box.top }) return true
        val observation = live.lastOrNull()
        val markerRadius = (NOW_DOT_DP / 2 + if (observation == null) 1 else 0) * dp
        val markerX = observation?.let { x(it.time) } ?: nowX
        val markerY = y(observation?.heightMetres ?: curve.valueAt(curve.now))
        if (markerX in (box.left - markerRadius)..(box.right + markerRadius) && markerY + markerRadius >= box.top) return true

        val stroke = (if (measured) RUN_WIDTH_DP else LINE_WIDTH_DP) * dp / 2
        val left = box.left - stroke
        val right = box.right + stroke
        val limit = box.top - stroke
        fun crosses(ax: Float, ay: Float, bx: Float, by: Float): Boolean {
            if (bx < left || ax > right || maxOf(ay, by) < limit) return false
            if (bx == ax) return true
            // The lower end of the segment clipped to the label's width is closest to the text.
            val edge = if (by > ay) minOf(bx, right) else maxOf(ax, left)
            return ay + (by - ay) * ((edge - ax) / (bx - ax)) >= limit
        }
        for (i in 1 until curve.samples.size) {
            val a = curve.samples[i - 1]
            val b = curve.samples[i]
            if (crosses(x(a.time), y(a.value), x(b.time), y(b.value))) return true
        }
        for (i in 1 until live.size) {
            val a = live[i - 1]
            val b = live[i]
            if (crosses(x(a.time), y(a.heightMetres), x(b.time), y(b.heightMetres))) return true
        }
        return false
    }
    fun timeBox(time: Instant, layout: TextLayoutResult): InkBox {
        val inset = timeInset(layout.size.height)
        return layout.inkSize().boxAt(x(time), size.height - inset)
    }
    // A time that cannot print must not claim space ahead of a neighbour that fits.
    val printable = if (!widget) moments else moments.filterNot { time ->
        coversGraph(timeBox(time, measurer.measure(formatter.format(time), timeStyle)))
    }
    val kept = CardCurve.thinAxisMoments(printable, { x(it) / dp }, widthPx / dp, minGap = widest, claimFrom = claimFrom)
    val timeInk = mutableListOf<InkBox>()
    for (time in kept) {
        val fade = if (time < curve.now) CardCurveStyle.PAST_FADE else 1f
        val color = axisTimeColor(curve.axisInk(time), ink).copy(alpha = fade)
        val layout = measurer.measure(formatter.format(time), timeStyle.copy(color = color, background = annotationBackground))
        val box = timeBox(time, layout)
        drawText(layout, topLeft = Offset(box.left, box.top))
        timeInk += box
    }

    // Extremes: a tide turn gets a dot; every extreme gets a hanging reading unless it would leave the card or
    // land on an axis time or on a reading that claimed the space first.
    val valueStyle = TextStyle(background = annotationBackground, fontSize = VALUE_FONT_SP.sp, fontWeight = FontWeight.SemiBold)
    val glyphStyle = TextStyle(background = annotationBackground, fontSize = GLYPH_FONT_SP.sp, fontWeight = FontWeight.Bold)
    fun fade(extreme: CurveExtreme) = if (extreme.time < curve.now) CardCurveStyle.PAST_FADE else 1f
    fun tint(extreme: CurveExtreme) = (if (extreme.high) GraphHigh else GraphLow).copy(alpha = fade(extreme))
    // Every dot before any reading: readings are not drawn in time order, and a reading reads better over a
    // neighbour's dot than under it.
    for (extreme in curve.extremes) {
        if (extreme.kind != CurveExtreme.Kind.TIDE) continue
        drawCircle(tint(extreme), CardCurveStyle.DOT_RADIUS * dp, Offset(x(extreme.time), y(extreme.value)))
    }
    val readings = mutableMapOf<HangingReading, () -> Unit>()
    for (extreme in curve.extremes) {
        val readingInk = (if (approximate) Uncertain else ink).copy(alpha = fade(extreme))
        val dot = Offset(x(extreme.time), y(extreme.value))
        val value = valueText(extreme)?.let { measurer.measure(it, valueStyle.copy(color = readingInk)) }
        // A reading that would reach past either edge (a wide value at large text) keeps only its dot and time.
        val margin = maxOf(CardCurveStyle.LABEL_EDGE_MARGIN * dp, (value?.size?.width ?: 0) / 2f + 4 * dp)
        if (dot.x < margin || dot.x > widthPx - margin) continue
        // Reserving a time row must not flip peak arrows outside the graph. Check actual bounds below.
        val toward = CardCurve.hangToward(y(extreme.value, originalHeight) / dp, extreme.high, originalHeight / dp)
        val glyphText = when (extreme.kind) {
            CurveExtreme.Kind.TIDE -> if (extreme.high) "⤒" else "⤓"
            CurveExtreme.Kind.CURRENT -> if (extreme.setDegrees != null) "↑" else null
            CurveExtreme.Kind.DERIVED -> if (extreme.flood == true) "→" else "←"
        }
        val glyphColor = if (extreme.kind == CurveExtreme.Kind.TIDE) tint(extreme) else readingInk
        val glyph = glyphText?.let { measurer.measure(it, glyphStyle.copy(color = glyphColor)) }
        val rotation = if (extreme.kind == CurveExtreme.Kind.CURRENT) extreme.setDegrees?.toFloat() ?: 0f else 0f
        val (defaultGlyphY, defaultValueY) = CardCurve.hangCentres(dot.y, toward, dp)
        var glyphY = defaultGlyphY
        var valueY = defaultValueY
        val glyphSize = glyph?.inkSize()
        val valueSize = value?.inkSize()
        val boxes = if (annotationBackground != Color.Unspecified && glyphSize != null) {
            // The backing rotates with the arrow. Reserve its full extent before placing the speed.
            val angle = Math.toRadians(rotation.toDouble())
            val c = abs(cos(angle)).toFloat()
            val s = abs(sin(angle)).toFloat()
            val rotated = InkSize(glyphSize.width * c + glyphSize.height * s, glyphSize.width * s + glyphSize.height * c)
            val arrowOffset = maxOf(abs(defaultGlyphY - dot.y), rotated.height / 2 + dp)
            glyphY = dot.y + toward * arrowOffset
            if (valueSize != null) {
                val gap = (rotated.height + valueSize.height) / 2 + dp
                valueY = dot.y + toward * maxOf(abs(defaultValueY - dot.y), arrowOffset + gap)
            }
            listOfNotNull(rotated.boxAt(dot.x, glyphY), valueSize?.boxAt(dot.x, valueY))
        } else {
            CardCurve.hangingInk(dot.x, dot.y, toward, glyphSize, valueSize, dp)
        }
        val glyphCentre = Offset(dot.x, glyphY)
        val valueCentre = Offset(dot.x, valueY)
        // An enlarged axis label can reach even an upward arrow. Keep only a current’s set arrow
        // when the speed would cover a time or run off a short widget.
        fun fits(box: InkBox) = box.top >= 0 && box.bottom <= size.height &&
            box.left >= 0 && box.right <= size.width && timeInk.none(box::overlaps)
        val visible = if (annotationBackground == Color.Unspecified) boxes else boxes.takeWhile(::fits)
        if (visible.isEmpty() || (visible.size < boxes.size && extreme.kind != CurveExtreme.Kind.CURRENT)) continue
        readings[HangingReading(extreme.time, toward, visible)] = {
            glyph?.let {
                val topLeft = glyphCentre - Offset(it.size.width / 2f, it.size.height / 2f)
                rotate(rotation, pivot = glyphCentre) { drawText(it, topLeft = topLeft) }
            }
            if (visible.size == boxes.size) value?.let { drawText(it, topLeft = valueCentre - Offset(it.size.width / 2f, it.size.height / 2f)) }
        }
    }
    for (reading in CardCurve.printedReadings(readings.keys.toList(), curve.now, timeInk)) readings.getValue(reading)()

    // A schematic shape has no speed to run a slack along, so its slack is a green dot on the zero line.
    if (curve.schematic) for (slack in curve.slacks) drawCircle(GoGreen, CardCurveStyle.DOT_RADIUS * dp, Offset(x(slack), y(0.0)))

    if (live.isNotEmpty()) {
        val trace = Path().apply {
            moveTo(x(live.first().time), y(live.first().heightMetres))
            for (point in live.drop(1)) lineTo(x(point.time), y(point.heightMetres))
        }
        drawPath(trace, Color.White, style = Stroke(2.5f * dp, cap = StrokeCap.Round))
        drawCircle(Color.White, NOW_DOT_DP / 2 * dp, Offset(x(live.last().time), y(live.last().heightMetres)))
        return
    }

    // The now dot rides the curve, so it is left out where the drawn line does not reach now.
    if (curve.now >= curve.samples.first().time && curve.now <= curve.samples.last().time) {
        val nowAt = Offset(nowX, y(curve.valueAt(curve.now)))
        drawCircle(ink, NOW_DOT_DP / 2 * dp + dp, nowAt)
        drawCircle(lineColor, NOW_DOT_DP / 2 * dp, nowAt)
    }
}

/**
 * The data-free placeholder a waiting Canadian card shows at its full height, so the list does not jump when the
 * predictions arrive: a wave and three capsules.
 */
@Composable
fun CardCurveSkeleton(ink: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxSize()) {
        val dp = density
        val tone = ink.copy(alpha = 0.12f)
        val mid = (size.height - TIME_LABEL_SPACE_DP * dp) * 0.55f
        val wave = Path().apply {
            moveTo(0f, mid)
            val steps = 48
            for (i in 1..steps) {
                val f = i / steps.toFloat()
                lineTo(f * size.width, mid - kotlin.math.sin(f * 4 * Math.PI).toFloat() * size.height * 0.18f)
            }
        }
        drawPath(wave, tone, style = Stroke(LINE_WIDTH_DP * dp, cap = StrokeCap.Round))
        val capsule = Size(36 * dp, 8 * dp)
        for (i in 0 until 3) {
            val cx = size.width * (0.25f + 0.25f * i)
            drawRoundRect(tone, Offset(cx - capsule.width / 2, size.height - TIME_BASELINE_DP * dp - capsule.height / 2), capsule, CornerRadius(capsule.height / 2))
        }
    }
}
