package io.openwaters.slackwater.android.core.planning

import io.openwaters.slackwater.android.core.station.StationId
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class DeliveryPlanTest {
    private val now = Instant.parse("2026-11-04T18:00:00Z")
    private val rule = AlertRule(stationId = StationId("test"), trigger = AlertTrigger.Slack)
    private val purchased = ReminderEntitlement.Purchased

    private fun occurrence(minutes: Long, source: AlertRule = rule): AlertOccurrence {
        val event = now.plusSeconds(minutes * 60)
        return AlertOccurrence(ruleId = source.id, event = event, fire = event.minusSeconds(source.leadSeconds))
    }

    // Delivery resolves a rule over the span its pass did, from the instant the plan's horizon records (#230).
    @Test fun aPlanAndItsRefillsKnowWhenTheirPassRan() {
        val plan = deliveryPlan(listOf(rule), listOf(occurrence(10)), emptyList(), now, purchased)
        assertEquals(now, plan.plannedAt)
        assertEquals(now, plan.refill(setOf(occurrence(10).key), now.plusSeconds(3600), purchased).plannedAt)
    }

    @Test fun budgetAndBackgroundRefillReportOnlyActualCoverage() {
        val events = (1L..67L).map { occurrence(it) }
        val plan = deliveryPlan(listOf(rule), events.reversed(), emptyList(), now, purchased)
        assertEquals(events.take(64), plan.notifications)
        assertEquals(events.drop(64), plan.overflow)
        assertEquals(events[63].fire, plan.scheduledThrough[rule.id])
        val delivered = setOf(events[0].key, events[1].key)
        val refilled = plan.refill(delivered, events[1].fire, purchased)
        assertEquals(events.subList(2, 66), refilled.notifications)
        assertEquals(events.drop(66), refilled.overflow)
        assertEquals(events[65].fire, refilled.scheduledThrough[rule.id])
        assertEquals(plan.horizon, refilled.horizon)
        assertEquals(refilled, refilled.refill(delivered, events[1].fire, purchased))
    }

    // #249: delivery removes an entry, so one still in the plan after its reminder time was never sent.
    @Test fun aRefillKeepsAReminderNeverDeliveredWhileItsEventIsAhead() {
        val early = rule.copy(leadSeconds = 1800)
        val event = occurrence(60, early)
        val plan = deliveryPlan(listOf(early), listOf(event), emptyList(), now, purchased)
        assertEquals(listOf(event), plan.refill(emptySet(), event.fire.plusSeconds(600), purchased).notifications)
        assertEquals(listOf(event), plan.refill(emptySet(), event.event, purchased).notifications)
        assertTrue(plan.refill(emptySet(), event.event.plusMillis(1), purchased).notifications.isEmpty())
        assertTrue(plan.refill(setOf(event.key), event.fire.plusSeconds(600), purchased).notifications.isEmpty())
    }

    @Test fun foregroundPreservesAnInexactAlarmStillWaitingInAndroid() {
        val early = rule.copy(leadSeconds = 1800)
        val event = occurrence(60, early)
        val first = deliveryPlan(listOf(early), listOf(event), emptyList(), now, purchased)
        val afterFire = event.fire.plusSeconds(10)
        assertEquals(listOf(event), deliveryPlan(listOf(early), listOf(event), emptyList(), afterFire,
            purchased, previous = first).notifications)
        assertTrue(deliveryPlan(listOf(early), listOf(event), emptyList(), afterFire,
            purchased, previous = first, deliveredKeys = setOf(event.key)).notifications.isEmpty())
        // A refreshed prediction that moves only the height keeps the waiting reminder, as delivery would accept it.
        val refreshed = event.copy(heightM = 1.24)
        assertEquals(listOf(refreshed), deliveryPlan(listOf(early), listOf(refreshed), emptyList(), afterFire,
            purchased, previous = first.copy(notifications = listOf(event.copy(heightM = 1.23)))).notifications)
    }

    @Test fun aScheduledZeroLeadCanArriveOnlyWithinItsEventMinute() {
        val once = rule.copy(once = now)
        val event = occurrence(0, once)
        val plan = deliveryPlan(listOf(once), listOf(event), emptyList(), now, purchased)
        val last = now.plusSeconds(60).minusNanos(1)
        fun rebuild(at: Instant, access: ReminderEntitlement = purchased) =
            deliveryPlan(listOf(once), listOf(event), emptyList(), at, access, previous = plan).notifications
        assertEquals(listOf(event), rebuild(last))
        assertTrue(rebuild(now.plusSeconds(60)).isEmpty())
        assertTrue(rebuild(last, ReminderEntitlement.FreeDay(last)).isEmpty())
        assertEquals(listOf(event), plan.refill(emptySet(), last, purchased).notifications)
        assertTrue(plan.refill(emptySet(), now.plusSeconds(60), purchased).notifications.isEmpty())
        assertFalse(event.copy(fire = now.minusSeconds(60)).isDeliverableAt(now.plusNanos(1)))
        assertFalse(event.copy(originalFire = now.minusSeconds(60)).isDeliverableAt(now.plusNanos(1)))
    }

    @Test fun aOnceRuleDeliversTheEventItResolvedToAfterItsMoment() {
        // Pressed three minutes before the rounded height is crossed (alerts §3).
        val once = rule.copy(once = now.minusSeconds(180))
        val event = occurrence(0, once)
        assertEquals(listOf(event), deliveryPlan(listOf(once), listOf(event), emptyList(), now, purchased).notifications)
        val review = once.copy(slackNeedsReview = true)
        assertTrue(deliveryPlan(listOf(review), listOf(event), emptyList(), now, purchased).notifications.isEmpty())
    }

    @Test fun staleOverflowCannotFireAfterTheHorizonAndForegroundCanExtendIt() {
        val edge = 14L * 24 * 60
        val events = listOf(occurrence(edge), occurrence(edge + 1))
        val plan = deliveryPlan(listOf(rule), events, emptyList(), now, purchased)
        assertEquals(listOf(events.first()), plan.notifications)
        val later = now.plusSeconds(60)
        assertEquals(plan, plan.refill(emptySet(), later, purchased))
        assertTrue(plan.refill(emptySet(), events.last().fire, purchased).notifications.isEmpty())
        assertEquals(events, deliveryPlan(listOf(rule), events, emptyList(), later, purchased).notifications)
    }

    @Test fun trialEndsExactlyAtExpiryInBothQueuesAndPurchaseRebuildsPastIt() {
        val events = (1L..68L).map { occurrence(it) }
        for (boundary in listOf(63, 64, 65)) {
            val trial = ReminderEntitlement.FreeDay(events[boundary].fire)
            val active = deliveryPlan(listOf(rule), events, emptyList(), now, trial)
            assertEquals(events.take(boundary), active.notifications + active.overflow)
            val bought = deliveryPlan(listOf(rule), events, emptyList(), now, purchased)
            assertEquals(events, bought.notifications + bought.overflow)
            assertEquals(active, bought.refill(emptySet(), now, trial))
            assertTrue(active.refill(emptySet(), trial.ends, trial).notifications.isEmpty())
        }
    }

    @Test fun freeTierRetainsOnlyFutureSubscriptionEventsForNinetyDays() {
        val last = 90L * 24 * 60
        val calendar = listOf(occurrence(last + 1), occurrence(last), occurrence(1), occurrence(0))
        val plan = deliveryPlan(listOf(rule), listOf(occurrence(5)), calendar, now, ReminderEntitlement.Free)
        assertEquals(listOf(occurrence(1), occurrence(last)), plan.calendar)
        assertTrue(plan.notifications.isEmpty())
        assertTrue(plan.overflow.isEmpty())
    }

    @Test fun onceWinsIdenticalReminderAndOtherLeadsRemain() {
        val once = rule.copy(id = UUID.randomUUID(), once = now.plus(Duration.ofHours(1)))
        val earlier = rule.copy(id = UUID.randomUUID(), leadSeconds = 900)
        val disabled = rule.copy(id = UUID.randomUUID(), enabled = false)
        val rules = listOf(rule, once, earlier, disabled)
        val events = rules.map { occurrence(60, it) }
        val plan = deliveryPlan(rules, events, emptyList(), now, purchased)
        assertEquals(listOf(events[2], events[1]), plan.notifications)
    }

    @Test fun onlySavingTheMatchingRuleCanBringAPastLeadForward() {
        val early = rule.copy(leadSeconds = 1800)
        val events = listOf(occurrence(-1, early), occurrence(0, early), occurrence(10, early), occurrence(30, early))
        fun plan(saved: UUID?) = deliveryPlan(listOf(early), events, emptyList(), now, purchased, setOfNotNull(saved))
        assertEquals(listOf(events.last()), plan(null).notifications)
        assertEquals(plan(null), plan(UUID.randomUUID()))
        assertEquals(listOf(events[2].copy(fire = now, originalFire = events[2].fire), events.last()), plan(early.id).notifications)
    }

    /** Alerts §6 at 96567d88: a saved rule sends at most one overdue reminder, its soonest, however many are overdue. */
    @Test fun savingARuleBringsForwardOnlyItsSoonestOverdueOccurrence() {
        val early = rule.copy(leadSeconds = 3600)
        // Two events inside the hour's lead, so both reminder times are past, and one whose reminder is still ahead.
        val events = listOf(occurrence(40, early), occurrence(10, early), occurrence(90, early))
        val plan = deliveryPlan(listOf(early), events, emptyList(), now, purchased, setOf(early.id))
        assertEquals(listOf(events[1].copy(fire = now, originalFire = events[1].fire), events[2]), plan.notifications)
        // Another rule saved in the same pass gets its own one.
        val other = early.copy(id = UUID.randomUUID(), trigger = AlertTrigger.TideExtreme(false))
        val others = occurrence(20, other)
        val both = deliveryPlan(listOf(early, other), events + others, emptyList(), now, purchased,
            setOf(early.id, other.id)).notifications
        assertEquals(listOf(events[1].copy(fire = now, originalFire = events[1].fire), others.copy(fire = now, originalFire = others.fire),
            events[2]), both)
        // An overdue reminder waiting in the plan, perhaps delayed in Android or perhaps lost, is that rule's one: the
        // edit sends it now under its own key, replacing any alarm Android holds, and adds no other.
        val waiting = deliveryPlan(listOf(early), listOf(events[1]), emptyList(), now.minusSeconds(3600), purchased)
        assertEquals(listOf(events[1].copy(fire = now, originalFire = events[1].fire)), deliveryPlan(listOf(early), events,
            emptyList(), now, purchased, setOf(early.id), previous = waiting).notifications.filter { it.fire < now || it.originalFire != null })
        // Without an edit it stays as Android holds it.
        assertEquals(listOf(events[1]), deliveryPlan(listOf(early), events, emptyList(), now, purchased,
            previous = waiting).notifications.filter { it.fire < now || it.originalFire != null })
        // Also when the waiting reminder is the later event and the edit adds an earlier one: the edit sends the one
        // already waiting.
        val later = deliveryPlan(listOf(early), listOf(events[0]), emptyList(), now.minusSeconds(3600), purchased)
        assertEquals(listOf(events[0].copy(fire = now, originalFire = events[0].fire)), deliveryPlan(listOf(early), events,
            emptyList(), now, purchased, setOf(early.id), previous = later).notifications.filter { it.fire < now || it.originalFire != null })
        // And when the waiting reminder is one an earlier edit brought forward: a second edit that adds an earlier event
        // keeps it rather than replacing it.
        val edited = deliveryPlan(listOf(early), listOf(events[0]), emptyList(), now.minusSeconds(60), purchased, setOf(early.id))
        val second = deliveryPlan(listOf(early), events, emptyList(), now, purchased, setOf(early.id), previous = edited).notifications
        assertEquals(listOf(events[0].key), second.filter { it.originalFire != null }.map { it.key })
    }

    @Test fun aBroughtForwardReminderWhoseEventIsNowLeavesTheSlotToTheNextEdit() {
        val early = rule.copy(leadSeconds = 3600)
        val due = occurrence(0, early)
        val next = occurrence(20, early)
        // An earlier edit brought `due` forward; its event is now, so the walk drops it and the new edit sends `next`.
        val previous = DeliveryPlan(now.plus(NOTIFICATION_HORIZON), emptyList(),
            listOf(due.copy(fire = now.minusSeconds(60), originalFire = due.fire)), emptyList())
        val plan = deliveryPlan(listOf(early), listOf(due, next), emptyList(), now, purchased, setOf(early.id), previous = previous)
        assertEquals(listOf(next.copy(fire = now, originalFire = next.fire)), plan.notifications)
    }

    @Test fun refillKeepsOneBroughtForwardReminderPerRule() {
        val early = rule.copy(leadSeconds = 3600)
        val a = occurrence(10, early)
        val b = occurrence(40, early)
        // A plan an older build wrote, with both overdue reminders of one edit brought forward.
        val old = DeliveryPlan(now.plus(NOTIFICATION_HORIZON), emptyList(),
            listOf(a.copy(fire = now, originalFire = a.fire), b.copy(fire = now, originalFire = b.fire)), emptyList())
        assertEquals(listOf(a.key), old.refill(emptySet(), now, purchased).notifications.map { it.key })
    }

    @Test fun pendingImmediateIsRevalidatedAgainstFreshRulesOccurrencesAndEntitlement() {
        val early = rule.copy(leadSeconds = 1800)
        val original = occurrence(10, early)
        val first = deliveryPlan(listOf(early), listOf(original), emptyList(), now, purchased, setOf(early.id))
        val later = now.plusSeconds(1)
        fun followUp(
            rules: List<AlertRule> = listOf(early),
            occurrences: List<AlertOccurrence> = listOf(original),
            access: ReminderEntitlement = purchased,
            at: Instant = later,
        ) = deliveryPlan(rules, occurrences, emptyList(), at, access, previous = first).notifications
        assertEquals(first.notifications, followUp())
        assertTrue(followUp(rules = emptyList()).isEmpty())
        assertTrue(followUp(rules = listOf(early.copy(enabled = false))).isEmpty())
        assertTrue(followUp(occurrences = emptyList()).isEmpty())
        val edited = early.copy(leadSeconds = 900)
        assertTrue(followUp(rules = listOf(edited), occurrences = listOf(occurrence(10, edited))).isEmpty())
        assertTrue(followUp(access = ReminderEntitlement.FreeDay(later)).isEmpty())
        assertTrue(followUp(at = original.event).isEmpty())
    }
}
