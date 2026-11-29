package io.openwaters.slackwater.android.core.downloads

import io.openwaters.slackwater.CurrentPoint
import java.time.Duration
import java.time.Instant
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/** A measured speed whose direction is missing: the water's speed is known, its set and its flood-axis share are not. */
val CurrentPoint.isUnknownVector: Boolean get() = magnitudeIsKnown && directionDegrees == null && magnitudeKnots > 0

/**
 * A sample from a download saved before vectors were kept (CHS data model §4): its signed flood-axis speed alone, which
 * cannot establish the full speed or a true slack. A sample downloaded since has a direction, or a measured speed.
 */
val CurrentPoint.isAxisOnly: Boolean get() = directionDegrees == null && !magnitudeIsKnown

/** How far an official set may sit from a published bearing and still read as along it. */
const val BEARING_TOLERANCE_DEGREES = 1.0

private fun degreesApart(a: Double, b: Double) = abs(((a - b) % 360 + 540) % 360 - 180)

/**
 * A downloaded sample of [speed] knots setting [direction], with its share along the flood bearing. A set within
 * [BEARING_TOLERANCE_DEGREES] of the flood or ebb bearing takes that bearing before projecting: IWLS sets are whole
 * degrees, and on a reversing gate a reversal almost always swings 0° or 1° short of reciprocal (Sechelt Rapids 135° to
 * 314°, Arran Rapids 239° to 60°); one Quatsino Narrows reversal in a week swung 3° short, and keeps losing its slack
 * until the engine reads near-reciprocal reversals (openwatersio/slackwater#585). The engine reads a pair as a reversal
 * only when both samples lie on the axis; off it, the 1° leaves thousandths of a knot of cross-flow, which would deny a
 * real slack. Where the ebb bearing is not reciprocal to the flood (Dodd Narrows 355°/155°), an ebb sample still
 * projects onto the flood line.
 */
fun vectorPoint(time: Instant, speed: Double, direction: Double, flood: Double, ebb: Double): CurrentPoint {
    val set = when {
        degreesApart(direction, flood) <= BEARING_TOLERANCE_DEGREES -> flood
        degreesApart(direction, ebb) <= BEARING_TOLERANCE_DEGREES -> ebb
        else -> direction
    }
    return CurrentPoint(time, speed * cos((set - flood) * PI / 180), speed, set)
}

/** Whether [a] and [b] lie on opposite halves of the compass relative to each other: a flood axis turned past 90°. */
fun bearingsOpposed(a: Double, b: Double) = degreesApart(a, b) > 90

/**
 * Gives each unknown-direction sample a signed flood-axis value for the chart: linear between its nearest samples whose
 * direction is known, clamped to its own speed, or 0 where it has no known sample on one side (CHS data model §4, as
 * the iOS reference fills them). Readings and windows use the sample's full speed, not this estimate. Fetch, store and
 * reload all apply it, so a block reads the same after a reload.
 */
fun fillUnknownAxis(points: List<CurrentPoint>): List<CurrentPoint> {
    if (points.none { it.isUnknownVector }) return points
    val known = points.indices.filter { !points[it].isUnknownVector }
    return points.mapIndexed { i, point ->
        if (!point.isUnknownVector) return@mapIndexed point
        val slot = known.binarySearch(i).let { if (it < 0) -it - 1 else it }
        val before = known.getOrNull(slot - 1)?.let(points::get)
        val after = known.getOrNull(slot)?.let(points::get)
        val axis = if (before == null || after == null) 0.0 else {
            val span = Duration.between(before.time, after.time).toNanos().toDouble()
            val fraction = if (span == 0.0) 0.0 else Duration.between(before.time, point.time).toNanos() / span
            before.speedKnots + (after.speedKnots - before.speedKnots) * fraction
        }
        point.copy(speedKnots = axis.coerceIn(-point.magnitudeKnots, point.magnitudeKnots))
    }
}
