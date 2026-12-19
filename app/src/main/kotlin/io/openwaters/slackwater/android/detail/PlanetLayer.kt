package io.openwaters.slackwater.android.detail

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import androidx.compose.ui.zIndex
import io.openwaters.almanac.Planet
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.timeline.*
import kotlin.math.hypot

private fun Planet.nameResource() = when (this) {
    Planet.MERCURY -> R.string.planet_mercury
    Planet.VENUS -> R.string.planet_venus
    Planet.MARS -> R.string.planet_mars
    Planet.JUPITER -> R.string.planet_jupiter
    Planet.SATURN -> R.string.planet_saturn
    else -> error("Unexpected sky planet $this")
}

private fun PlanetMark.bounds() = Rect(Offset(x, y), radius)

// Header children live in a row or column directly inside the scrolling page.
// Keep their bounds in page pixels so scrolling moves them and the sky together.
internal class SkyHeader {
    private val areas = mutableStateMapOf<String, Rect>()

    @Composable
    fun area(key: String): Modifier {
        DisposableEffect(key) { onDispose { areas.remove(key) } }
        return Modifier.onPlaced { child ->
            val parent = child.parentLayoutCoordinates ?: return@onPlaced
            areas[key] = Rect(parent.positionInParent() + child.positionInParent(), child.size.toSize())
        }
    }

    fun bounds(unit: Float, inset: Float, rise: Float) = areas.values.map {
        Rect(it.left / unit + inset, it.top / unit - rise, it.right / unit + inset, it.bottom / unit - rise)
    }
}

@Composable
internal fun BoxScope.PlanetLayer(
    sky: SkyFrame, width: Float, horizon: Float, chrome: List<Rect>,
    showNames: Boolean, rise: Float = 0f, bottom: Float = horizon - SKY_OVERLAP
) {
    val unit = LocalDensity.current.density
    val reserved = chrome.filterNot { it.isEmpty }
    val moon = Offset(sky.moon.centerX(width, 11f), horizon - 3 * sky.moon.altitude.toFloat())
    val marks = sky.planets.mapNotNull { planet ->
        val mark = planet.mark(width, horizon, sky.moon, rise) ?: return@mapNotNull null
        if (mark.bounds().bottom > bottom) return@mapNotNull null
        val edge = reserved.filter { it.overlaps(mark.bounds()) }.maxOfOrNull { it.bottom }
            ?: return@mapNotNull mark
        val moved = mark.copy(y = edge + mark.radius + 0.5f)
        moved.takeIf {
            it.y - mark.y <= 2 * it.radius + 4 && it.bounds().bottom <= bottom &&
                reserved.none { rect -> rect.overlaps(it.bounds()) } &&
                hypot(it.x - moon.x, it.y - moon.y) >= 11 + it.radius
        }
    }
    val names = marks.map { stringResource(it.id.nameResource()) }
    val pen = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        isFakeBoldText = true
    } }
    Canvas(Modifier.fillMaxSize()) {
        for (mark in marks) drawCircle(Color.White, mark.radius * unit, Offset(mark.x, mark.y) * unit, mark.opacity)
        if (!showNames) return@Canvas
        val occupied = (reserved + marks.map { it.bounds() } + Rect(moon, 11f) +
            Rect(Offset(sky.sun.centerX(width, 8f), horizon - 3 * sky.sun.altitude.toFloat()), 8f))
            .map { it.inflate(2f) }.toMutableList()
        pen.textSize = 11.sp.toPx()
        val metrics = pen.fontMetrics
        val h = (metrics.bottom - metrics.top) / unit
        for ((index, mark) in marks.withIndex()) {
            val name = names[index]
            val w = pen.measureText(name) / unit
            val gap = mark.radius + 4
            val x = maxOf(4f, minOf(mark.x - w / 2, width - 4 - w))
            val y = maxOf(4 - rise, minOf(mark.y, bottom - 4 - h))
            fun box(left: Float, top: Float) = Rect(left, top, left + w, top + h)
            val frame = listOf(box(x, mark.y + gap), box(mark.x + gap, y),
                box(mark.x - gap - w, y), box(x, mark.y - gap - h)).firstOrNull { candidate ->
                candidate.left >= 4 && candidate.right <= width - 4 &&
                    candidate.top >= 4 - rise && candidate.bottom <= bottom - 4 && occupied.none { it.overlaps(candidate) }
            } ?: continue
            occupied.add(frame.inflate(2f))
            drawContext.canvas.nativeCanvas.drawText(name, frame.left * unit, frame.top * unit - metrics.top, pen)
        }
    }
    for ((index, mark) in marks.withIndex()) {
        // Android prunes nodes behind the full-size interactive plot. Only the non-interactive
        // accessibility target goes above it. The painted point stays behind the plot.
        Box(Modifier.zIndex(1f).align(AbsoluteAlignment.TopLeft).absoluteOffset((mark.x - 6).dp, (mark.y - 6).dp).size(12.dp)
            .semantics { contentDescription = names[index] })
    }
}
