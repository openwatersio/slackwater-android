package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.*
import java.time.Instant

fun PredictionSeries.Current.readingAt(time: Instant): CurrentReading? =
    readCurrent(time, points, events, floodBearing, ebbBearing)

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

