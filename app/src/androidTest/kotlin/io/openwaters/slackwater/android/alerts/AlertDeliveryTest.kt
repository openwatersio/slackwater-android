package io.openwaters.slackwater.android.alerts

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.res.Configuration
import android.os.LocaleList
import io.openwaters.slackwater.android.R
import android.os.Build
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.platform.app.InstrumentationRegistry
import io.openwaters.slackwater.CurrentEvent
import io.openwaters.slackwater.CurrentEventKind
import io.openwaters.slackwater.CurrentPoint
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.*
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.*
import java.io.File
import java.time.Clock
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class AlertDeliveryTest {
    private val start = Instant.parse("2026-11-06T12:00:00Z")
    private val station = StationIdentity(StationId("fixture"), "Fixture", "", 49.0, -123.0, StationKind.Current)
    private val catalog = object : StationCatalog {
        override suspend fun identities() = listOf(station)
        override suspend fun resolve(id: StationId) = StationResolution.Live(station)
    }
    private val paid = ReminderEntitlement.Purchased

    @Test fun validatesCurrentModelThresholdLeadAndAccessBeforeDelivery() = runBlocking {
        val rule = AlertRule(stationId = station.id, trigger = AlertTrigger.SlackWindowOpens, leadSeconds = 60)
        val event = start.plusSeconds(180)
        val expected = AlertOccurrence(rule.id, event, event.minusSeconds(60))
        var speed = 2.0
        val repository = object : PredictionRepository {
            override suspend fun load(id: StationId, span: TimeSpan, purpose: PredictionPurpose): PredictionResult {
                val series = PredictionSeries.Current(
                    listOf(CurrentPoint(start, -speed), CurrentPoint(start.plusSeconds(600), speed)),
                    listOf(CurrentEvent(start.plusSeconds(300), 0.0, CurrentEventKind.SLACK)), null, null,
                )
                return PredictionResult.Ready(id, span, "fixture", StationCapabilities.HARMONIC_CURRENT, series)
            }
        }
        val verifier = AlertDeliveryVerifier(repository, catalog)
        val plan = deliveryPlan(listOf(rule), listOf(expected), emptyList(), start, paid)
        suspend fun check(candidate: AlertRule? = rule, threshold: Double = 0.5, now: Instant = expected.fire,
                          access: ReminderEntitlement = paid) =
            verifier.verify(expected, candidate, threshold, now, access, plan)?.station
        assertEquals(station, check())
        assertNull(check(null))
        assertNull(check(rule.copy(enabled = false)))
        assertNull(check(rule.copy(leadSeconds = 120)))
        assertNull(check(threshold = 0.0))
        assertNull(check(now = expected.event.plusMillis(1)))
        assertNull(check(now = expected.fire.minusMillis(1)))
        assertNull(check(access = ReminderEntitlement.FreeDay(expected.fire)))
        assertNull(check(access = ReminderEntitlement.Free))
        speed = 0.75
        assertNull(check())
    }

    @Test fun receiverPostsStationAndEventTapWithoutAnActivity() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        val id = StationId("noaa/9449880")
        val access = ReminderAccessStore.get(app)
        val priorAccess = access.current()
        val rules = AlertRuleStore.get(app)
        val plans = DeliveryPlanStore.get(app)
        val now = Instant.now()
        val span = TimeSpan(now.plusSeconds(60), now.plus(NEXT_HIGH_SEARCH))
        val high = AlertRule(stationId = id, trigger = AlertTrigger.TideExtreme(high = true))
        val next = OccurrenceResolver.resolve(high, AndroidPredictionRepository(app), span, ZoneOffset.UTC,
            station.latitude, station.longitude, 0.5).first().event
        // The lead reaches back to now, so the reminder is already due when saved, however far off the high is.
        val rule = high.copy(leadSeconds = next.epochSecond - now.epochSecond)
        val entry = OccurrenceResolver.resolve(rule, AndroidPredictionRepository(app), span, ZoneOffset.UTC,
            station.latitude, station.longitude, 0.5).first()
        try {
            access.update(paid)
            val reconciliation = AlertReconciliation.get(app)
            assertTrue(reconciliation.save(rule.copy(once = entry.event)))
            withTimeout(30000) {
                while (manager.activeNotifications.none { it.tag == entry.key } &&
                    plans.plan.first()?.notifications.orEmpty().none { it.key == entry.key }) delay(50)
            }
            // Dispatch even if Android already woke the receiver; the duplicate must be harmless.
            app.sendBroadcast(AlarmScheduler.intent(app, entry.key))
            val posted = withTimeout(15000) {
                while (manager.activeNotifications.none { it.tag == entry.key }) delay(50)
                manager.activeNotifications.single { it.tag == entry.key }
            }
            val identity = (BundledStationCatalog(app.assets).resolve(id) as StationResolution.Live).identity
            val title = posted.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            assertEquals("${identity.name} - ${app.getString(R.string.notification_high)}", title)
            val destination = AlertDestination.intent(app, id, entry.event)
            val target = PendingIntent.getActivity(app, 0, destination, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            assertNotNull(target)
            assertEquals(target, posted.notification.contentIntent)
            assertEquals(AlertDestination(id, entry.event), AlertDestination.read(destination))
            assertFalse(plans.plan.first()!!.notifications.any { it.key == entry.key })
        } finally {
            manager.cancel(entry.key, 1)
            rules.remove(rule.id)
            access.update(priorAccess)
            plans.refill(setOf(entry.key), Instant.now(), priorAccess)
            AlarmScheduler.get(app).syncLatest()
        }
    }

    @Test fun slackNotificationsShowTheRangeThresholdAndLead() {
        assertPostedCopy(AlertTrigger.SlackWindowOpens, "Slack window", "14:32–15:10, under 0.5 kn · in 30 min",
            windowMinutes = 38, leadSeconds = 1800, delaySeconds = 2)
        assertPostedCopy(AlertTrigger.SlackWindowOpens, "Slack window", "14:32–15:10, under 0.5 kn · in 90 min",
            windowMinutes = 38, leadSeconds = 5400)
        assertPostedCopy(AlertTrigger.SlackWindowOpens, "Slack window", "14:32–15:10, under 0.926 km/h",
            windowMinutes = 38, speedUnit = SpeedUnit.KILOMETRES_PER_HOUR)
        assertPostedCopy(AlertTrigger.SlackWindowOpens, "Slack window", "14:32–15:10, under 0.051 m/s",
            windowMinutes = 38, threshold = 0.1, speedUnit = SpeedUnit.METRES_PER_SECOND)
    }

    @Test fun slackWithoutAWindowOnlyExplainsTheThresholdWhenEnabled() {
        assertPostedCopy(AlertTrigger.SlackWindowOpens, "Slack", "14:32, no window under 0.5 kn", noWindow = true)
        assertPostedCopy(AlertTrigger.SlackWindowOpens, "Slack", "14:32", noWindow = true, threshold = 0.0)
        assertPostedCopy(AlertTrigger.Slack, "Slack", "14:32")
    }

    @Test fun lateNotificationsLeaveOutTheOriginalLead() {
        assertPostedCopy(AlertTrigger.SlackWindowOpens, "Slack window", "14:32–15:10, under 0.5 kn",
            windowMinutes = 38, leadSeconds = 1800, delaySeconds = 45)
        assertPostedCopy(AlertTrigger.SlackWindowOpens, "Slack window", "14:32–15:10, under 0.5 kn",
            windowMinutes = 38, leadSeconds = 1800, delaySeconds = 2, rearmed = true)
    }

    @Test fun otherNotificationTriggersNameTheEventAndKeepTheTideHeight() {
        assertPostedCopy(AlertTrigger.TideExtreme(true), "High tide", "14:32 · 1.50 m", heightM = 1.5)
        assertPostedCopy(AlertTrigger.TideExtreme(false), "Low tide", "14:32 · 0.25 m", heightM = 0.25)
        assertPostedCopy(AlertTrigger.TideExtreme(true, ofDay = true), "Higher high tide", "14:32")
        assertPostedCopy(AlertTrigger.TideExtreme(false, ofDay = true), "Lower low tide", "14:32")
        assertPostedCopy(AlertTrigger.TideCrossing(1.5, true), "Rising past 1.50 m", "14:32")
        assertPostedCopy(AlertTrigger.CurrentPeak(false), "Max ebb", "14:32")
        assertPostedCopy(AlertTrigger.Eclipse, "Lunar eclipse", "14:32")
    }

    private fun assertPostedCopy(trigger: AlertTrigger, title: String, body: String, windowMinutes: Long? = null,
                                 noWindow: Boolean = false, threshold: Double = 0.5, leadSeconds: Long = 0,
                                 delaySeconds: Long = 0, rearmed: Boolean = false, heightM: Double? = null,
                                 speedUnit: SpeedUnit = SpeedUnit.KNOTS) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val config = Configuration(app.resources.configuration).apply { setLocales(LocaleList(Locale.UK)) }
        val context = app.createConfigurationContext(config)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(AlarmScheduler.get(app).access().notificationsAllowed)
        val zone = ZoneOffset.ofHours(-8)
        val place = station.copy(name = "Race Passage", timezone = zone.id)
        val rule = AlertRule(stationId = place.id, trigger = trigger, leadSeconds = leadSeconds)
        val now = ZonedDateTime.now(zone)
        val afternoon = now.with(LocalTime.of(14, 32))
        val event = (if (afternoon > now) afternoon else afternoon.plusDays(1)).toInstant()
        val reminderTime = event.minusSeconds(leadSeconds)
        val postingAt = reminderTime.plusSeconds(delaySeconds)
        val entry = AlertOccurrence(rule.id, event, if (rearmed) postingAt else reminderTime,
            end = windowMinutes?.let { event.plusSeconds(it * 60) }, noWindow = noWindow, heightM = heightM,
            originalFire = reminderTime.takeIf { rearmed })
        try {
            AlertReceiver().post(context, place, rule, entry, ReadingPreferences(speedUnit = speedUnit), threshold, postingAt)
            val posted = runBlocking {
                withTimeout(5000) {
                    while (manager.activeNotifications.none { it.tag == entry.key }) delay(50)
                    manager.activeNotifications.single { it.tag == entry.key }.notification.extras
                }
            }
            assertEquals("Race Passage - $title", posted.getCharSequence(Notification.EXTRA_TITLE).toString())
            val actualBody = posted.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertEquals(body, if (body.endsWith(" min") && actualBody.endsWith(" mins")) actualBody.dropLast(1) else actualBody)
        } finally {
            manager.cancel(entry.key, 1)
        }
    }

    @Test fun zeroLeadPostsDuringItsMinuteAndInputEditsCannotCommitMidDelivery() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        val id = StationId("noaa/9449880")
        val template = AlertRule(stationId = id, trigger = AlertTrigger.TideExtreme(high = true))
        val now = Instant.now()
        val event = OccurrenceResolver.resolve(template, AndroidPredictionRepository(app),
            TimeSpan(now.plusSeconds(120), now.plus(NEXT_HIGH_SEARCH)), ZoneOffset.UTC, 48.0, -123.0, 0.5).first()
        val rule = template.copy(once = event.event)
        val access = ReminderAccessStore.get(app)
        val prior = access.current()
        val rules = AlertRuleStore.get(app)
        val plans = DeliveryPlanStore.get(app)
        val validating = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant {
                validating.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                return event.event.plusMillis(1)
            }
        }
        try {
            access.update(paid)
            assertTrue(AlertReconciliation.get(app).save(rule))
            withTimeout(30000) { plans.plan.first { it?.notifications?.contains(event) == true } }
            coroutineScope {
                val receiving = async(Dispatchers.IO) { AlertReceiver().deliver(app, event.key, clock) }
                assertTrue(validating.await(10, TimeUnit.SECONDS))
                val deleting = async(start = CoroutineStart.UNDISPATCHED) { rules.remove(rule.id) }
                try {
                    assertFalse(deleting.isCompleted)
                    assertTrue(rules.rules.first().any { it.id == rule.id })
                } finally { resume.countDown() }
                receiving.await()
                deleting.await()
            }
            assertTrue(manager.activeNotifications.any { it.tag == event.key })
            manager.cancel(event.key, 1)
            // Even a fresh plan built at an earlier instant cannot revive the consumed minute.
            plans.rebuild(listOf(rule), listOf(event), emptyList(), event.event, paid)
            assertFalse(plans.plan.first()!!.notifications.contains(event))
        } finally {
            resume.countDown()
            manager.cancel(event.key, 1)
            rules.remove(rule.id)
            access.update(prior)
            AlarmScheduler.get(app).syncLatest()
        }
    }

    @Test fun simultaneousBroadcastsClaimOnceAndKeepOtherDueAlarms() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(app.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val job = SupervisorJob()
        try {
            val store = DeliveryPlanStore(PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file })
            val rule = AlertRule(stationId = station.id, trigger = AlertTrigger.Slack, leadSeconds = 600)
            val second = rule.copy(id = UUID.randomUUID(), stationId = StationId("other"))
            val event = start.plusSeconds(600)
            val firstEntry = AlertOccurrence(rule.id, event, start)
            val otherEntry = firstEntry.copy(ruleId = second.id)
            store.rebuild(listOf(rule, second), listOf(firstEntry, otherEntry), emptyList(), start, paid)
            val claims = coroutineScope {
                List(2) { async { store.consume(firstEntry, start.plusSeconds(1), paid, valid = true) } }.awaitAll()
            }
            assertEquals(1, claims.count { it })
            assertEquals(listOf(otherEntry), store.plan.first()!!.notifications)
            assertFalse(store.consume(otherEntry, start.plusSeconds(1), ReminderEntitlement.FreeDay(start), valid = true))
            assertTrue(store.plan.first()!!.notifications.isEmpty())
        } finally {
            job.cancelAndJoin()
            file.delete()
        }
    }

    // #230: speed samples take their nodal corrections from the query's start, so a two-hour query can put this
    // opening a minute earlier than the fourteen-day plan does.
    @Test fun aWindowOpeningIsDeliveredAtTheMinuteItsPlanNamed() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val catalog = BundledStationCatalog(app.assets)
        val sumter = (catalog.resolve(StationId("current:noaa/ACT6651")) as StationResolution.Live).identity
        val rule = AlertRule(stationId = sumter.id, trigger = AlertTrigger.SlackWindowOpens, leadSeconds = 0)
        val planned = Instant.parse("2026-06-01T00:00:00Z")
        val span = planningSpan(rule.leadSeconds, planned)
        val predictions = AndroidPredictionRepository(app)
        val zone = ZoneId.of(sumter.timezone!!)
        val opening = Instant.parse("2026-06-06T11:10:00Z")
        val occurrences = OccurrenceResolver.resolve(rule, predictions, span, zone, sumter.latitude, sumter.longitude, 0.3, planned)
        val plan = deliveryPlan(listOf(rule), occurrences, emptyList(), planned, paid)
        val expected = plan.notifications.single { it.event == opening }
        // The drop: the same window over two hours around it opens at 11:09.
        val around = TimeSpan(opening.minusSeconds(3600), opening.plusSeconds(3600))
        val nearby = OccurrenceResolver.resolve(rule, predictions, around, zone, sumter.latitude, sumter.longitude, 0.3, opening)
        assertEquals(listOf(opening.minusSeconds(60)), nearby.map { it.event })
        val verifier = AlertDeliveryVerifier(predictions, catalog)
        val stale = expected.copy(end = opening)
        val verified = requireNotNull(verifier.verify(stale, rule, 0.3, opening, paid, plan))
        assertEquals(sumter, verified.station)
        assertNotEquals(stale.end, expected.end)
        assertEquals(expected.end, verified.occurrence.end)
    }
}
