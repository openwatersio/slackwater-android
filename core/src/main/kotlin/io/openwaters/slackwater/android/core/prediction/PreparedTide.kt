package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.SubordinateTideCurve
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * A subordinate tide's curve over a loaded window, prepared once off the main thread by the engine, so the chart reads
 * the engine's exact height on every frame (#247).
 *
 * The engine's own reading finds the reference's turns again on every call, which can take a whole frame.
 * `SubordinateTideStation.curve` finds them once for a window and reads each moment from them, giving the same height
 * as that reading. That height doesn't depend on the window the curve was prepared over, so curves prepared for
 * adjacent windows join: a week added to the chart prepares only that week.
 */
class PreparedTide private constructor(private val pieces: List<Piece>) {
    private class Piece(val from: Instant, val to: Instant, val curve: SubordinateTideCurve)

    /** The first moment any piece covers, a whole second. */
    val from: Instant get() = pieces.first().from

    /** The last moment any piece covers. */
    val to: Instant get() = pieces.last().to

    /** Whether the curve was prepared for [at]. The pieces join without gaps, so this is the whole span. */
    fun covers(at: Instant): Boolean = at >= from && at <= to

    /**
     * The engine's height at the whole second at or before [at], as [ChartModel.Tide.height] asks it, or null where
     * the curve wasn't prepared or the engine rejects the moment, so the chart asks the engine off the main thread
     * instead of failing the frame.
     *
     * The engine reads a fractional moment over the two seconds around it, which can choose other knots than the
     * whole second does, so the moment is cut to its second first.
     */
    fun height(at: Instant): Double? {
        if (!covers(at)) return null
        val second = at.truncatedTo(ChronoUnit.SECONDS)
        return try {
            pieces.first { second <= it.to }.curve.height(second)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * This curve without the pieces that lie wholly outside [from] to [to], or null when none is left, so a chart that
     * moves on week by week keeps only the pieces its window still shows. This same curve when every piece is kept.
     */
    fun trimmedTo(from: Instant, to: Instant): PreparedTide? {
        val kept = pieces.filter { it.to >= from && it.from <= to }
        return when {
            kept.size == pieces.size -> this
            kept.isEmpty() -> null
            else -> PreparedTide(kept)
        }
    }

    companion object {
        /**
         * The curve from [from] to [to], joined to [known], a curve of the same station prepared earlier, so only what
         * it doesn't cover is prepared. A window apart from [known] starts afresh. [prepare] is the engine's
         * `SubordinateTideStation.curve`. Each piece starts at a whole second, so the second of any moment it covers is
         * inside it. Slow: call it off the main thread.
         */
        fun prepare(prepare: (Instant, Instant) -> SubordinateTideCurve, from: Instant, to: Instant,
                    known: PreparedTide? = null): PreparedTide {
            require(from <= to) { "A prepared tide's window must start at or before its end" }
            fun piece(a: Instant, b: Instant) = a.truncatedTo(ChronoUnit.SECONDS).let { start -> Piece(start, b, prepare(start, b)) }
            if (known == null || known.to < from || known.from > to) return PreparedTide(listOf(piece(from, to)))
            val before = if (from < known.from) piece(from, known.from) else null
            val after = if (to > known.to) piece(known.to, to) else null
            return PreparedTide(listOfNotNull(before) + known.pieces + listOfNotNull(after))
        }
    }
}
