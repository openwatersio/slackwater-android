package io.openwaters.slackwater.android.alerts

import io.openwaters.slackwater.android.core.planning.AlertOccurrence
import io.openwaters.slackwater.android.core.planning.DeliveryPlan
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class AlarmSchedulerTest {
    private val now = Instant.parse("2026-11-06T12:00:00Z")
    private val access = AlarmAccess(notificationsAllowed = true, exactAllowed = false)

    private fun occurrence(fire: Long, event: Long) = AlertOccurrence(UUID.randomUUID(), now.plusSeconds(event), now.plusSeconds(fire))

    @Test fun pendingEntriesWithinTheHorizonScheduleAndOverdueOnesGoNowWhileTheirEventIsAhead() {
        val future = occurrence(60, 1800)
        val immediate = occurrence(-1, 1200).copy(originalFire = now.minusSeconds(600))
        val due = occurrence(0, 60)
        // Never delivered, since delivery removes an entry from the plan (#249).
        val overdue = occurrence(-20, 300)
        val passed = occurrence(-10, -1)
        val entries = listOf(future, immediate, due, overdue, passed, occurrence(61, 400))
        val plan = DeliveryPlan(now.plusSeconds(60), emptyList(), entries, listOf(occurrence(10, 300)))
        val expected = mapOf(future.key to future.fire, immediate.key to now, due.key to now, overdue.key to now)
        assertEquals(expected, alarmsToSchedule(plan, now, access))
        assertEquals(expected, alarmsToSchedule(plan, now, access.copy(exactAllowed = true)))
        assertEquals(emptyMap<String, Instant>(), alarmsToSchedule(plan, now, access.copy(notificationsAllowed = false)))

        // One that fell due while denied notifications had cancelled its alarm is not sent late; one still ahead, and
        // an edit's immediate reminder, go as usual.
        val silenced = setOf(overdue.key, future.key, immediate.key)
        assertEquals(expected - overdue.key, alarmsToSchedule(plan, now, access, silenced))

        // After a failed delivery the next try waits.
        val wait = now.plusSeconds(120)
        assertEquals(expected + (overdue.key to wait), alarmsToSchedule(plan, now, access, notBefore = mapOf(overdue.key to wait)))
    }

    @Test fun anOverdueReminderIsArmedOnlyWhileAnAlarmCanStillArriveInItsWindow() {
        // Android holds a new alarm at least five seconds, so one armed in the last seconds would arrive too late.
        val at = now.plusSeconds(1)
        val closing = occurrence(-600, 10)
        val open = occurrence(-600, 12)
        // A zero-lead alert is delivered through its event minute, 12:00:00 to 12:00:59.
        val zeroLead = AlertOccurrence(UUID.randomUUID(), now, now)
        val plan = DeliveryPlan(now.plusSeconds(3600), emptyList(), listOf(closing, open, zeroLead), emptyList())
        assertEquals(mapOf(open.key to at, zeroLead.key to at), alarmsToSchedule(plan, at, access))

        // A retry after a failed delivery gives way to the last time an alarm can still arrive.
        val waits = mapOf(open.key to at.plusSeconds(60), zeroLead.key to at.plusSeconds(60))
        assertEquals(mapOf(open.key to now.plusSeconds(2), zeroLead.key to now.plusSeconds(50)),
            alarmsToSchedule(plan, at, access, notBefore = waits))
    }

    @Test fun aFailedDeliveryWaitsLongerEachTimeUpToAboutAnHour() {
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 32L, 64L, 64L), (1..8).map { deliveryRetryDelay(it).toMinutes() })
        assertEquals(Duration.ofMinutes(1), deliveryRetryDelay(0))
    }
}
