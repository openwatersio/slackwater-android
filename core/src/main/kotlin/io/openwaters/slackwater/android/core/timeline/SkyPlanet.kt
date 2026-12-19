package io.openwaters.slackwater.android.core.timeline

import io.openwaters.almanac.Planet
import kotlin.math.*

// Scrubber §14, iOS DetailPieces.swift at 145381e. This estimates contrast on the chart.
internal fun planetOpacity(light: Double, altitude: Double, elongation: Double, magnitude: Double): Double {
    fun unit(value: Double) = value.coerceIn(0.0, 1.0)
    val limit = -5 + 9 * unit(-light / 12)
    return unit(-light / 3) * unit(altitude / 8) * unit((elongation - 5) / 10) * unit((limit - magnitude) / 2)
}

fun SkyBody.centerX(width: Float, radius: Float): Float {
    val px = (x * (width + 2 * radius) - radius).toFloat()
    if (!hold || altitude <= 0 || width < 4 * radius) return px
    val inset = radius * (3 * (altitude / 10).coerceAtMost(1.0) - 1).toFloat()
    return px.coerceIn(inset, width - inset)
}

// The water begins above the astronomical horizon (scrubber §14).
const val SKY_OVERLAP = 16f

data class PlanetMark(val id: Planet, val x: Float, val y: Float, val radius: Float, val opacity: Float)

data class SkyPlanet(val id: Planet, val body: SkyBody, val magnitude: Double, val opacity: Double) {
    fun mark(width: Float, horizon: Float, moon: SkyBody, rise: Float = 0f): PlanetMark? {
        val mx = moon.centerX(width, 11f)
        val my = horizon - 3 * moon.altitude
        var x = body.x * width
        var y = horizon - 3 * body.altitude
        var alpha = opacity
        if (moon.altitude > 0) {
            val delta = Math.toRadians(body.azimuth - moon.azimuth)
            val alt = Math.toRadians(body.altitude)
            val lunar = Math.toRadians(moon.altitude)
            val right = cos(alt) * sin(delta)
            val up = sin(alt) * cos(lunar) - cos(alt) * sin(lunar) * cos(delta)
            val forward = sin(alt) * sin(lunar) + cos(alt) * cos(lunar) * cos(delta)
            val separation = Math.toDegrees(atan2(hypot(right, up), forward))
            val edge = minOf(mx.toDouble(), (width - mx).toDouble(), my + rise + 11)
            val visible = min(edge / 10, moon.altitude / 5).coerceIn(0.0, 1.0)
            val weight = visible * ((36 - separation) / 12).coerceIn(0.0, 1.0)
            if (weight > 0) {
                val wide = atan2(y - my, x - mx)
                val observed = if (right == 0.0 && up == 0.0) -PI / 2 else atan2(-up, right)
                val dx = (1 - weight) * cos(wide) + weight * cos(observed)
                val dy = (1 - weight) * sin(wide) + weight * sin(observed)
                val length = hypot(dx, dy)
                // Opposing directions cancel halfway through the blend.
                alpha *= min(1.0, length / 0.35)
                if (alpha < 0.2) return null
                val gap = max(16.0, (1 - weight) * hypot(x - mx, y - my) + weight * separation * 3)
                x = mx + dx / length * gap
                y = my + dy / length * gap
            }
            if (hypot(x - mx, y - my) < 14) return null
        }
        if (x < 0 || x >= width || y < -rise || y >= horizon - SKY_OVERLAP) return null
        return PlanetMark(id, x.toFloat(), y.toFloat(), (2 - magnitude * 0.2).coerceIn(1.5, 3.0).toFloat(), alpha.toFloat())
    }
}
