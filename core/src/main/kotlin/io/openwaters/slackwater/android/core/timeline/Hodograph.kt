package io.openwaters.slackwater.android.core.timeline

import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.prediction.PredictionSeries
import io.openwaters.slackwater.android.core.station.SpeedUnitKind
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.*

/** The current vector at [at], in knots toward east and north. */
data class HodographPoint(val at: Instant, val east: Double, val north: Double) {
    val speed get() = hypot(east, north)
}

/** One of the strip's own instants where it falls on the path (current charts §10). */
data class HodographStop(val mark: ChartMark, val point: HodographPoint)

/**
 * A rotary station's water as a hodograph (current charts §10): the tip of the current vector traced over one cycle
 * around the selected instant on a compass frame, north up, with whole clock hours along it, the strip's own stops
 * where they fall on it, and the selected instant as a vector from the origin. It reads the strip's [ChartScene], so its
 * stops and window edges are the strip's: the circle crossings are the window's open and close marks, because windows
 * are measured on the full speed, and a major-axis crossing is no stop in either view.
 */
class Hodograph private constructor(
    val path: List<HodographPoint>,
    val hours: List<HodographPoint>,
    val stops: List<HodographStop>,
    /** Where the person's alerts fall on the path, as the strip marks them. */
    val alerts: List<HodographPoint>,
    /**
     * The strip's own slack windows that touch the cycle, start to end. The path is blue inside them, so it turns blue
     * exactly where the strip does, at the window's edges on the circle, and a brief dip the strip doesn't count as a
     * window stays on the ramp.
     */
    val windows: List<Pair<Instant, Instant>>,
    val selected: HodographPoint,
    /** The comfort current in knots, the threshold circle's radius, or 0 for none. */
    val threshold: Double,
    /** The outer ring, in whole units of the reader's speed unit. */
    val rings: Int,
    /** How many whole units apart the rings are drawn. */
    val ringStep: Int,
    val perKnot: Double,
) {
    /** The outer ring's radius in knots, which the drawing maps to its radius. */
    val extentKnots get() = rings / perKnot

    /**
     * This hodograph with its selected vector at [east], [north] knots: the lead's exact reading, so the arrow and the
     * words above it agree once the model has been read.
     */
    fun withSelected(east: Double, north: Double) =
        Hodograph(path, hours, stops, alerts, windows, HodographPoint(selected.at, east, north), threshold, rings, ringStep, perKnot)

    /**
     * The instant on the path nearest to [east], [north] in knots, interpolated along the segment it falls on, and its
     * distance there in knots. The cycle's two ends lie at the selection's own phase, so among points within
     * [tolerance] of the nearest the one closest in time to the selection wins, and a tap on the tip stays there.
     */
    fun nearest(east: Double, north: Double, tolerance: Double = 0.0): Pair<HodographPoint, Double>? {
        val candidates = path.zipWithNext { a, b ->
            val dx = b.east - a.east
            val dy = b.north - a.north
            val length = dx * dx + dy * dy
            val f = if (length == 0.0) 0.0 else (((east - a.east) * dx + (north - a.north) * dy) / length).coerceIn(0.0, 1.0)
            val at = a.at.plusMillis((Duration.between(a.at, b.at).toMillis() * f).roundToLong())
            val point = HodographPoint(at, a.east + dx * f, a.north + dy * f)
            point to hypot(point.east - east, point.north - north)
        }.ifEmpty { path.map { it to hypot(it.east - east, it.north - north) } }
        val best = candidates.minByOrNull { it.second } ?: return null
        // Another pass of the path, an hour or more from the nearest point, only wins a near-tie by lying closer in
        // time to the selection; along one pass the nearest point stands.
        val rival = candidates.filter {
            it.second <= best.second + tolerance && Duration.between(it.first.at, best.first.at).abs() >= Duration.ofHours(1)
        }.minByOrNull { Duration.between(it.first.at, selected.at).abs() } ?: return best
        val bestGap = Duration.between(best.first.at, selected.at).abs()
        return if (Duration.between(rival.first.at, selected.at).abs() < bestGap) rival else best
    }

    companion object {
        /** One semidiurnal cycle, M2's period rounded to the minute, centred on the selection. */
        val CYCLE: Duration = Duration.ofMinutes(745)

        /**
         * The hodograph for the scene's current at [selected], or null for a scene that is not a current, or whose
         * vector is unknown there. Its rings fit [peakKnots], the fastest water the caller has held for this station,
         * so they hold still while the selection moves and new weeks load; without it, the scene's loaded series.
         */
        fun of(
            scene: ChartScene, selected: Instant, zone: ZoneId, threshold: Double, unit: SpeedUnitKind,
            alerts: List<Instant> = emptyList(), peakKnots: Double? = null,
        ): Hodograph? {
            val series = scene.series as? PredictionSeries.Current ?: return null
            val points = series.points
            val here = vector(points, selected) ?: return null
            val start = selected.minus(CYCLE.dividedBy(2))
            val end = selected.plus(CYCLE.dividedBy(2))
            val path = buildList {
                vector(points, start)?.let(::add)
                for (p in points) if (p.time > start && p.time < end) p.vector()?.let(::add)
                vector(points, end)?.let(::add)
            }
            val local = start.atZone(zone)
            val firstHour = local.truncatedTo(ChronoUnit.HOURS).let { if (it.toInstant() < start) it.plusHours(1) else it }
            val hours = generateSequence(firstHour) { it.plusHours(1) }
                .map { it.toInstant() }.takeWhile { it <= end }.mapNotNull { vector(points, it) }.toList()
            val stops = scene.water.filter { it.at >= start && it.at <= end }
                .mapNotNull { mark -> vector(points, mark.at)?.let { HodographStop(mark, it) } }
            val marked = alerts.filter { it >= start && it <= end }.mapNotNull { vector(points, it) }
            val windows = scene.windows.filter { it.end >= start && it.start <= end }.map { it.start to it.end }
            val peak = maxOf(peakKnots ?: points.maxOfOrNull { it.magnitudeKnots } ?: 0.0, threshold)
            val whole = max(1, ceil(peak * unit.perKnot - 1e-9).toInt())
            val step = listOf(1, 2, 5, 10, 20, 50).first { whole <= it * 6 }
            val rings = ((whole + step - 1) / step) * step
            return Hodograph(path, hours, stops, marked, windows, here, threshold, rings, step, unit.perKnot)
        }


        private fun CurrentPoint.vector(): HodographPoint? {
            val direction = directionDegrees
            if (direction == null) return if (magnitudeKnots < 1e-6) HodographPoint(time, 0.0, 0.0) else null
            val radians = Math.toRadians(direction)
            return HodographPoint(time, magnitudeKnots * sin(radians), magnitudeKnots * cos(radians))
        }

        /** The vector at [at], each component interpolated between its neighbouring samples. */
        fun vector(points: List<CurrentPoint>, at: Instant): HodographPoint? {
            val index = points.binarySearchBy(at) { it.time }
            if (index >= 0) return points[index].vector()
            val i = -index - 1
            if (i !in 1 until points.size) return null
            val a = points[i - 1].vector() ?: return null
            val b = points[i].vector() ?: return null
            val f = Duration.between(a.at, at).toMillis().toDouble() / Duration.between(a.at, b.at).toMillis()
            return HodographPoint(at, a.east + (b.east - a.east) * f, a.north + (b.north - a.north) * f)
        }
    }
}
