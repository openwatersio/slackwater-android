package io.openwaters.slackwater.android.data

import android.app.PendingIntent
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.alerts.AlarmAccess
import io.openwaters.slackwater.android.alerts.AlarmScheduler
import io.openwaters.slackwater.android.alerts.FailingInventory
import io.openwaters.slackwater.android.core.planning.AlertOccurrence
import io.openwaters.slackwater.android.core.planning.AlertRule
import io.openwaters.slackwater.android.core.planning.AlertTrigger
import io.openwaters.slackwater.android.core.planning.ReminderEntitlement
import io.openwaters.slackwater.android.core.station.StationId
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.flow.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlertPassQueueTest {
    @Test fun observesSubsequentInputsAfterAStoreReadFails() = runBlocking {
        var attempts = 0
        val inputs = flow {
            if (attempts++ == 0) throw IOException("temporary read failure")
            emit(1)
            emit(2)
        }
        assertEquals(listOf(1, 2), inputs.retryAlertReads(backoffMillis = 1).toList())
    }

    @Test fun overlappingChangesProduceOneSerialFollowUpWithAllNewRules() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val started = Channel<Set<UUID>>(Channel.UNLIMITED)
            val finish = Channel<Unit>()
            val queue = AlertPassQueue(scope, sync = {}) {
                started.send(it)
                finish.receive()
            }
            queue.request()
            assertEquals(emptySet<UUID>(), withTimeout(5000) { started.receive() })
            val ids = List(3) { UUID.randomUUID() }
            ids.forEach(queue::request)
            repeat(5) { queue.request() }
            assertTrue(started.tryReceive().isFailure)
            finish.send(Unit)
            assertEquals(ids.toSet(), withTimeout(5000) { started.receive() })
            finish.send(Unit)
            queue.request()
            assertEquals(emptySet<UUID>(), withTimeout(5000) { started.receive() })
        } finally {
            scope.cancel()
        }
    }

    @Test fun aFailedAlarmSyncRunsAgainWithoutAnotherChange() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val syncs = Channel<Int>(Channel.UNLIMITED)
            val planned = Channel<Set<UUID>>(Channel.UNLIMITED)
            var attempts = 0
            val queue = AlertPassQueue(scope, sync = {
                val attempt = ++attempts
                syncs.send(attempt)
                if (attempt <= 2) throw IOException("temporary alarm inventory failure")
            }, retryMillis = 1) { planned.send(it) }
            val rule = UUID.randomUUID()
            queue.request(rule)
            assertEquals(setOf(rule), withTimeout(5000) { planned.receive() })
            assertEquals(listOf(1, 2, 3), List(3) { withTimeout(5000) { syncs.receive() } })
            // The retries replan without the edit, and stop once a sync succeeds.
            assertEquals(listOf(emptySet<UUID>(), emptySet()), List(2) { withTimeout(5000) { planned.receive() } })
            delay(200)
            assertTrue(syncs.tryReceive().isFailure)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aRetryThatCannotPlanKeepsRetrying() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val syncs = Channel<Int>(Channel.UNLIMITED)
            var plans = 0
            var attempts = 0
            val queue = AlertPassQueue(scope, sync = {
                syncs.send(++attempts)
                if (attempts == 1) throw IOException("temporary alarm inventory failure")
            }, retryMillis = 1) {
                if (++plans == 2) throw IOException("temporary plan store failure")
            }
            queue.request()
            assertEquals(listOf(1, 2), List(2) { withTimeout(5000) { syncs.receive() } })
            assertEquals(3, plans)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aPlanRuntimeFailureKeepsTheEditAndTheNextPassReplacesADamagedPlan() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val planFile = File(app.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val storeJob = SupervisorJob()
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(storeJob + Dispatchers.IO)) { planFile }
        val store = DeliveryPlanStore(data)
        val start = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS)
        val rule = AlertRule(stationId = StationId("test"), trigger = AlertTrigger.TideExtreme(high = false), leadSeconds = 1800)
        val occurrence = AlertOccurrence(rule.id, start, start.minusSeconds(rule.leadSeconds))
        val planned = Channel<Result<Set<UUID>>>(Channel.UNLIMITED)
        val synced = Channel<Unit>(Channel.UNLIMITED)
        val failNext = AtomicBoolean(true)
        val queue = AlertPassQueue(queueScope, sync = { synced.send(Unit) }) { ids ->
            runCatching {
                check(!failNext.getAndSet(false)) { "prediction failure" }
                store.rebuild(listOf(rule), listOf(occurrence), emptyList(), start.minus(1, ChronoUnit.DAYS),
                    ReminderEntitlement.Purchased, ids)
                ids
            }.also { planned.send(it) }.getOrThrow()
        }
        try {
            data.edit { it[stringPreferencesKey("deliveryPlan.v1")] = "{\"horizon\":" }
            queue.request(rule.id)
            assertTrue(withTimeout(5000) { planned.receive() }.isFailure)

            // The plan failed before it saved the edit, so the next pass still carries it, and its rebuild replaces
            // the damaged plan.
            queue.request()
            assertEquals(setOf(rule.id), withTimeout(5000) { planned.receive() }.getOrThrow())
            withTimeout(5000) { synced.receive() }
            assertTrue("Only the pass that planned syncs alarms", synced.tryReceive().isFailure)
            assertEquals(listOf(occurrence.key), store.plan.first()!!.notifications.map { it.key })
        } finally {
            queueScope.cancel()
            storeJob.cancelAndJoin()
            planFile.delete()
        }
    }

    @Test fun anAlarmSyncRuntimeFailureLeavesLaterPassesRunning() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val planFile = File(app.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val inventoryName = "alarm-test-${UUID.randomUUID()}"
        val scheduler = AlarmScheduler(app, app.getSharedPreferences(inventoryName, Context.MODE_PRIVATE))
        val alarmAccess = AlarmAccess(notificationsAllowed = true, exactAllowed = false)
        val storeJob = SupervisorJob()
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(storeJob + Dispatchers.IO)) { planFile }
        val store = DeliveryPlanStore(data)
        val now = Instant.now()
        // Days ahead, so the test's alarm cannot fire while it runs.
        val event = now.plus(2, ChronoUnit.DAYS)
        val rule = AlertRule(stationId = StationId("test"), trigger = AlertTrigger.TideExtreme(high = false), leadSeconds = 1800)
        val occurrence = AlertOccurrence(rule.id, event, event.minusSeconds(rule.leadSeconds))
        val planned = Channel<Set<UUID>>(Channel.UNLIMITED)
        val synced = Channel<Result<Unit>>(Channel.UNLIMITED)
        val failNext = AtomicBoolean(true)
        val queue = AlertPassQueue(
            queueScope,
            sync = {
                runCatching {
                    // As AlarmManager or a missing token would throw at runtime.
                    check(!failNext.getAndSet(false)) { "AlarmManager failure" }
                    scheduler.applyPlan(store.plan.first(), now, alarmAccess)
                }.also { synced.send(it) }.getOrThrow()
            },
        ) { ids ->
            store.rebuild(listOf(rule), listOf(occurrence), emptyList(), now, ReminderEntitlement.Purchased, ids)
            planned.send(ids)
        }
        fun token() = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, occurrence.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        try {
            queue.request(rule.id)
            assertEquals(setOf(rule.id), withTimeout(5000) { planned.receive() })
            assertTrue(withTimeout(5000) { synced.receive() }.isFailure)
            assertNull(token())

            // The saved plan already holds the edit, so the next pass must not replay it.
            queue.request()
            assertEquals(emptySet<UUID>(), withTimeout(5000) { planned.receive() })
            assertTrue(withTimeout(5000) { synced.receive() }.isSuccess)
            assertNotNull("The next pass installs the reminder", token())
        } finally {
            queueScope.cancel()
            scheduler.applyPlan(null, now, alarmAccess)
            storeJob.cancelAndJoin()
            planFile.delete()
            app.deleteSharedPreferences(inventoryName)
        }
    }

    // Alerts §6 at 96567d88: one immediate reminder per rule edit, even when the alarm sync after the plan fails.
    @Test fun aFailedAlarmSyncAfterTheSavedPlanDoesNotReplayTheEdit() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val planFile = File(app.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val inventoryName = "alarm-test-${UUID.randomUUID()}"
        val inventory = FailingInventory(app.getSharedPreferences(inventoryName, Context.MODE_PRIVATE))
        val scheduler = AlarmScheduler(app, inventory)
        val alarmAccess = AlarmAccess(notificationsAllowed = true, exactAllowed = false)
        val entitlement = ReminderEntitlement.Purchased
        val storeJob = SupervisorJob()
        val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // Days ahead, so the test's alarms cannot fire while it runs.
        val start = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS)
        val lows = listOf(start.plusSeconds(40 * 60), start.plusSeconds(12 * 3600 + 50 * 60))
        var rule = AlertRule(stationId = StationId("test"), trigger = AlertTrigger.TideExtreme(high = false), leadSeconds = 1800)
        var now = start
        val store = DeliveryPlanStore(PreferenceDataStoreFactory.create(scope = CoroutineScope(storeJob + Dispatchers.IO)) { planFile })
        val planned = Channel<Set<UUID>>(Channel.UNLIMITED)
        val synced = Channel<Unit>(Channel.UNLIMITED)
        val queue = AlertPassQueue(
            queueScope,
            sync = {
                try {
                    scheduler.applyPlan(store.plan.first(), now, alarmAccess)
                } finally {
                    synced.send(Unit)
                }
            },
            // Each pass below is one the test asks for, so the failed sync's retry must not run in between.
            retryMillis = 3_600_000,
        ) { ids ->
            try {
                val occurrences = lows.map { AlertOccurrence(rule.id, it, it.minusSeconds(rule.leadSeconds)) }
                store.rebuild(listOf(rule), occurrences, emptyList(), now, entitlement, ids)
            } finally {
                planned.send(ids)
            }
        }
        suspend fun pass(newRule: UUID? = null): Set<UUID> {
            queue.request(newRule)
            return withTimeout(5000) { planned.receive().also { synced.receive() } }
        }
        fun token(key: String) = PendingIntent.getBroadcast(app, 0, AlarmScheduler.intent(app, key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        try {
            pass(rule.id)
            assertEquals(lows, store.plan.first()!!.notifications.map { it.event })

            // The lead becomes a day, so both lows are overdue; the edit brings the first one forward. The sync
            // installs its alarm, then fails to commit the inventory that drops the second low's alarm. Cancel the
            // first low's alarm beforehand, so only the edit's sync can install it again.
            rule = rule.copy(leadSeconds = 86_400)
            val firstKey = "${rule.id}.${lows.first().epochSecond}"
            token(firstKey)!!.cancel()
            assertNull(token(firstKey))
            inventory.failing = true
            assertEquals(setOf(rule.id), pass(rule.id))
            inventory.failing = false
            val due = store.plan.first()!!.notifications.single()
            assertEquals(firstKey, due.key)
            assertEquals(now, due.fire)
            assertEquals(1, inventory.failed)
            // The failed commit still lists only the edit's alarm, the one that exists; the second low's was cancelled.
            assertEquals(setOf(firstKey), inventory.getStringSet("keys", null))
            assertNull(token("${rule.id}.${lows.last().epochSecond}"))
            assertNotNull("The edit's alarm is installed before the commit fails", token(due.key))

            // Android delivers it before the next pass.
            now = start.plusSeconds(60)
            assertTrue(store.consume(due, now, entitlement, valid = true))

            now = start.plusSeconds(120)
            assertEquals(emptySet<UUID>(), pass())
            assertEquals(emptyList<AlertOccurrence>(), store.plan.first()!!.notifications)
        } finally {
            queueScope.cancel()
            inventory.failing = false
            scheduler.applyPlan(null, now, alarmAccess)
            storeJob.cancelAndJoin()
            planFile.delete()
            app.deleteSharedPreferences(inventoryName)
        }
    }
}
