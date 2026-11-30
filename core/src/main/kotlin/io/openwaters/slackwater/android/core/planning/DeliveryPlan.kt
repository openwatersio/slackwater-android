package io.openwaters.slackwater.android.core.planning

import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.StationId
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

sealed interface ReminderEntitlement {
    data object Free : ReminderEntitlement
    data object Purchased : ReminderEntitlement
    data class FreeDay(val ends: Instant, val started: Instant? = null) : ReminderEntitlement
}

fun ReminderEntitlement.allows(fire: Instant): Boolean = when (this) {
    ReminderEntitlement.Free -> false
    ReminderEntitlement.Purchased -> true
    is ReminderEntitlement.FreeDay -> fire < ends && (started == null || fire >= started)
}

// App policy chosen for parity and reliability testing.
const val REMINDER_BUDGET = 64
val NOTIFICATION_HORIZON: Duration = Duration.ofDays(14)
val CALENDAR_HORIZON: Duration = Duration.ofDays(90)

/** The span a planning pass at [now] resolves a rule over: every event whose reminder fires within the horizon. */
fun planningSpan(leadSeconds: Long, now: Instant): TimeSpan {
    val searchSeconds = NOTIFICATION_HORIZON.seconds + leadSeconds.coerceAtMost(CALENDAR_HORIZON.seconds)
    val start = if (leadSeconds == 0L) now.truncatedTo(ChronoUnit.MINUTES) else now
    return TimeSpan(start, now.plusSeconds(minOf(searchSeconds, CALENDAR_HORIZON.seconds)))
}

data class DeliveryPlan(
    val horizon: Instant,
    val calendar: List<AlertOccurrence>,
    val notifications: List<AlertOccurrence>,
    val overflow: List<AlertOccurrence>,
    /** The rules the last pass held or found no slack for, which the Alerts screen explains (alerts §6). */
    val states: Map<UUID, RuleState> = emptyMap(),
) {
    /**
     * When the pass that built this plan ran, which set its horizon. Delivery resolves a rule over the [planningSpan] from
     * this instant, because speed samples take their nodal corrections from the query's start, so another span can move
     * a window's opening by a minute (#230).
     */
    val plannedAt: Instant get() = horizon.minus(NOTIFICATION_HORIZON)

    val scheduledThrough: Map<UUID, Instant>
        get() = notifications.groupBy { it.ruleId }.mapValues { (_, entries) -> entries.maxOf { it.fire } }

    /**
     * Background delivery can only promote entries from the saved plan. An entry whose reminder time has passed stays
     * while its event is ahead: it was never delivered, since delivery removes it, so the alarm sync sends it now (#249).
     */
    fun refill(deliveredKeys: Set<String>, now: Instant, entitlement: ReminderEntitlement): DeliveryPlan {
        fun eligible(entry: AlertOccurrence): Boolean = entry.key !in deliveredKeys &&
            entry.fire <= horizon && entitlement.allows(maxOf(now, entry.fire))
        // A rule edit brings forward one reminder, so a plan never holds two for one rule, including a plan an older
        // build wrote.
        val brought = mutableSetOf<UUID>()
        val pending = notifications.filter {
            eligible(it) && it.isDeliverableAt(now) && (it.originalFire == null || brought.add(it.ruleId))
        }
        val remaining = pending + overflow.filter { eligible(it) && it.fire >= now }
        return copy(notifications = remaining.take(REMINDER_BUDGET), overflow = remaining.drop(REMINDER_BUDGET))
    }
}

/**
 * The same reminder as delivery checks it: key, reminder time and window. A refreshed prediction can move a height or
 * a window's close without making a waiting reminder a new one.
 */
private fun AlertOccurrence.sameReminder(other: AlertOccurrence) =
    key == other.key && fire == other.fire && originalFire == other.originalFire && noWindow == other.noWindow

private data class ReminderIdentity(val station: StationId, val trigger: AlertTrigger, val event: Instant, val lead: Long)

