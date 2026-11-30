package io.openwaters.slackwater.android.core.prediction

import io.openwaters.slackwater.*
import java.time.*
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** Keep the decoded model with the loaded prediction so scrubbing only evaluates the selected second. */
sealed interface ChartModel {
    /**
     * A tide model's height at one moment. A [subordinate] station finds its reference's turns around the moment on
     * every call, which can take a whole frame (#247), so the chart asks it off the main thread; a harmonic or fitted
     * station's height is cheap enough for the frame that shows it.
     */
    class Tide(
        val subordinate: Boolean,
        private val heights: (Instant, Instant, Double) -> List<TidePoint>,
    ) : ChartModel {
        /**
         * The engine's height at the whole second at or before [at], asked over the same one-second window as iOS's
         * lead (`TideDetailView.exactHeight`), whose midpoint sets the nodal corrections. Null when the engine rejects
         * the moment, by its `require` checks on the epoch range or a subordinate curve it can't bracket, so the lead
         * falls back to the loaded samples rather than failing the frame.
         */
        fun height(at: Instant): Double? {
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
