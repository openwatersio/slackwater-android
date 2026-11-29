package io.openwaters.slackwater.android.core.planning

import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.core.station.StationResolution
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Alerts §6: the comfort current setting is Off. */
fun slackWindowIsOff(thresholdKnots: Double): Boolean = thresholdKnots <= 0.0

/** Alerts §6 at 96567d88: why a rule found what it did on one pass. */
enum class RuleState { ACTIVE, HELD, REVIEW_DUE, NO_SLACK, UNAVAILABLE }

data class RuleResolution(
    val occurrences: List<AlertOccurrence>,
    val state: RuleState = RuleState.ACTIVE,
    /** A one-time rule's selected event is still ahead, or the window it selected is still open. */
    val selectionAhead: Boolean = false,
)

/**
 * Alerts §6 at 96567d88: a one-time rule is removed once its moment and its resolved event are both past. A rule
 * held, waiting for review, missing a slack or waiting for station data is kept until six hours after its
 * moment, as is one this pass did not resolve, unless it is a switched-off rule outside a window.
 */
fun expiredRuleIds(rules: List<AlertRule>, resolutions: Map<UUID, RuleResolution>, now: Instant): Set<UUID> =
    rules.filter { rule ->
        val moment = rule.once ?: return@filter false
        if (moment >= now.truncatedTo(ChronoUnit.MINUTES)) return@filter false
        val resolution = resolutions[rule.id]
        if (resolution?.selectionAhead == true) return@filter false
        val waiting = rule.slackNeedsReview || when (resolution?.state) {
            null -> rule.enabled || rule.windowRule
            RuleState.ACTIVE -> false
            else -> true
        }
        !(waiting && moment.plus(AlertRule.ONCE_REACH) >= now)
    }.mapTo(mutableSetOf()) { it.id }

sealed interface AlertTrigger {
    data object SlackWindowOpens : AlertTrigger
    data object Slack : AlertTrigger
    data class CurrentPeak(val flood: Boolean) : AlertTrigger
    data class TideExtreme(val high: Boolean, val ofDay: Boolean = false) : AlertTrigger
    data class TideCrossing(val heightM: Double, val rising: Boolean) : AlertTrigger {
        init { require(heightM.isFinite()) }
    }
    data object Eclipse : AlertTrigger
}

data class AlertRule(
    val id: UUID = UUID.randomUUID(),
    val stationId: StationId,
    val trigger: AlertTrigger,
    val once: Instant? = null,
    val leadSeconds: Long = 0,
    val sun: SunWindow? = null,
    val enabled: Boolean = true,
    val heightNeedsReview: Boolean = false,
    /** Alerts §6 at 96567d88: a one-time window alert held off until the user edits or deletes it. */
    val slackNeedsReview: Boolean = false,
    /** A one-time window alert saved while the comfort current was Off, so it follows true slacks. */
    val windowWasOff: Boolean = false,
    /** The review notice for [slackNeedsReview] has been posted. */
    val reviewNotified: Boolean = false,
) {
    init { require(leadSeconds >= 0) }

    /** Alerts §3: a one-time slack window alert watches the window containing its moment. */
    val windowRule: Boolean get() = trigger == AlertTrigger.SlackWindowOpens && once != null

    /**
     * Alerts §6: a window alert saved with a comfort current waits while the setting is Off, and one saved
     * while Off waits while it is on, until its moment, when it needs review instead of moving to another window.
     */
    fun heldState(thresholdKnots: Double, now: Instant): RuleState? {
        if (!windowRule) return null
        val off = slackWindowIsOff(thresholdKnots)
        return when {
            !windowWasOff && off -> RuleState.HELD
            windowWasOff && !off -> if (once!! > now) RuleState.HELD else RuleState.REVIEW_DUE
            else -> null
        }
    }

    /**
     * The rule as the editor saves it: a save settles any review, and a window alert records the comfort current
     * setting it was chosen under, [thresholdKnots], which only a window alert needs.
     */
    fun saved(thresholdKnots: Double?, previous: AlertRule?): AlertRule {
        val draft = copy(slackNeedsReview = false, reviewNotified = false, windowWasOff = false)
        if (!draft.windowRule || !slackWindowIsOff(requireNotNull(thresholdKnots))) return draft
        // An edit that keeps the selected window keeps the setting it was chosen under.
        val kept = previous != null && !previous.slackNeedsReview && previous.windowRule &&
            previous.once == once && previous.trigger == trigger
        return draft.copy(windowWasOff = if (kept) previous!!.windowWasOff else true)
    }

    fun onSuccessor(successor: StationResolution.Successor): AlertRule {
        require(stationId == successor.savedId)
        val moved = copy(stationId = successor.id)
        if (trigger !is AlertTrigger.TideCrossing) return moved
        val shift = successor.datumShiftMetres
            ?: return moved.copy(enabled = false, heightNeedsReview = true)
        return moved.copy(trigger = trigger.copy(heightM = trigger.heightM + shift))
    }

    companion object {
        /** Alerts §3: how far from its moment a one-time rule looks for its event. */
        val ONCE_REACH: Duration = Duration.ofHours(6)

        fun forEditor(stationId: StationId, trigger: AlertTrigger, once: Instant? = null) =
            AlertRule(stationId = stationId, trigger = trigger, once = once, leadSeconds = 30 * 60)
    }
}
