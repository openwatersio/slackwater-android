package io.openwaters.slackwater.android.core.planning

import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.ExtremeKind
import io.openwaters.slackwater.slackRuns
import io.openwaters.slackwater.android.core.prediction.*
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.roundToLong

data class AlertOccurrence(
    val ruleId: UUID,
    val event: Instant,
    val fire: Instant,
    val end: Instant? = null,
    val noWindow: Boolean = false,
    val heightM: Double? = null,
    /** Original lead time when a save made this reminder immediately due. */
    val originalFire: Instant? = null,
) {
    val atEventTime: Boolean get() = (originalFire ?: fire) == event

    /** A zero-lead alert names the whole event minute. An advance reminder ends at the event instant. */
    fun isDeliverableAt(now: Instant): Boolean =
        if (atEventTime) now.truncatedTo(ChronoUnit.MINUTES) <= event else now <= event

    val key: String get() = "${ruleId}.${event.epochSecond}"
}

sealed interface OpeningAvailability {
    data object NotAWindow : OpeningAvailability
    /** The selected opening, which may already have passed. */
    data class Available(val opening: Instant) : OpeningAvailability
    data object Unavailable : OpeningAvailability
    data object WaitingForStation : OpeningAvailability
    data object Held : OpeningAvailability

    /**
     * Alerts §7.2: Save needs an opening ahead, or a rule the scheduler keeps while it waits. Ahead is what delivery
     * accepts: an advance reminder until the opening's instant, one at the opening through its minute.
     */
    fun allowsSave(now: Instant, leadSeconds: Long): Boolean = when (this) {
        NotAWindow, WaitingForStation, Held -> true
        is Available -> AlertOccurrence(UUID(0, 0), opening, opening.minusSeconds(leadSeconds)).isDeliverableAt(now)
        Unavailable -> false
    }
}

object OccurrenceResolver {
    private val padding = Duration.ofHours(6)

    private fun grid(time: Instant) = Instant.ofEpochSecond(Math.floorDiv(time.epochSecond, 600L) * 600)

    internal fun querySpan(trigger: AlertTrigger, span: TimeSpan, zone: ZoneId): TimeSpan = when {
        trigger is AlertTrigger.TideExtreme && trigger.ofDay -> TimeSpan(
            span.start.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant(),
            span.end.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant(),
        )
        trigger is AlertTrigger.TideCrossing -> TimeSpan(grid(span.start), grid(span.end).plusSeconds(600))
        trigger == AlertTrigger.SlackWindowOpens -> TimeSpan(grid(span.start).minus(padding), span.end.plus(padding))
        else -> span
    }

    suspend fun resolve(
        rule: AlertRule, repository: PredictionRepository, span: TimeSpan, zone: ZoneId,
        latitude: Double, longitude: Double, thresholdKnots: Double, now: Instant = span.start,
    ): List<AlertOccurrence> = resolveRule(rule, repository, span, zone, latitude, longitude, thresholdKnots, now).occurrences

