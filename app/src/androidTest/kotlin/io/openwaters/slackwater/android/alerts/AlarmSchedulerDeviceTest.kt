package io.openwaters.slackwater.android.alerts

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.Context
import io.openwaters.slackwater.android.core.planning.AlertOccurrence
import io.openwaters.slackwater.android.core.planning.DeliveryPlan
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import java.util.UUID
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class AlarmSchedulerDeviceTest {
    @Test fun alarmIdentityUsesDistinctOccurrenceUrisAndImmutableExplicitBroadcasts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val a = AlarmScheduler.intent(context, "event/one")
        val b = AlarmScheduler.intent(context, "event/two")
        fun token(intent: Intent) = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val first = token(a)
        val second = token(b)
        try {
            assertEquals("event/one", AlarmScheduler.occurrenceKey(a))
            assertNull(AlarmScheduler.occurrenceKey(Intent(a).setAction(Intent.ACTION_VIEW)))
            assertEquals(AlertReceiver::class.java.name, a.component!!.className)
            assertEquals(first, token(AlarmScheduler.intent(context, "event/one")))
            assertNotEquals(first, second)
        } finally {
            first.cancel()
            second.cancel()
        }
        AlarmScheduler.get(context).access()
        val notifications = context.getSystemService(NotificationManager::class.java)
        assertNotNull(notifications.getNotificationChannel(AlarmScheduler.CHANNEL_ID))
    }

    @Test fun aSaveAfterAFailedInventoryCommitWritesTheFileEvenWhenMemoryMatches() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "alarm-test-${UUID.randomUUID()}"
        val disk = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val inventory = FailingInventory(disk)
        val scheduler = AlarmScheduler(app, inventory)
        val now = Instant.now()
        val access = AlarmAccess(true, false)
        fun entry(hours: Long) = AlertOccurrence(UUID.randomUUID(), now.plusSeconds(hours * 3600 + 1800), now.plusSeconds(hours * 3600))
        val kept = entry(2)
        val dropped = entry(3)
        val plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(kept, dropped), emptyList())
        fun pending(entry: AlertOccurrence) = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, entry.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        try {
            scheduler.applyPlan(plan, now, access)
            inventory.failing = true
            val shorter = plan.copy(notifications = listOf(kept))
            assertThrows(IOException::class.java) { scheduler.applyPlan(shorter, now, access) }
            inventory.failing = false
            assertEquals(setOf(kept.key), inventory.getStringSet("keys", null))
            assertEquals(setOf(kept.key, dropped.key), disk.getStringSet("keys", null))

            // While the file still cannot be written, a pass still installs alarms the file already lists. Cancel the
            // kept alarm first, so only this pass can install it again.
            pending(kept)!!.cancel()
            inventory.failing = true
            assertThrows(IOException::class.java) { scheduler.applyPlan(shorter, now, access) }
            inventory.failing = false
            assertNotNull(pending(kept))

            // The same plan again: the alarms are already right, and the file catches up with memory.
            scheduler.applyPlan(shorter, now, access)
            assertEquals(setOf(kept.key), FailingInventory(disk).getStringSet("keys", null))

            // When only the first commit fails, the old list goes back to the file too.
            val failedBefore = inventory.failed
            inventory.failNext = 1
            assertThrows(IOException::class.java) { scheduler.applyPlan(plan, now, access) }
            assertEquals("Only the first commit fails; the restore saves", failedBefore + 1, inventory.failed)
            assertNull(pending(dropped))
            assertEquals(setOf(kept.key), inventory.getStringSet("keys", null))
            assertEquals(setOf(kept.key), FailingInventory(disk).getStringSet("keys", null))
        } finally {
            inventory.failing = false
            scheduler.applyPlan(null, now, access)
            app.deleteSharedPreferences(file)
        }
    }

    @Test fun aFailedInventoryCommitListsNoAlarmItSkippedAndTheNextPassInstallsIt() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "alarm-test-${UUID.randomUUID()}"
        val inventory = FailingInventory(app.getSharedPreferences(file, Context.MODE_PRIVATE))
        val scheduler = AlarmScheduler(app, inventory)
        val now = Instant.now()
        val access = AlarmAccess(true, false)
        // Hours ahead, so neither alarm can fire while the test runs.
        fun entry(hours: Long) = AlertOccurrence(UUID.randomUUID(), now.plusSeconds(hours * 3600 + 1800), now.plusSeconds(hours * 3600))
        val installed = entry(2)
        val added = entry(3)
        fun pending(entry: AlertOccurrence) = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, entry.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        val plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(installed, added), emptyList())
        try {
            scheduler.applyPlan(plan.copy(notifications = listOf(installed)), now, access)
            assertNotNull(pending(installed))

            inventory.failing = true
            assertThrows(IOException::class.java) { scheduler.applyPlan(plan, now, access) }
            inventory.failing = false
            assertNull(pending(added))
            assertEquals(setOf(installed.key), inventory.getStringSet("keys", null))

            // Past its reminder time, the skipped alarm goes now, as a delayed one would. LateReminderTest covers a new
            // process.
            scheduler.applyPlan(plan, added.fire.plusSeconds(1), access)
            assertNotNull(pending(added))
            // The first entry's event has passed by then, so its alarm is gone.
            assertEquals(setOf(added.key), inventory.getStringSet("keys", null))

            // Denying notifications cancels the alarm a failed sync skipped, as it does installed ones; once its
            // reminder time has passed, allowing them again does not send it late, even from a new process.
            val later = entry(5)
            val laterPlan = plan.copy(notifications = listOf(later))
            inventory.failing = true
            assertThrows(IOException::class.java) { scheduler.applyPlan(laterPlan, now, access) }
            inventory.failing = false
            scheduler.applyPlan(laterPlan, now, access.copy(notificationsAllowed = false))
            AlarmScheduler(app, FailingInventory(app.getSharedPreferences(file, Context.MODE_PRIVATE)))
                .applyPlan(laterPlan, later.fire.plusSeconds(1), access)
            assertNull(pending(later))

            // Allowed again while it is ahead, it is installed as usual, and if Android never delivers it, a pass after
            // its reminder time sends it.
            val last = entry(6)
            val lastPlan = plan.copy(notifications = listOf(last))
            scheduler.applyPlan(lastPlan, now, access.copy(notificationsAllowed = false))
            assertNull(pending(last))
            scheduler.applyPlan(lastPlan, now, access)
            assertNotNull(pending(last))
            scheduler.applyPlan(lastPlan, last.fire.plusSeconds(1), access)
            assertNotNull(pending(last))
        } finally {
            inventory.failing = false
            scheduler.applyPlan(null, now, access)
            app.deleteSharedPreferences(file)
        }
    }

    @Test fun aDenialWhoseRecordCannotBeSavedCancelsNothing() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "alarm-test-${UUID.randomUUID()}"
        val inventory = FailingInventory(app.getSharedPreferences(file, Context.MODE_PRIVATE))
        val now = Instant.now()
        val access = AlarmAccess(true, false)
        val entry = AlertOccurrence(UUID.randomUUID(), now.plusSeconds(3 * 3600), now.plusSeconds(2 * 3600))
        val plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(entry), emptyList())
        fun pending() = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, entry.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        try {
            AlarmScheduler(app, inventory).applyPlan(plan, now, access)
            assertNotNull(pending())
            // A new process after the denial would not know the reminder was cancelled, so the alarm stays, and
            // delivery drops it while notifications are denied.
            inventory.failing = true
            assertThrows(IOException::class.java) {
                AlarmScheduler(app, inventory).applyPlan(plan, now, access.copy(notificationsAllowed = false))
            }
            inventory.failing = false
            assertNotNull(pending())
            assertNull(FailingInventory(app.getSharedPreferences(file, Context.MODE_PRIVATE)).getStringSet("silenced", null)
                ?.takeIf { it.isNotEmpty() })
        } finally {
            inventory.failing = false
            AlarmScheduler(app, inventory).applyPlan(null, now, access)
            app.deleteSharedPreferences(file)
        }
    }

    @Test fun anOverdueAlarmTooCloseToItsEventToArmAgainKeepsItsToken() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "alarm-test-${UUID.randomUUID()}"
        val inventory = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val scheduler = AlarmScheduler(app, inventory)
        val now = Instant.now()
        val access = AlarmAccess(true, false)
        val entry = AlertOccurrence(UUID.randomUUID(), now.plusSeconds(3 * 3600), now.plusSeconds(2 * 3600))
        val plan = DeliveryPlan(now.plusSeconds(86_400), emptyList(), listOf(entry), emptyList())
        fun pending() = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, entry.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        try {
            scheduler.applyPlan(plan, now, access)
            val first = pending()
            assertNotNull(first)
            // Seconds before the event, Android may still deliver the alarm it holds; a replacement could not arrive.
            scheduler.applyPlan(plan, entry.event.minusSeconds(3), access)
            assertEquals(first, pending())
            assertEquals(setOf(entry.key), inventory.getStringSet("keys", null))

            // So does the retry alarm a failed delivery left, which Android may still hold.
            val retrying = AlarmScheduler(app, inventory, Clock.fixed(entry.event.minusSeconds(40), ZoneOffset.UTC),
                { plan }, { }, access)
            runBlocking { retrying.syncOrRetryLater(failedDelivery = entry.key) }
            assertNotNull(pending())
            retrying.applyPlan(plan, entry.event.minusSeconds(3), access)
            assertNotNull(pending())
        } finally {
            scheduler.applyPlan(null, now, access)
            app.deleteSharedPreferences(file)
        }
    }

    @Test fun repeatRestoreAndPermissionDenialCancelOnlyTrackedAlarms() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "alarm-test-${UUID.randomUUID()}"
        val inventory = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val scheduler = AlarmScheduler(app, inventory)
        val now = Instant.now()
        val event = now.plusSeconds(7200)
        val entry = AlertOccurrence(UUID.randomUUID(), event, now.plusSeconds(3600))
        val plan = DeliveryPlan(event, emptyList(), listOf(entry), emptyList())
        val approximate = AlarmAccess(true, false)
        fun pending() = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, entry.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        try {
            scheduler.applyPlan(plan, now, approximate)
            val first = pending()
            assertNotNull(first)
            AlarmScheduler(app, inventory).applyPlan(plan, now, approximate)
            assertEquals(first, pending())
            scheduler.applyPlan(plan, entry.fire.plusSeconds(1), approximate)
            assertEquals("An overdue alarm is armed again under its original token", first, pending())
            scheduler.applyPlan(plan, now, approximate.copy(notificationsAllowed = false))
            assertNull(pending())
            scheduler.applyPlan(plan, now, approximate)
            scheduler.applyPlan(null, now, approximate)
            assertNull(pending())
        } finally {
            scheduler.applyPlan(null, now, approximate)
            app.deleteSharedPreferences(file)
        }
    }
}
