package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.ExtremeKind
import io.openwaters.slackwater.HeightOffset
import io.openwaters.slackwater.Station
import io.openwaters.slackwater.SubordinateTideStation
import io.openwaters.slackwater.TideExtreme
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * A subordinate tide's turns over a loaded window, found once off the main thread, so the chart reads the engine's
 * exact height on every frame from them (#247).
 *
 * The engine draws a subordinate height as a half-cosine between the two turns around the moment
 * (`SubordinateTideStation.curve` and `halfCosineCurve` in vendor/slackwater). Each call finds those turns again,
 * which can take a whole frame. The turns don't depend on the window they are asked over, so this keeps them and
 * repeats only the engine's choice of knots and its half-cosine for each moment, which takes microseconds and gives the
 * engine's height to the last bit.
 *
 * The engine's choice for a moment (`curveKnots`): the turns within [PAD_SECONDS] either side of its one-second window,
 * when they surround the window, and otherwise every raw turning point there, before any prominence filter. When
 * neither surrounds it, it searches again twice as far, up to a limit set by the reference's slowest constituent.
 * This follows the second search only where that limit is known to allow it, and leaves a moment that needs more to
 * the engine, as it does a moment whose search reaches past the loaded window.
 *
 * The engine keeps its unfiltered turns, its search limit and its curve to itself, so this copies them until it offers
 * a curve found once ([slackwater#599](https://github.com/openwatersio/slackwater/issues/599)).
 * `SubordinateKnotParityTest` holds it to the engine at every bundled subordinate station.
 */
class SubordinateTideKnots private constructor(
    private val loadedFrom: Instant,
    private val loadedTo: Instant,
    private val filtered: List<TideExtreme>,
    private val unfiltered: List<TideExtreme>,
    private val searches: Int,
) {
    /** Whether the turns were found far enough around [at] for the engine's first search there. */
    fun reaches(at: Instant): Boolean {
        val first = at.truncatedTo(ChronoUnit.SECONDS)
        return shifted(first, -PAD_SECONDS) >= loadedFrom && shifted(first.plusSeconds(1), PAD_SECONDS) <= loadedTo
    }

    /**
     * The engine's height at the whole second at or before [at], over the same one-second window as
     * [ChartModel.Tide.height], or null where the engine's knots for it aren't here.
     */
    fun height(at: Instant): Double? {
        val first = at.truncatedTo(ChronoUnit.SECONDS)
        val last = first.plusSeconds(1)
        var pad = PAD_SECONDS
        repeat(searches) {
            val from = shifted(first, -pad)
            val to = shifted(last, pad)
            if (from < loadedFrom || to > loadedTo) return null
            val turns = slice(filtered, from, to)
            if (turns.size >= 2 && turns.first().time <= first && turns.last().time >= last) return halfCosine(turns, first)
            val raw = slice(unfiltered, from, to)
            if (raw.isNotEmpty() && raw.first().time <= first && raw.last().time >= last) return halfCosine(raw, first)
            pad *= 2
        }
        return null
    }

    companion object {
        /** The engine's first search either side of a subordinate curve's window (`SubordinateTideStation.curve`). */
        const val PAD_SECONDS = 15 * 3600.0

        /** Speeds in degrees an hour of the commonest diurnal and long-period constituents in the engine's catalog (`CatalogData.kt`). */
        private val CATALOG_SPEEDS = mapOf("K1" to 15.0410686, "O1" to 13.9430356, "P1" to 14.9589314,
            "Q1" to 13.3986609, "2Q1" to 12.8542862, "J1" to 15.5854433, "OO1" to 16.1391017, "Sa" to 0.0410686,
            "Ssa" to 0.0821373, "Mm" to 0.5443747, "Mf" to 1.098033, "MSf" to 1.0158958)

        /**
         * Whether the engine's subordinate search can go twice [PAD_SECONDS] for a reference with [constituents], by
         * name and amplitude. The search stops at [PAD_SECONDS] plus the period of the reference's slowest
         * constituent, so it gets that far when any constituent's period is longer than [PAD_SECONDS]. [defined] are
         * the speeds, in degrees an hour, of the reference's own constituent definitions by name and alias, which
         * replace the catalog's; otherwise the commonest diurnal and long-period constituents are known by their
         * catalog names, not their aliases. A reference with none of them leaves a moment that needs the second search
         * to the engine.
         */
        fun searchesTwice(constituents: List<Pair<String, Double>>, defined: Map<String, Double>): Boolean =
            constituents.any { (name, amplitude) ->
                val speed = if (name in defined) defined[name] else CATALOG_SPEEDS[name]
                amplitude != 0.0 && speed != null && speed > 0.0 && 360.0 / speed * 3600 > PAD_SECONDS
            }

        /**
         * A reference station's amplitudes and datum offset are multiplied by this for [find]'s `scaledReference`.
         * The engine keeps its unfiltered turning points to itself, and its public turns drop any whose tide doesn't
         * fall or rise 0.01 m around it. Scaled by a power of two, every product and sum in the engine's search is
         * the same number scaled, so the turns land at the same times with their heights scaled, while the filter
         * shrinks to 0.01 m / 2^60, about 1e-20 m. That keeps every turn of a real tide, but not a turn whose level
         * ties its neighbour's exactly, or a reference whose whole swing is below that, which the engine's own
         * unfiltered search would keep (slackwater#599).
         */
        const val REFERENCE_SCALE = 1152921504606846976.0 // 2^60

        /**
         * The turns [station] draws its curve between, for every moment from [from] to [to]. [scaledReference] is
         * [station]'s reference with its amplitudes and offset multiplied by [REFERENCE_SCALE], and [searchesTwice]
         * says whether the engine's search can go twice as far for it. With [known] turns of the same station that
         * overlap or touch the window, only what they don't reach is searched, and the result holds both. Slow: call
         * it off the main thread.
         */
        fun find(station: SubordinateTideStation, scaledReference: Station, searchesTwice: Boolean,
                 from: Instant, to: Instant, known: SubordinateTideKnots? = null): SubordinateTideKnots {
            val searches = if (searchesTwice) 2 else 1
            val reach = PAD_SECONDS * (1 shl (searches - 1))
            val loadedFrom = shifted(from.truncatedTo(ChronoUnit.SECONDS), -reach - 1)
            val loadedTo = shifted(to.truncatedTo(ChronoUnit.SECONDS), reach + 2)
            fun search(a: Instant, b: Instant) = SubordinateTideKnots(a, b, station.extremes(a, b),
                unfilteredTurns(station, scaledReference, a, b), searches)
            if (known == null || known.searches != searches || known.loadedTo < loadedFrom || known.loadedFrom > loadedTo) {
                return search(loadedFrom, loadedTo)
            }
            // The turns don't depend on the window they are searched over (slackwater#436), so searches of adjacent
            // windows join into one. A turn on the shared edge is in both, and kept once.
            val before = if (loadedFrom < known.loadedFrom) search(loadedFrom, known.loadedFrom) else null
            val after = if (loadedTo > known.loadedTo) search(known.loadedTo, loadedTo) else null
            fun joined(pick: (SubordinateTideKnots) -> List<TideExtreme>) =
                before?.let(pick).orEmpty().filter { it.time < known.loadedFrom } + pick(known) +
                    after?.let(pick).orEmpty().filter { it.time > known.loadedTo }
            return SubordinateTideKnots(minOf(loadedFrom, known.loadedFrom), maxOf(loadedTo, known.loadedTo),
                joined { it.filtered }, joined { it.unfiltered }, searches)
        }

        // The engine's own subordinate turns with no prominence filter, `SubordinateTideStation.extremes(from, to, 0.0)`.
        private fun unfilteredTurns(station: SubordinateTideStation, scaled: Station, from: Instant, to: Instant): List<TideExtreme> {
            val high = station.highTimeOffsetSeconds
            val low = station.lowTimeOffsetSeconds
            val pad = max(abs(high), abs(low)) + 3600
            return scaled.extremes(shifted(from, -pad), shifted(to, pad)).map { e ->
                val isHigh = e.kind == ExtremeKind.HIGH
                val level = e.heightMetres / REFERENCE_SCALE
                val value = when (val h = station.height) {
                    is HeightOffset.Ratio -> level * if (isHigh) h.high else h.low
                    is HeightOffset.Fixed -> level + if (isHigh) h.high else h.low
                }
                TideExtreme(shifted(e.time, if (isHigh) high else low), value, e.kind)
            }.filter { it.time >= from && it.time <= to }.sortedBy { it.time }
        }

        private fun slice(turns: List<TideExtreme>, from: Instant, to: Instant): List<TideExtreme> {
            val start = turns.binarySearch { if (it.time < from) -1 else 1 }.let { -(it + 1) }
            val end = turns.binarySearch { if (it.time <= to) -1 else 1 }.let { -(it + 1) }
            return turns.subList(start, end)
        }

        // The engine's `halfCosineCurve` at one moment.
        private fun halfCosine(knots: List<TideExtreme>, time: Instant): Double {
            val unique = knots.map { it.time to it.heightMetres }.sortedBy { it.first }.toMap().toList()
            if (unique.size < 2) return unique.firstOrNull()?.second ?: 0.0
            var index = 0
            while (index + 2 < unique.size && unique[index + 1].first <= time) index++
            val (t1, v1) = unique[index]
            val (t2, v2) = unique[index + 1]
            val duration = epochSeconds(t2) - epochSeconds(t1)
            val u = ((epochSeconds(time) - epochSeconds(t1)) / duration).coerceIn(0.0, 1.0)
            val half = (v1 - v2) / 2
            return (v1 + v2) / 2 + half * cos(PI * u)
        }

        // The engine's instant arithmetic (`Prediction.kt`), so a padded window lands on the same nanosecond.
        private fun epochSeconds(time: Instant) = time.epochSecond.toDouble() + time.nano / 1e9
        private fun shifted(time: Instant, seconds: Double): Instant {
            val target = epochSeconds(time) + seconds
            val whole = floor(target)
            return Instant.ofEpochSecond(whole.toLong(), ((target - whole) * 1e9).roundToLong())
        }
    }
}