fun deliveryPlan(
    rules: List<AlertRule>,
    occurrences: List<AlertOccurrence>,
    calendarOccurrences: List<AlertOccurrence>,
    now: Instant,
    entitlement: ReminderEntitlement,
    newlySavedRuleIds: Set<UUID> = emptySet(),
    previous: DeliveryPlan? = null,
    deliveredKeys: Set<String> = emptySet(),
): DeliveryPlan {
    val horizon = now.plus(NOTIFICATION_HORIZON)
    val calendarEnd = now.plus(CALENDAR_HORIZON)
    val calendar = calendarOccurrences.filter { it.event > now && it.event <= calendarEnd }.sortedBy { it.event }
    // A one-time rule whose moment has passed still delivers the event it resolved to (alerts §3).
    val enabled = rules.filter { it.enabled && !it.heightNeedsReview && !it.slackNeedsReview }.distinctBy { it.id }.associateBy { it.id }
    val alreadyScheduled = previous?.notifications.orEmpty().associateBy { it.key }
    // Alerts §6 at 96567d88: "Immediate reminders are limited to one occurrence per rule edit." A rule with a reminder
    // already due and waiting in the plan has used its one, whichever event that is; an edit sends that one now, under
    // its own key, which replaces any alarm Android still holds for it, since the plan cannot tell whether one does.
    // Otherwise the walk, in event order, gives the slot to the soonest overdue event, or keeps one an earlier pass
    // brought forward.
    // The same keep conditions as the walk, so a slot goes only to a reminder the walk will keep. "Waiting" covers one
    // never brought forward (unchanged) and one an earlier edit brought forward (its reminder time unchanged).
    val immediateRules = occurrences.filter {
        val waiting = alreadyScheduled[it.key]
        it.ruleId in enabled && it.key !in deliveredKeys && it.isDeliverableAt(now) && it.fire < now &&
            entitlement.allows(now) && (waiting?.sameReminder(it) == true || (waiting?.originalFire == it.fire && it.event > now))
    }.mapTo(mutableSetOf()) { it.ruleId }
    val notifications = occurrences.sortedBy { it.event }.mapNotNull { occurrence ->
        val rule = enabled[occurrence.ruleId] ?: return@mapNotNull null
        if (occurrence.key in deliveredKeys || !occurrence.isDeliverableAt(now) || occurrence.fire > horizon) return@mapNotNull null
        if (occurrence.fire >= now) return@mapNotNull occurrence.takeIf { entitlement.allows(it.fire) }
        if (!entitlement.allows(now)) return@mapNotNull null

        val pending = alreadyScheduled[occurrence.key]
        // One still in the plan after its fire time was never delivered, since delivery removes it: Android may hold a
        // delayed inexact alarm for it, or none after a failed sync or a boot. It stays, and the alarm sync sends it now
        // (#249). As a reminder that is due it takes the rule's one overdue slot; an edit of its rule sends it now.
        if (pending?.sameReminder(occurrence) == true) {
            immediateRules.add(rule.id)
            return@mapNotNull if (rule.id in newlySavedRuleIds) occurrence.copy(fire = now, originalFire = occurrence.fire) else occurrence
        }
        if (occurrence.event <= now) return@mapNotNull null
        // One an earlier edit brought forward keeps its place; the pre-check gave its rule the slot.
        if (pending?.originalFire == occurrence.fire) {
            immediateRules.add(rule.id)
            return@mapNotNull occurrence.copy(fire = pending.fire, originalFire = occurrence.fire)
        }
        if (rule.id !in newlySavedRuleIds || !immediateRules.add(rule.id)) return@mapNotNull null
        occurrence.copy(fire = now, originalFire = occurrence.fire)
    }.sortedWith(compareBy<AlertOccurrence> { it.fire }.thenBy { enabled.getValue(it.ruleId).once == null }
        .thenBy { it.event }.thenBy { it.ruleId })
        .distinctBy {
            val rule = enabled.getValue(it.ruleId)
            ReminderIdentity(rule.stationId, rule.trigger, it.event, rule.leadSeconds)
        }
    return DeliveryPlan(horizon, calendar, notifications.take(REMINDER_BUDGET), notifications.drop(REMINDER_BUDGET))
}
