package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.*
import io.openwaters.slackwater.android.core.downloads.isUnknownVector
import java.time.Instant

fun PredictionSeries.Current.readingAt(time: Instant): CurrentReading? =
    readCurrent(time, points, events, floodBearing, ebbBearing)

/**
 * List §6.2 and scrubber §9.2: away from slack, water known to be moving whose set is unknown, a measured speed without
 * a direction or one faster than its axis share with no bearing, reads as a full speed with a rotation symbol and no
 * inferred phase or set (as iOS's CurrentCardState.directionUnknown and currentLeadReading).
 */
fun PredictionSeries.Current.directionUnknownAt(time: Instant, reading: CurrentReading): Boolean {
    if (reading.state == CurrentState.SLACK || reading.directionDegrees != null || reading.magnitudeKnots <= 0) return false
    if (reading.magnitudeKnots > kotlin.math.abs(reading.speedKnots) + 1e-9) return true
    val at = points.binarySearchBy(time) { it.time }
    val near = if (at >= 0) listOf(at) else listOf(-at - 2, -at - 1)
    return near.any { points.getOrNull(it)?.isUnknownVector == true }
}

fun PredictionSeries.Current.axisSpeedKnots(time: Instant): Double? = points.speedAt(time)

/**
 * The events a reader can be told about ahead of time: a slack only where the water is truly slack, as iOS's
 * currentEventsMatchingWater keeps them, and a maximum or minimum only once a later sample shows the speed turning, so a
 * sampled series that ends mid-rise does not name its last sample a peak.
 */
fun PredictionSeries.Current.confirmedEvents(): List<CurrentEvent> = events.filter { event ->
    val later = points.filter { it.time > event.time }.map { kotlin.math.abs(it.speedKnots) }
    val speed = kotlin.math.abs(event.speedKnots)
    when (event.kind) {
        CurrentEventKind.SLACK -> readingAt(event.time)?.state == CurrentState.SLACK
        CurrentEventKind.MAX_FLOOD, CurrentEventKind.MAX_EBB -> later.any { it < speed - 1e-9 }
        CurrentEventKind.MIN_FLOOD, CurrentEventKind.MIN_EBB -> later.any { it > speed + 1e-9 }
    }
}