    /** [now] decides whether a held window alert's moment has come; [span] only bounds what is returned. */
    suspend fun resolveRule(
        rule: AlertRule, repository: PredictionRepository, span: TimeSpan, zone: ZoneId,
        latitude: Double, longitude: Double, thresholdKnots: Double, now: Instant = span.start,
    ): RuleResolution {
        if (!rule.enabled || rule.heightNeedsReview || rule.slackNeedsReview) return RuleResolution(emptyList())
        require(thresholdKnots.isFinite() && thresholdKnots >= 0)
        rule.heldState(thresholdKnots, now)?.let { return RuleResolution(emptyList(), it) }
        val pressed = rule.once?.truncatedTo(ChronoUnit.MINUTES)
        val windowsOff = rule.trigger == AlertTrigger.SlackWindowOpens && slackWindowIsOff(thresholdKnots)
        val watchesWindow = rule.windowRule && !windowsOff
        // A one-off belongs to its own event even when reconciliation starts after that event.
        val candidates = pressed?.let { TimeSpan(it.minus(padding), it.plus(padding)) } ?: span
        // A window containing the moment can stay open past the six hours, and keeps its rule until it closes (alerts §6).
        if ((candidates.end < span.start && !watchesWindow) || candidates.start > span.end) return RuleResolution(emptyList())
        // A selected window is followed up to now, so its close can be found however long it stays open.
        val search = if (pressed == null) candidates else
            TimeSpan(candidates.start, maxOf(candidates.end.plusSeconds(60), if (watchesWindow) now else candidates.start))
        val query = querySpan(rule.trigger, search, zone)
        val result = repository.load(rule.stationId, query, PredictionPurpose.ALERT)
        val blocks = when (result) {
            is PredictionResult.Ready -> listOf(result)
            is PredictionResult.Disjoint -> result.blocks
            is PredictionResult.Unavailable -> return RuleResolution(emptyList(), RuleState.UNAVAILABLE)
        }.filter { it.capabilities.supports(PredictionPurpose.ALERT) }

        val found = occurrences(rule, blocks, zone, latitude, longitude, thresholdKnots).distinctBy { it.key }.sortedBy { it.event }
        val events = found.filter { it.event in candidates }
        // Alerts §6: with the comfort current Off, a current alert with no true slack in the predictions says so.
        if (windowsOff && blocks.isNotEmpty() && events.isEmpty()) return RuleResolution(emptyList(), RuleState.NO_SLACK)
        // A window whose close is not in the predictions is known to be open only through their last sample.
        fun closesBy(occurrence: AlertOccurrence): Instant? = occurrence.end ?: if (occurrence.noWindow) null else
            blocks.firstOrNull { occurrence.event in it.coverage }?.let { block ->
                (block.series as? PredictionSeries.Current)?.points?.lastOrNull()?.time?.let { minOf(it, block.coverage.end) }
            }
        val selected = when {
            pressed == null -> null
            // Alerts §3: the window containing the moment, or the next opening within six hours. A long window's
            // opening can be further from the moment than another window's.
            watchesWindow -> found.lastOrNull { !it.noWindow && it.event <= pressed && closesBy(it)?.let { close -> close >= pressed } == true }
                ?: events.firstOrNull { it.event >= pressed }
            else -> events.minByOrNull { Duration.between(pressed, it.event).abs() }
        }
        val chosen = if (pressed == null) events.filter { it.event in span } else listOfNotNull(selected?.takeIf { it.event in span })
        val sun = rule.sun
        val kept = if (sun == null) chosen else {
            val windows = SunWindows.spans(sun, span, latitude, longitude)
            chosen.filter { occurrence -> windows.any { occurrence.event in it } }
        }
        val ahead = selected != null && (kept.any { it.isDeliverableAt(now) } || closesBy(selected)?.let { it >= now } == true)
        return RuleResolution(kept, selectionAhead = ahead)
    }

    /**
     * Alerts §7.2: what the editor can say about a one-time window alert's selected opening. [rule] is the rule as it
     * would be saved, so its comfort-current record is the one saving gives it.
     */
    suspend fun openingAvailability(
        rule: AlertRule, repository: PredictionRepository, zone: ZoneId,
        latitude: Double, longitude: Double, thresholdKnots: Double, now: Instant,
    ): OpeningAvailability {
        val once = rule.once
        if (!rule.windowRule || once == null) return OpeningAvailability.NotAWindow
        val around = maxOf(now, once)
        val span = TimeSpan(around.minus(Duration.ofHours(26)), around.plus(padding))
        val resolution = resolveRule(rule.copy(enabled = true), repository, span, zone, latitude, longitude, thresholdKnots, now)
        val opening = resolution.occurrences.firstOrNull()
        return when {
            resolution.state == RuleState.HELD -> OpeningAvailability.Held
            resolution.state == RuleState.UNAVAILABLE -> OpeningAvailability.WaitingForStation
            opening == null -> OpeningAvailability.Unavailable
            else -> OpeningAvailability.Available(opening.event)
        }
    }

