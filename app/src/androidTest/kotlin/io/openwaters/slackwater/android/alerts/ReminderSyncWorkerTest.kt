package io.openwaters.slackwater.android.alerts

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
    private val allowed = AlarmAccess(notificationsAllowed = true, exactAllowed = false)
    private val now = Instant.now()

    private fun pending(entry: AlertOccurrence) = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, entry.key),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)

    /** A reminder due [fireMinutes] from now for an event hours ahead. */
    private fun entry(fireMinutes: Long) =
        AlertOccurrence(UUID.randomUUID(), now.plusSeconds(7200 + fireMinutes * 60), now.plusSeconds(fireMinutes * 60))

    private class Retries : AlarmScheduler.SyncRetries {
        val queued = mutableListOf<Set<String>>()
        var forgotten = 0
        override fun retry(owed: Set<String>) { queued += owed }
        override fun forget() { forgotten++ }
    }

    /** Each call is a scheduler in a new process: it knows only the saved list and what it is handed. */
    private class Device(val app: Context, val file: String) {
        val disk = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val retries = Retries()
        var plan: DeliveryPlan? = null
        fun scheduler(inventory: FailingInventory, at: Instant, access: AlarmAccess = AlarmAccess(true, false)) =
            AlarmScheduler(app, inventory, Clock.fixed(at, ZoneOffset.UTC), { plan }, retries, access)
        fun clear(at: Instant) {
            scheduler(FailingInventory(disk), at).applyPlan(null, at, AlarmAccess(true, false))
            app.deleteSharedPreferences(file)
        }
    }

    private suspend fun failure(block: suspend () -> Unit) = runCatching { block() }.exceptionOrNull()

    @Test fun aFailedReceiverSyncQueuesARetryThatAFreshProcessCompletes() = runBlocking {
        val device = Device(app, "alarm-test-${UUID.randomUUID()}")
        val owed = entry(10)
        // Delivered while the retry waited, so the plan no longer holds it.
        val delivered = entry(15)
        val added = entry(120)
        device.plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(owed), emptyList())
        // After the reminder time, in processes that never saw the failure.
        val later = owed.fire.plusSeconds(60)
        val failing = FailingInventory(device.disk).apply { failing = true }
        try {
            assertTrue(failure { device.scheduler(failing, now).syncOrRetryLater() } is IOException)
            assertEquals(listOf(setOf(owed.key)), device.retries.queued)
            assertNull(pending(owed))

            // A job whose sync fails again retries itself, with nothing new to carry.
            val input = device.retries.queued.single() + delivered.key
            assertEquals(ListenableWorker.Result.retry(), ReminderSyncWorker.run(device.scheduler(failing, later), input) {})
            assertEquals(1, device.retries.queued.size)

            // One that skips an alarm its input lacks queues a job that owes both.
            device.plan = device.plan!!.copy(notifications = listOf(owed, added))
            assertEquals(ListenableWorker.Result.retry(), ReminderSyncWorker.run(device.scheduler(failing, later), input) {})
            assertEquals(setOf(owed.key, added.key), device.retries.queued.last())
            assertNull(pending(owed))

            // Once storage recovers, only the job says the overdue reminder is owed, and it goes now.
            failing.failing = false
            val recovered = device.retries.queued.last()
            assertEquals(ListenableWorker.Result.success(), ReminderSyncWorker.run(device.scheduler(failing, later), recovered) {})
            assertNotNull(pending(owed))
            assertNotNull(pending(added))
            assertNull(pending(delivered))
            assertEquals(setOf(owed.key, added.key), FailingInventory(device.disk).getStringSet("keys", null))
        } finally {
            failing.failing = false
            device.clear(later)
        }
    }

    @Test fun aFailedBootSyncOwesAlarmsTheSavedListStillNames() = runBlocking {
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
            assertTrue(failure { device.scheduler(failing, now).syncOrRetryLater(alarmsCleared = true) } is IOException)
            assertEquals(listOf(setOf(listed.key, promoted.key)), device.retries.queued)
            // Past both reminder times, a listed key would otherwise count as an alarm Android still holds.
            assertEquals(ListenableWorker.Result.success(),
                ReminderSyncWorker.run(device.scheduler(FailingInventory(device.disk), later), device.retries.queued.single()) {})
            assertNotNull(pending(listed))
            assertNotNull(pending(promoted))
        } finally {
            device.clear(later)
        }
    }

    @Test fun deniedNotificationsForgetWhatTheJobOwes() = runBlocking {
        val device = Device(app, "alarm-test-${UUID.randomUUID()}")
        val owed = entry(10)
        device.plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(owed), emptyList())
        try {
            device.scheduler(FailingInventory(device.disk), now, allowed.copy(notificationsAllowed = false)).syncOrRetryLater()
            assertEquals(1, device.retries.forgotten)
            device.scheduler(FailingInventory(device.disk), now).syncOrRetryLater()
            assertEquals(1, device.retries.forgotten)
        } finally {
            device.clear(now)
        }
    }

    @Test fun aFailedRefillStillInstallsTheSavedPlanAndLeavesARetry() = runBlocking {
        val device = Device(app, "alarm-test-${UUID.randomUUID()}")
        val ahead = entry(30)
        device.plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(ahead), emptyList())
        var refillRetries = 0
        var kept: Boolean? = null
        try {
            reschedule(Intent.ACTION_BOOT_COMPLETED, device.scheduler(FailingInventory(device.disk), now),
                refill = { kept = it; throw IOException("refill") }, retry = { refillRetries++ })
            assertEquals(false, kept)
            assertNotNull(pending(ahead))
            assertEquals(1, refillRetries)

            // A failed sync queues the job itself, which refills too, so the refill adds no second one.
            val failing = FailingInventory(device.disk).apply { failing = true }
            device.plan = device.plan!!.copy(notifications = listOf(ahead, entry(40)))
            assertTrue(failure {
                reschedule(Intent.ACTION_TIMEZONE_CHANGED, device.scheduler(failing, now),
                    refill = { kept = it; throw IOException("refill") }, retry = { refillRetries++ })
            } is IOException)
            assertEquals(true, kept)
            assertEquals(1, refillRetries)
            assertEquals(1, device.retries.queued.size)
        } finally {
            device.clear(now)
        }
    }

    @Test fun aJobWhoseRefillFailsStillInstallsWhatItOwesAndRetries() = runBlocking {
        val device = Device(app, "alarm-test-${UUID.randomUUID()}")
        val owed = entry(10)
        device.plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(owed), emptyList())
        val later = owed.fire.plusSeconds(60)
        try {
            val result = ReminderSyncWorker.run(device.scheduler(FailingInventory(device.disk), later), setOf(owed.key)) {
                throw IOException("refill")
            }
            assertEquals(ListenableWorker.Result.retry(), result)
            assertNotNull(pending(owed))
            assertTrue(device.retries.queued.isEmpty())
        } finally {
            device.clear(later)
        }
    }

    @Test fun aNewRetryReplacesTheWaitingOneAndKeepsWhatItOwed() {
        val work = WorkManager.getInstance(app)
        val first = "${UUID.randomUUID()}.1"
        val second = "${UUID.randomUUID()}.2"
        fun waiting() = work.getWorkInfosForUniqueWork(ReminderSyncWorker.NAME).get().filter { !it.state.isFinished }
        try {
            work.cancelUniqueWork(ReminderSyncWorker.NAME).result.get()
            ReminderSyncWorker.retry(app, setOf(first))
            // The first may come from a process that has ended, and only the job says what it owes.
            ReminderSyncWorker.retry(app, setOf(second))
            assertEquals(setOf(first, second), ReminderSyncWorker.owed(waiting().single().tags))

            ReminderSyncWorker.retries(app).forget()
            assertEquals(emptySet<String>(), ReminderSyncWorker.owed(waiting().single().tags))
        } finally {
            work.cancelUniqueWork(ReminderSyncWorker.NAME).result.get()
        }
    }
}
