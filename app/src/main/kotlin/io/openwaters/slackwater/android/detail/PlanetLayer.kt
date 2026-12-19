package io.openwaters.slackwater.android.detail

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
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

@Composable
internal fun PlanetLayer(
    sky: SkyFrame, width: Float, horizon: Float, lead: IntSize, controls: List<Rect>,
    showNames: Boolean
) {
    val unit = LocalDensity.current.density
    val half = lead.width / unit / 2
    val chrome = controls + Rect(width / 2 - half, 0f, width / 2 + half, lead.height / unit)
    val moon = Offset(sky.moon.centerX(width, 11f), horizon - 3 * sky.moon.altitude.toFloat())
    val marks = sky.planets.mapNotNull { planet ->
        val mark = planet.mark(width, horizon, sky.moon) ?: return@mapNotNull null
        val edge = chrome.filter { it.overlaps(mark.bounds()) }.maxOfOrNull { it.bottom }
            ?: return@mapNotNull mark
        val moved = mark.copy(y = edge + mark.radius + 0.5f)
        moved.takeIf {
            it.y - mark.y <= 2 * it.radius + 4 && it.bounds().bottom <= horizon &&
                chrome.none { rect -> rect.overlaps(it.bounds()) } &&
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
        val occupied = (chrome + marks.map { it.bounds() } + Rect(moon, 11f) +
            Rect(Offset(sky.sun.centerX(width, 8f), horizon - 3 * sky.sun.altitude.toFloat()), 8f))
            .map { it.inflate(2f) }.toMutableList()
        pen.textSize = 11.sp.toPx()
        val metrics = pen.fontMetrics
        val h = (metrics.bottom - metrics.top) / unit
        for ((index, mark) in marks.withIndex()) {
            val name = names[index]
            val w = pen.measureText(name) / unit
            val gap = mark.radius + 4
            val x = mark.x - w / 2
            val y = mark.y - h / 2
            fun box(left: Float, top: Float) = Rect(left, top, left + w, top + h)
            val frame = listOf(box(x, mark.y + gap), box(mark.x + gap, y),
                box(mark.x - gap - w, y), box(x, mark.y - gap - h)).firstOrNull { candidate ->
                candidate.left >= 4 && candidate.right <= width - 4 &&
                    candidate.top >= 4 && candidate.bottom <= horizon - 4 && occupied.none { it.overlaps(candidate) }
            } ?: continue
            occupied.add(frame.inflate(2f))
            drawContext.canvas.nativeCanvas.drawText(name, frame.left * unit, frame.top * unit - metrics.top, pen)
        }
    }
    for ((index, mark) in marks.withIndex()) {
        Box(Modifier.absoluteOffset((mark.x - 6).dp, (mark.y - 6).dp).size(12.dp)
            .semantics { contentDescription = names[index] })
    }
}
