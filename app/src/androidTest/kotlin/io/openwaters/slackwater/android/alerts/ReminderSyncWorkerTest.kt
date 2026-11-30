package io.openwaters.slackwater.android.alerts

import android.app.PendingIntent
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import io.openwaters.slackwater.android.core.planning.AlertOccurrence
import io.openwaters.slackwater.android.core.planning.DeliveryPlan
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReminderSyncWorkerTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val now = Instant.now()

    private fun pending(entry: AlertOccurrence) = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, entry.key),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)

    /** A reminder due [fireMinutes] from now for an event hours ahead. */
    private fun entry(fireMinutes: Long) =
        AlertOccurrence(UUID.randomUUID(), now.plusSeconds(7200 + fireMinutes * 60), now.plusSeconds(fireMinutes * 60))

    /** Each call is a scheduler in a new process: it knows only the saved list and the saved plan. */
    private class Device(val app: Context, val file: String) {
        val disk = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        var queued = 0
        var plan: DeliveryPlan? = null
        fun scheduler(inventory: FailingInventory, at: Instant) =
            AlarmScheduler(app, inventory, Clock.fixed(at, ZoneOffset.UTC), { plan }, { queued++ }, AlarmAccess(true, false))
        fun clear(at: Instant) {
            scheduler(FailingInventory(disk), at).applyPlan(null, at, AlarmAccess(true, false))
            app.deleteSharedPreferences(file)
        }
    }

    private suspend fun failure(block: suspend () -> Unit) = runCatching { block() }.exceptionOrNull()

    @Test fun aFailedReceiverSyncQueuesARetryThatAFreshProcessCompletes() = runBlocking {
        val device = Device(app, "alarm-test-${UUID.randomUUID()}")
        val skipped = entry(10)
        val added = entry(120)
        device.plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(skipped), emptyList())
        // After the reminder time, in processes that never saw the failure.
        val later = skipped.fire.plusSeconds(60)
        val failing = FailingInventory(device.disk).apply { failing = true }
        try {
            assertTrue(failure { device.scheduler(failing, now).syncOrRetryLater() } is IOException)
            assertEquals(1, device.queued)
            assertNull(pending(skipped))

            // A job whose sync fails again retries itself, and queues no other.
            device.plan = device.plan!!.copy(notifications = listOf(skipped, added))
            assertEquals(ListenableWorker.Result.retry(), ReminderSyncWorker.run(device.scheduler(failing, later)) {})
            assertEquals(1, device.queued)
            assertNull(pending(skipped))

            // Once storage recovers, the saved plan still holds the overdue reminder, and it goes now.
            failing.failing = false
            assertEquals(ListenableWorker.Result.success(), ReminderSyncWorker.run(device.scheduler(failing, later)) {})
            assertNotNull(pending(skipped))
            assertNotNull(pending(added))
            assertEquals(setOf(skipped.key, added.key), FailingInventory(device.disk).getStringSet("keys", null))
        } finally {
            failing.failing = false
            device.clear(later)
        }
    }

    @Test fun aFailedBootSyncInstallsTheAlarmsTheSavedListStillNames() = runBlocking {
        val device = Device(app, "alarm-test-${UUID.randomUUID()}")
        val listed = entry(10)
        // Promoted from overflow by the boot's refill, so the list must change.
        val promoted = entry(20)
        device.plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(listed, promoted), emptyList())
        val later = promoted.fire.plusSeconds(60)
        // The list saved before the boot; Android has since dropped its alarms.
        device.disk.edit().putStringSet("keys", setOf(listed.key, "${UUID.randomUUID()}.0")).commit()
        assertNull(pending(listed))
        val failing = FailingInventory(device.disk).apply { failNext = 1 }
        try {
            assertTrue(failure { reschedule(device.scheduler(failing, now), refill = {}, retry = {}) } is IOException)
            assertEquals(1, device.queued)
            // Past both reminder times, a listed key no longer counts as an alarm Android still holds.
            assertEquals(ListenableWorker.Result.success(),
                ReminderSyncWorker.run(device.scheduler(FailingInventory(device.disk), later)) {})
            assertNotNull(pending(listed))
            assertNotNull(pending(promoted))
        } finally {
            device.clear(later)
        }
    }

    @Test fun aFailedRefillStillInstallsTheSavedPlanAndLeavesARetry() = runBlocking {
        val device = Device(app, "alarm-test-${UUID.randomUUID()}")
        val ahead = entry(30)
        device.plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(ahead), emptyList())
        var refillRetries = 0
        try {
            reschedule(device.scheduler(FailingInventory(device.disk), now),
                refill = { throw IOException("refill") }, retry = { refillRetries++ })
            assertNotNull(pending(ahead))
            assertEquals(1, refillRetries)

            // A failed sync queues the job itself, which refills too, so the refill adds no second one.
            val failing = FailingInventory(device.disk).apply { failing = true }
            device.plan = device.plan!!.copy(notifications = listOf(ahead, entry(40)))
            assertTrue(failure {
                reschedule(device.scheduler(failing, now), refill = { throw IOException("refill") }, retry = { refillRetries++ })
            } is IOException)
            assertEquals(1, refillRetries)
            assertEquals(1, device.queued)
        } finally {
            device.clear(now)
        }
    }

    @Test fun aJobWhoseRefillFailsStillInstallsTheSavedPlanAndRetries() = runBlocking {
        val device = Device(app, "alarm-test-${UUID.randomUUID()}")
        val overdue = entry(10)
        device.plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(overdue), emptyList())
        val later = overdue.fire.plusSeconds(60)
        try {
            val result = ReminderSyncWorker.run(device.scheduler(FailingInventory(device.disk), later)) {
                throw IOException("refill")
            }
            assertEquals(ListenableWorker.Result.retry(), result)
            assertNotNull(pending(overdue))
            assertEquals(0, device.queued)
        } finally {
            device.clear(later)
        }
    }

    @Test fun aNewRetryReplacesTheWaitingOne() {
        val work = WorkManager.getInstance(app)
        fun waiting() = work.getWorkInfosForUniqueWork(ReminderSyncWorker.NAME).get().filter { !it.state.isFinished }
        try {
            work.cancelUniqueWork(ReminderSyncWorker.NAME).result.get()
            ReminderSyncWorker.retry(app)
            val first = waiting().single().id
            ReminderSyncWorker.retry(app)
            assertNotEquals(first, waiting().single().id)
        } finally {
            work.cancelUniqueWork(ReminderSyncWorker.NAME).result.get()
        }
    }
}
