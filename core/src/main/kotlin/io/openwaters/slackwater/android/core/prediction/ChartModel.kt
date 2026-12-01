package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.*
import java.time.*
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** Keep the decoded model with the loaded prediction so scrubbing only evaluates the selected second. */
sealed interface ChartModel {
    /**
     * A tide model's height at one moment. A harmonic or fitted station's height is cheap enough for the frame that
     * shows it. A [subordinate] station's engine finds its reference's turns around the moment on every call, which
     * can take a whole frame (#247), so the chart has the engine prepare its curve once for the loaded window off the
     * main thread with [prepared], and reads each frame from it with [framed]. Until it is prepared, the chart asks the
     * engine off the main thread.
     */
    class Tide private constructor(
        val subordinate: Boolean,
        private val heights: (Instant, Instant, Double) -> List<TidePoint>,
        private val curve: ((Instant, Instant) -> SubordinateTideCurve)?,
        private val found: PreparedTide?,
    ) : ChartModel {
        constructor(
            subordinate: Boolean,
            curve: ((Instant, Instant) -> SubordinateTideCurve)? = null,
            heights: (Instant, Instant, Double) -> List<TidePoint>,
        ) : this(subordinate, heights, curve, null)

        /**
         * The engine's curve for this subordinate station from [from] to [to], joined to [known], prepared for this
         * model earlier, so only what it doesn't cover is prepared. Null for a station with no curve to prepare, or
         * when the engine rejects the window. Slow: call it off the main thread.
         */
        fun prepared(from: Instant, to: Instant, known: PreparedTide? = null): PreparedTide? = try {
            curve?.let { PreparedTide.prepare(it, from, to, known) }
        } catch (_: IllegalArgumentException) {
            null
        }

        /** This model reading its height only from [prepared], cheap enough for the frame, and null where it wasn't prepared. */
        fun framed(prepared: PreparedTide) = Tide(subordinate, heights, curve, prepared)

        /**
         * The engine's height at the whole second at or before [at], asked over the same one-second window as iOS's
         * lead (`TideDetailView.exactHeight`), whose midpoint sets the nodal corrections. Null when the engine rejects
         * the moment, by its `require` checks on the epoch range or a subordinate curve it can't bracket, so the lead
         * falls back to the loaded samples rather than failing the frame.
         */
        fun height(at: Instant): Double? {
            if (found != null) return found.height(at)
            val second = at.truncatedTo(ChronoUnit.SECONDS)
            return try {
                heights(second, second.plusSeconds(1), 1.0).firstOrNull { it.time == second }?.heightMetres
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    class Current(
        private val speeds: (Instant, Instant, Double) -> List<CurrentPoint>,
        private val events: (Instant, Instant) -> List<CurrentEvent>,
    ) : ChartModel {
        fun reading(at: Instant, series: PredictionSeries.Current): CurrentReading? =
            readCurrent(
                at,
                speeds(at, at, 1.0),
                series.events,
                series.floodBearing,
                series.ebbBearing
            )

        private val years = mutableMapOf<Pair<Int, ZoneId>, Boolean>()
        @Synchronized
        fun isReach(year: Int, zone: ZoneId): Boolean = years.getOrPut(year to zone) {
            val first = LocalDate.of(year, 1, 1)
            val start = first.atStartOfDay(zone).toInstant()
            val end = first.plusYears(1).atStartOfDay(zone).toInstant().minusNanos(1)
            val maxima = events(start, end).filter { it.kind != CurrentEventKind.SLACK }
            val peak =
                maxima.maxOfOrNull { abs(it.speedKnots) } ?: speeds(start, start, 1.0).firstOrNull()
                    ?.let { abs(it.speedKnots) }
            peak != null && peak < 3.0
        }
    }
}
