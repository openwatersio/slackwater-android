package io.openwaters.slackwater.android.alerts

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.core.planning.AlertOccurrence
import io.openwaters.slackwater.android.core.planning.AlertRule
import io.openwaters.slackwater.android.core.planning.AlertTrigger
import io.openwaters.slackwater.android.core.planning.ReminderEntitlement
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.android.data.DeliveryPlanStore
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** #249: a reminder whose time passes while no alarm holds it is sent late, once, when the app next syncs. */
class LateReminderTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val paid = ReminderEntitlement.Purchased
    private val access = AlarmAccess(notificationsAllowed = true, exactAllowed = false)
    private val now = Instant.now()
    private val rule = AlertRule(stationId = StationId("test"), trigger = AlertTrigger.TideExtreme(high = false), leadSeconds = 1800)
    // Hours ahead, so no alarm a test installs can fire while it runs.
    private val event = now.plusSeconds(3 * 3600)
    private val entry = AlertOccurrence(rule.id, event, event.minusSeconds(rule.leadSeconds))
    // Past the reminder time, with the event still ahead.
    private val later = entry.fire.plusSeconds(60)

    private object NoRetries : AlarmScheduler.SyncRetries {
        override fun retry() = Unit
    }

    /** What survives a process: the plan file and the alarm list's file. Each [start] is a new process. */
    private inner class Device {
        val planFile = File(app.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val inventoryName = "alarm-test-${UUID.randomUUID()}"
        val disk = app.getSharedPreferences(inventoryName, Context.MODE_PRIVATE)
        private var process: Job? = null
        lateinit var plans: DeliveryPlanStore

        /** Ends the last process, so its unsaved memory is gone, and opens the plan file again. */
        suspend fun start() {
            process?.cancelAndJoin()
            val job = SupervisorJob().also { process = it }
            plans = DeliveryPlanStore(PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { planFile })
        }

        fun scheduler(inventory: FailingInventory, at: Instant) =
            AlarmScheduler(app, inventory, Clock.fixed(at, ZoneOffset.UTC), { plans.plan.first() }, NoRetries, access)

        /** The app's pass at [at]: the rule resolves to the same event, and the plan is rebuilt from the saved one. */
        suspend fun reconcile(at: Instant) = plans.rebuild(listOf(rule), listOf(entry), emptyList(), at, paid)

        suspend fun clear() {
            scheduler(FailingInventory(disk), later).applyPlan(null, later, access)
            process?.cancelAndJoin()
            planFile.delete()
            app.deleteSharedPreferences(inventoryName)
        }
    }

    private fun pending(key: String) = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, key),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)

    private suspend fun failure(block: suspend () -> Unit) = runCatching { block() }.exceptionOrNull()

    @Test fun aReminderMissedWhileStorageFailedIsSentOnceAfterARestart() = runBlocking {
        val device = Device()
        try {
            device.start()
            device.reconcile(now)
            // The alarm list cannot be saved, so the pass installs no alarm, and the process dies before storage recovers.
            val failing = FailingInventory(device.disk).apply { failing = true }
            assertTrue(failure { device.scheduler(failing, now).syncLatest() } is IOException)
            assertNull(pending(entry.key))

            // The reminder time passes. The next process knows nothing the last one held in memory.
            device.start()
            device.reconcile(later)
            assertEquals(listOf(entry), device.plans.plan.first()!!.notifications)
            device.scheduler(FailingInventory(device.disk), later).syncLatest()
            assertNotNull("The missed reminder goes now", pending(entry.key))

            // Delivered once; a second broadcast for it, such as the alarm a later pass armed again, sends nothing.
            assertTrue(device.plans.consume(entry, later.plusSeconds(1), paid, valid = true))
            assertFalse(device.plans.consume(entry, later.plusSeconds(2), paid, valid = true))

            // Another restart does not send it again.
            device.start()
            device.reconcile(later.plusSeconds(120))
            assertTrue(device.plans.plan.first()!!.notifications.isEmpty())
            device.scheduler(FailingInventory(device.disk), later.plusSeconds(120)).syncLatest()
            assertNull(pending(entry.key))
        } finally {
            device.clear()
        }
    }

    @Test fun aReminderAlreadySentIsNotSentAgainAfterARestart() = runBlocking {
        val device = Device()
        try {
            device.start()
            device.reconcile(now)
            device.scheduler(FailingInventory(device.disk), now).syncLatest()
            assertNotNull(pending(entry.key))

            // The alarm fires and the reminder is sent; the process dies before the sync that follows delivery, so the
            // alarm list still names it.
            assertTrue(device.plans.consume(entry, later, paid, valid = true))
            assertEquals(setOf(entry.key), device.disk.getStringSet("keys", null))

            // A foreground pass in the next process.
            device.start()
            device.reconcile(later.plusSeconds(60))
            device.scheduler(FailingInventory(device.disk), later.plusSeconds(60)).syncLatest()
            assertNull(pending(entry.key))
            assertFalse(device.plans.consume(entry, later.plusSeconds(61), paid, valid = true))

            // A boot's refill and sync.
            device.start()
            reschedule(device.scheduler(FailingInventory(device.disk), later.plusSeconds(120)),
                refill = { device.plans.refill(emptySet(), later.plusSeconds(120), paid) }, retry = {})
            assertTrue(device.plans.plan.first()!!.notifications.isEmpty())
            assertNull(pending(entry.key))
        } finally {
            device.clear()
        }
    }

    @Test fun aReminderWhoseTimePassedWhileThePhoneWasOffIsSentAfterBoot() = runBlocking {
        val device = Device()
        try {
            device.start()
            device.reconcile(now)
            device.scheduler(FailingInventory(device.disk), now).syncLatest()
            // The phone is off at the reminder time, and Android drops every alarm.
            pending(entry.key)!!.let {
                app.getSystemService(AlarmManager::class.java).cancel(it)
                it.cancel()
            }

            device.start()
            reschedule(device.scheduler(FailingInventory(device.disk), later),
                refill = { device.plans.refill(emptySet(), later, paid) }, retry = {})
            assertEquals(listOf(entry), device.plans.plan.first()!!.notifications)
            assertNotNull("The reminder goes now, while its event is ahead", pending(entry.key))
            assertTrue(device.plans.consume(entry, later.plusSeconds(1), paid, valid = true))
        } finally {
            device.clear()
        }
    }
}
