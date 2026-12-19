package io.openwaters.slackwater.android.core.downloads

import io.openwaters.slackwater.TidePoint
import java.time.Duration
import java.time.Instant
import kotlin.math.abs

fun TidePoint.freshAt(now: Instant) = time <= now && now < time.plusSeconds(45 * 60L)

/** Split before thinning, retaining both endpoints even when they share a minute.
 * https://github.com/openwatersio/slackwater-ios/blob/b6afb290750e4917b82f5c059c7c793eb2529c37/Slackwater/LiveLevels.swift
 */
fun latestTideStretch(points: List<TidePoint>, preserveMinuteEnds: Boolean = false): List<TidePoint> {
    var start = points.lastIndex
    while (start > 0 && points[start].time <= points[start - 1].time.plusSeconds(1800)) start--
    return points.filterIndexed { i, point ->
        val minute = point.time.epochSecond / 60
        // A cache reader (including an older build) will check gaps again. The last reading in
        // each minute preserves the exact gap to the first reading of the next occupied minute.
        i >= start && (i == start || i == points.lastIndex || minute != points[i - 1].time.epochSecond / 60 ||
            (preserveMinuteEnds && minute != points[i + 1].time.epochSecond / 60))
    }
}

/** Takes the sorted, thinned output of latestTideStretch. */
fun liveTideRun(
    points: List<TidePoint>, now: Instant, samples: List<Instant>, predict: (Instant) -> Double?,
): List<TidePoint> {
    if (points.lastOrNull()?.freshAt(now) != true) return emptyList()
    val run = points.map { point ->
        val gap = point.heightMetres - (predict(point.time) ?: return emptyList())
        if (!gap.isFinite()) return emptyList()
        TidePoint(point.time, gap)
    }
    val smooth = run.map { point ->
        var total = 0.0
        var weights = 0.0
        for (other in run) {
            val weight = (1 - abs(Duration.between(point.time, other.time).toMillis()) / 2_700_000.0).coerceAtLeast(0.0)
            total += other.heightMetres * weight
            weights += weight
        }
        TidePoint(point.time, total / weights)
    }
    val times = (samples.filter { it in run.first().time..now } + run.map { it.time } + now).toSortedSet()
    var left = 0
    val levels = times.mapNotNull { time ->
        while (left < smooth.lastIndex && smooth[left + 1].time <= time) left++
        val a = smooth[left]
        val b = smooth.getOrNull(left + 1)
        val gap = if (b == null) a.heightMetres else {
            val fraction = Duration.between(a.time, time).toNanos().toDouble() / Duration.between(a.time, b.time).toNanos()
            a.heightMetres + fraction * (b.heightMetres - a.heightMetres)
        }
        predict(time)?.let { TidePoint(time, it + gap) }
    }
    return if (levels.lastOrNull()?.time == now) levels else emptyList()
}
