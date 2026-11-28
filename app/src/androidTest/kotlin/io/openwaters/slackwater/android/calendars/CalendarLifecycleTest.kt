package io.openwaters.slackwater.android.calendars

import android.app.job.JobScheduler
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.android.alerts.ReminderAccessStore
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.station.StationId
import io.openwaters.slackwater.ChsCurrentFit
import io.openwaters.slackwater.android.data.ModelStore
import io.openwaters.slackwater.android.data.ModelKind
import org.json.JSONObject
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CalendarLifecycleTest {
    @Test fun successorReplacesOldCalendarWithoutLosingTheSubscription() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        grantCalendarPermissions(app)
        val old = StationId("ticon/sisimiut-296a-dnk-uhslc_rq")
        val target = StationId("dmi/2991460")
        val access = ReminderAccessStore.get(app)
        val prior = access.current()
        val state = CalendarStateStore.get(app)
        val provider = StationCalendarProvider(app)
        val now = Instant.now()
        val event = StationCalendarEvent(old, "High tide 1.00 m", now.plusSeconds(3600), now.plusSeconds(3660),
            "", java.time.ZoneOffset.UTC, CalendarEventKind.HIGH_TIDE)
        val calendar = provider.reconcile(old, null, "Old Sisimiut", listOf(event), now)
        val repo = CalendarRepository.get(app)
        try {
            access.update(ReminderEntitlement.Purchased)
            state.edit { it.copy(subscriptions = it.subscriptions + StationSubscription(old, calendar, CalendarOrigin.PURCHASED)) }
            assertTrue(repo.reconcile())
            assertTrue(repo.subscriptions.first().none { it.stationId == old })
            assertTrue(repo.subscriptions.first().any { it.stationId == target && !it.pendingDeletion })
            assertEquals(0, provider.count(old, calendar, Instant.now()))
            assertTrue(repo.eventCount(target) > 0)
        } finally {
            repo.unsubscribe(target)
            repo.unsubscribe(old)
            provider.clearFuture(old, calendar, Instant.now(), removeCalendar = true)
            access.update(prior)
        }
    }

    @Test fun incompatibleCurrentRecipeClearsOnlyItsPublishedCalendarWithoutAWriteJournal() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        grantCalendarPermissions(app)
        val id = StationId("chs-active-pass")
        val access = ReminderAccessStore.get(app)
        val prior = access.current()
        val repo = CalendarRepository.get(app)
        val writer = ModelStore(File(app.noBackupFilesDir, "models"))
        val record = JSONObject("""{"offset":1.387,"constituents":[{"name":"M2","amplitude":1.5,"phase":10}]}""")
            .put("recipe", ChsCurrentFit.STAMP).put("fitDays", 60).put("floodDirection", 20).put("ebbDirection", 215)
        try {
            access.update(ReminderEntitlement.Purchased)
            writer.write(id, ModelKind.CURRENT, record)
            assertTrue(repo.subscribe(id))
            assertTrue(repo.eventCount(id) > 0)
            assertNotNull(repo.subscriptions.first().single { it.stationId == id }.publishedSource)
            writer.write(id, ModelKind.CURRENT, record.put("recipe", "incompatible"))
            assertTrue(CalendarStateStore.get(app).state.first().invalidations.isEmpty())
            assertTrue(repo.reconcile())
            assertEquals(0, repo.eventCount(id))
            assertTrue(repo.subscriptions.first().any { it.stationId == id })
        } finally {
            repo.unsubscribe(id)
            writer.remove(id, ModelKind.CURRENT)
            access.update(prior)
        }
    }

    @Test fun expiredTrialClearsFutureEventsAndKeepsTheSubscriptionForPurchase() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        grantCalendarPermissions(app)
        val id = StationId("noaa/9449880")
        val access = ReminderAccessStore.get(app)
        val prior = access.current()
        val repo = CalendarRepository.get(app)
        try {
            access.update(ReminderEntitlement.FreeDay(Instant.now().plusSeconds(3600)))
            assertFalse(repo.canSubscribe(StationId("unknown/calendar")))
            assertTrue(repo.subscribe(id))
            val active = repo.subscriptions.first().single { it.stationId == id }
            assertEquals(CalendarOrigin.FREE_DAY, active.origin)
            val tasks = app.getSystemService(JobScheduler::class.java).allPendingJobs
                .filter { it.service.className == CalendarRefreshService::class.java.name }
            assertTrue(tasks.any { it.isPeriodic && it.isPersisted })
            assertTrue(tasks.any { !it.isPeriodic && it.isPersisted && it.minLatencyMillis > 0 })
            assertTrue(repo.eventCount(id) > 0)

            access.update(ReminderEntitlement.FreeDay(Instant.now()))
            assertTrue(repo.reconcile())
            val paused = repo.subscriptions.first().single { it.stationId == id }
            assertEquals(active.calendarId, paused.calendarId)
            assertEquals(0, repo.eventCount(id))

            val renewedEnd = Instant.now().plusSeconds(86_400)
            access.update(ReminderEntitlement.FreeDay(renewedEnd))
            assertTrue(repo.reconcile())
            val renewed = repo.subscriptions.first().single { it.stationId == id }
            assertEquals(active.calendarId, renewed.calendarId)
            assertEquals(renewedEnd, renewed.trialEnd)
            assertTrue(repo.eventCount(id) > 0)

            access.update(ReminderEntitlement.Purchased)
            access.update(ReminderEntitlement.Free)
            assertTrue(repo.reconcile())
            assertEquals(CalendarOrigin.PURCHASED, repo.subscriptions.first().single { it.stationId == id }.origin)
            assertTrue(repo.eventCount(id) > 0)
        } finally {
            repo.unsubscribe(id)
            access.update(prior)
        }
    }

    /**
     * Alerts §5.1: a subscription whose forecast had no events stays on without a calendar. Its later passes are
     * settled even when the forecast cannot be read, rather than asking JobScheduler to retry with backoff.
     */
    @Test fun aSubscriptionWaitingForItsFirstEventSettlesWithoutACalendar() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        grantCalendarPermissions(app)
        val id = StationId("chs-arran-rapids")
        val access = ReminderAccessStore.get(app)
        val prior = access.current()
        val state = CalendarStateStore.get(app)
        val before = state.state.first()
        val models = ModelStore.get(app)
        val window = (models.read(id, ModelKind.ONLINE_WINDOW) as? io.openwaters.slackwater.android.data.StoredModel.Ready)?.record
        val repo = CalendarRepository.get(app)
        try {
            access.update(ReminderEntitlement.Purchased)
            // No saved predictions, so the plan has no events to publish.
            models.remove(id, ModelKind.ONLINE_WINDOW)
            state.edit { it.copy(subscriptions = listOf(StationSubscription(id, null, CalendarOrigin.PURCHASED, pendingWork = false)),
                invalidations = emptyMap()) }
            assertTrue(repo.reconcile())
            assertNull(state.state.first().subscriptions.single().calendarId)
            assertEquals(0, repo.eventCount(id))
        } finally {
            state.edit { before }
            window?.let { models.write(id, ModelKind.ONLINE_WINDOW, it) }
            access.update(prior)
        }
    }
}