    internal fun occurrences(
        rule: AlertRule, blocks: List<PredictionResult.Ready>, zone: ZoneId,
        latitude: Double, longitude: Double, thresholdKnots: Double,
    ): List<AlertOccurrence> {
        fun occurrence(time: Instant, end: Instant? = null, noWindow: Boolean = false, height: Double? = null): AlertOccurrence {
            val minute = time.truncatedTo(ChronoUnit.MINUTES)
            return AlertOccurrence(rule.id, minute, minute.minusSeconds(rule.leadSeconds),
                end?.truncatedTo(ChronoUnit.MINUTES), noWindow, height)
        }

        val found = mutableListOf<AlertOccurrence>()
        for (block in blocks) {
            val series = block.series
            when (val trigger = rule.trigger) {
                AlertTrigger.SlackWindowOpens -> if (series is PredictionSeries.Current) {
                    val first = series.points.firstOrNull()?.time
                    val last = series.points.lastOrNull()?.time
                    series.events.filter { it.kind == CurrentEventKind.SLACK && it.time in block.coverage }
                        .filter { first == null || last == null || it.time < first || it.time > last }
                        .forEach { found += occurrence(it.time, noWindow = true) }
                    if (first == null || last == null) continue
                    for (run in slackRuns(series.points, series.events, thresholdKnots)) {
                        if (run.start !in block.coverage) continue
                        if (run.start == run.end) found += occurrence(run.start, noWindow = true)
                        // The first in-band sample is not an observed opening. An observed opening can have an unknown close.
                        else if (run.start > first) found += occurrence(run.start, run.end.takeIf { it < last && it in block.coverage })
                    }
                }
                AlertTrigger.Slack -> if (series is PredictionSeries.Derived) {
                    series.slacks.filter { it.time in block.coverage }.forEach { found += occurrence(it.time) }
                }
                is AlertTrigger.CurrentPeak -> if (series is PredictionSeries.Current) {
                    val kind = if (trigger.flood) CurrentEventKind.MAX_FLOOD else CurrentEventKind.MAX_EBB
                    series.events.filter { it.kind == kind && it.time in block.coverage }.forEach { found += occurrence(it.time) }
                }
                is AlertTrigger.TideExtreme -> if (series is PredictionSeries.Tide) {
                    val kind = if (trigger.high) ExtremeKind.HIGH else ExtremeKind.LOW
                    val turns = series.events.filter { it.kind == kind && it.time in block.coverage }
                    val selected = if (trigger.ofDay) {
                        turns.groupBy { it.time.atZone(zone).toLocalDate() }.mapNotNull { (day, events) ->
                            val start = day.atStartOfDay(zone).toInstant()
                            val end = day.plusDays(1).atStartOfDay(zone).toInstant()
                            if (start < block.coverage.start || end > block.coverage.end) null
                            else if (trigger.high) events.maxBy { it.heightMetres } else events.minBy { it.heightMetres }
                        }
                    } else turns
                    selected.forEach { found += occurrence(it.time, height = it.heightMetres) }
                }
                is AlertTrigger.TideCrossing -> if (series is PredictionSeries.Tide) {
                    val level = trigger.heightM
                    series.points.zipWithNext().forEach { (a, b) ->
                        val crosses = if (trigger.rising) a.heightMetres < level && b.heightMetres >= level
                            else a.heightMetres > level && b.heightMetres <= level
                        if (crosses) {
                            val fraction = (level - a.heightMetres) / (b.heightMetres - a.heightMetres)
                            val time = a.time.plusNanos((Duration.between(a.time, b.time).toNanos() * fraction).roundToLong())
                            if (time in block.coverage) found += occurrence(time, height = level)
                        }
                    }
                }
                AlertTrigger.Eclipse -> SunWindows.eclipseContacts(block.coverage, latitude, longitude)
                    .forEach { found += occurrence(it) }
            }
        }
        return found
    }
}
