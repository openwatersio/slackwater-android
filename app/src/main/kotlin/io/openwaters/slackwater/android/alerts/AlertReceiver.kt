package io.openwaters.slackwater.android.alerts

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.PredictionRepository
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.*
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal fun BroadcastReceiver.background(work: suspend () -> Unit) {
    val result = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
        try {
            work()
        } catch (error: Exception) {
            Log.w("Slackwater", "Alert broadcast failed", error)
        } finally {
            result.finish()
        }
    }
}

internal class AlertDeliveryVerifier(
    private val predictions: PredictionRepository,
    private val catalog: StationCatalog,
) {
    /**
     * Resolves [rule] over the span the pass that built [plan] resolved it over. Any other span can name a window's opening
     * a minute apart, since speed samples take their nodal corrections from the query's start (#230).
     */
    suspend fun stationFor(
        expected: AlertOccurrence, rule: AlertRule?, thresholdKnots: Double, now: Instant, entitlement: ReminderEntitlement,
        plan: DeliveryPlan,
    ): StationIdentity? {
        if (expected.fire > now || !expected.isDeliverableAt(now) || !entitlement.allows(now)) return null
        if (rule == null || rule.id != expected.ruleId || !rule.enabled || rule.heightNeedsReview || rule.slackNeedsReview) return null
        val station = (catalog.resolve(rule.stationId) as? StationResolution.Live)?.identity ?: return null
        val zone = station.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
        val span = planningSpan(rule.leadSeconds, plan.plannedAt)
        val current = OccurrenceResolver.resolve(rule, predictions, span, zone, station.latitude, station.longitude, thresholdKnots, now)
        return station.takeIf {
            current.any { it.key == expected.key && it.fire == (expected.originalFire ?: expected.fire) && it.noWindow == expected.noWindow }
        }
    }
}

class AlertReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = AlarmScheduler.occurrenceKey(intent) ?: return
        background { deliver(context.applicationContext, key) }
    }

    internal suspend fun deliver(app: Context, key: String, clock: Clock = Clock.systemUTC()) {
        val scheduler = AlarmScheduler.get(app)
        var failed = false
        try {
            alertInputLock.withLock {
                val plans = DeliveryPlanStore.get(app)
                val plan = plans.plan.first() ?: return@withLock
                val expected = plan.notifications.find { it.key == key } ?: return@withLock
                val rule = AlertRuleStore.get(app).rules.first().find { it.id == expected.ruleId }
                val entitlement = ReminderAccessStore.get(app).current()
                val reading = rule?.let { ReadingPreferencesStore.get(app).preferences.first().getOrThrow() }
                val threshold = rule?.let { reading?.effectiveThresholdKn(it.stationId) } ?: 0.0
                val verifier = AlertDeliveryVerifier(AndroidPredictionRepository(app), BundledStationCatalog(app.assets))
                val station = verifier.stationFor(expected, rule, threshold, clock.instant(), entitlement, plan)
                val valid = station != null && rule != null && scheduler.access().notificationsAllowed
                if (plans.consume(expected, clock.instant(), entitlement, valid) && rule != null && reading != null && station != null) {
                    val postingAt = clock.instant()
                    if (entitlement.allows(postingAt) && expected.isDeliverableAt(postingAt)) {
                        post(app, station, rule, expected, reading.heightUnits())
                    }
                }
            }
        } catch (e: Exception) {
            // If the claim was not saved, the plan still holds the reminder, and the sync below arms it again after a
            // wait. If posting failed after the claim, the plan no longer holds it and nothing is armed.
            if (e !is CancellationException) failed = true
            throw e
        } finally {
            // The claim above is made once; a retry only syncs the plan it saved.
            scheduler.syncOrRetryLater(failedDelivery = key.takeIf { failed })
        }
    }

    private fun post(app: Context, station: StationIdentity, rule: AlertRule, entry: AlertOccurrence, heightUnits: HeightUnits) {
        val zone = station.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
        val locale = app.resources.configuration.locales[0]
        val label = alertNotificationLabel(app, rule.trigger, entry.noWindow, heightUnits)
        val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).withZone(zone).format(entry.event)
        val open = PendingIntent.getActivity(app, 0, AlertDestination.intent(app, station.id, entry.event),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(app, AlarmScheduler.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(station.name)
            .setContentText(app.getString(R.string.alert_subject_time, label, time))
            .setWhen(entry.event.toEpochMilli())
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        app.getSystemService(NotificationManager::class.java).notify(entry.key, 1, notification)
    }
}

private const val REVIEW_TAG = "review."

/** Alerts §6: tells the user a window alert is waiting for them to review or delete it. */
internal fun postSlackReview(app: Context, station: StationIdentity, rule: AlertRule) {
    val open = PendingIntent.getActivity(app, rule.id.hashCode(), AlertDestination.intent(app, station.id, rule.once ?: Instant.now()),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val notification = Notification.Builder(app, AlarmScheduler.CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle(station.name)
        .setContentText(app.getString(R.string.reminder_review))
        .setContentIntent(open)
        .setAutoCancel(true)
        .build()
    app.getSystemService(NotificationManager::class.java).notify(REVIEW_TAG + rule.id, 1, notification)
}

/** Withdraws review notices for rules that no longer need one. */
internal fun withdrawSlackReviews(app: Context, reviewing: Set<java.util.UUID>) {
    val manager = app.getSystemService(NotificationManager::class.java)
    val keep = reviewing.mapTo(mutableSetOf()) { REVIEW_TAG + it }
    manager.activeNotifications.filter { it.tag?.startsWith(REVIEW_TAG) == true && it.tag !in keep }
        .forEach { manager.cancel(it.tag, it.id) }
}

internal fun alertNotificationLabel(context: Context, trigger: AlertTrigger, noWindow: Boolean, heightUnits: HeightUnits): String = when (trigger) {
    AlertTrigger.SlackWindowOpens -> context.getString(if (noWindow) R.string.card_slack else R.string.notification_window_opens)
    AlertTrigger.Slack -> context.getString(R.string.card_slack)
    AlertTrigger.Eclipse -> context.getString(R.string.notification_eclipse_begins)
    is AlertTrigger.CurrentPeak -> context.getString(if (trigger.flood) R.string.chart_max_flood else R.string.chart_max_ebb)
    is AlertTrigger.TideExtreme -> context.getString(if (trigger.high) R.string.notification_high else R.string.notification_low)
    is AlertTrigger.TideCrossing -> tideCrossingName(context.resources, trigger, heightUnits)
}
