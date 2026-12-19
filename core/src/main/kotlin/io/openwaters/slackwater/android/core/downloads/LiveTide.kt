package io.openwaters.slackwater.android.core.downloads

import io.openwaters.slackwater.TidePoint
import java.time.Duration
import java.time.Instant
import kotlin.math.abs

fun TidePoint.freshAt(now: Instant) = time <= now && now < time.plusSeconds(45 * 60L)

/** Newest continuous run from TideObservations (sorted, unique), following iOS LiveLevels.swift. */
fun liveTideRun(
    points: List<TidePoint>, now: Instant, samples: List<Instant>, predict: (Instant) -> Double?,
): List<TidePoint> {
    val offsets = points.mapNotNull { point ->
        if (point.time > now) return@mapNotNull null
        val gap = point.heightMetres - (predict(point.time) ?: return@mapNotNull null)
        if (gap.isFinite()) TidePoint(point.time, gap) else null
    }
    if (offsets.lastOrNull()?.freshAt(now) != true) return emptyList()
    var start = offsets.lastIndex
    while (start > 0 && offsets[start].time <= offsets[start - 1].time.plusSeconds(1800)) start--
    // Split before thinning so dropping a sample cannot manufacture an outage.
    val run = offsets.filterIndexed { i, point ->
        i >= start && (i == start || i == offsets.lastIndex || point.time.epochSecond / 60 != offsets[i - 1].time.epochSecond / 60)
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
