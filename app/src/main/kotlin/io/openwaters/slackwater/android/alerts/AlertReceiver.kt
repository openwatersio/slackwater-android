package io.openwaters.slackwater.android.alerts

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.util.Log
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.PredictionRepository
import io.openwaters.slackwater.android.core.station.*
import io.openwaters.slackwater.android.data.*
import io.openwaters.slackwater.android.map.unitLabel
import io.openwaters.slackwater.android.stations.cardTimeFormatter
import io.openwaters.slackwater.android.stations.kind
import kotlinx.coroutines.sync.withLock
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.Clock
import java.time.Instant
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

internal data class VerifiedAlertDelivery(val station: StationIdentity, val occurrence: AlertOccurrence)

internal class AlertDeliveryVerifier(
    private val predictions: PredictionRepository,
    private val catalog: StationCatalog,
) {
    /**
     * Resolves [rule] over the span the pass that built [plan] resolved it over. Any other span can name a window's opening
     * a minute apart, since speed samples take their nodal corrections from the query's start (#230).
     */
    suspend fun verify(
        expected: AlertOccurrence, rule: AlertRule?, thresholdKnots: Double, now: Instant, entitlement: ReminderEntitlement,
        plan: DeliveryPlan,
    ): VerifiedAlertDelivery? {
        if (expected.fire > now || !expected.isDeliverableAt(now) || !entitlement.allows(now)) return null
        if (rule == null || rule.id != expected.ruleId || !rule.enabled || rule.heightNeedsReview || rule.slackNeedsReview) return null
        val station = (catalog.resolve(rule.stationId) as? StationResolution.Live)?.identity ?: return null
        val span = planningSpan(rule.leadSeconds, plan.plannedAt)
        val current = OccurrenceResolver.resolve(rule, predictions, span, station.plotZone(), station.latitude, station.longitude, thresholdKnots, now)
            .firstOrNull { it.key == expected.key && it.fire == (expected.originalFire ?: expected.fire) && it.noWindow == expected.noWindow }
            ?: return null
        return VerifiedAlertDelivery(station, current.copy(fire = expected.fire, originalFire = expected.originalFire))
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
                val receivedAt = clock.instant()
                val plans = DeliveryPlanStore.get(app)
                val plan = plans.plan.first() ?: return@withLock
                val expected = plan.notifications.find { it.key == key } ?: return@withLock
                val rule = AlertRuleStore.get(app).rules.first().find { it.id == expected.ruleId }
                val entitlement = ReminderAccessStore.get(app).current()
                val reading = rule?.let { ReadingPreferencesStore.get(app).preferences.first().getOrThrow() }
                val threshold = rule?.let { reading?.effectiveThresholdKn(it.stationId) } ?: 0.0
                val verifier = AlertDeliveryVerifier(AndroidPredictionRepository(app), BundledStationCatalog(app.assets))
                val verified = verifier.verify(expected, rule, threshold, receivedAt, entitlement, plan)
                val valid = verified != null && rule != null && scheduler.access().notificationsAllowed
                if (plans.consume(expected, clock.instant(), entitlement, valid) && rule != null && reading != null && verified != null) {
                    val postingAt = clock.instant()
                    if (entitlement.allows(postingAt) && expected.isDeliverableAt(postingAt)) {
                        post(app, verified.station, rule, verified.occurrence, reading, threshold, receivedAt)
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

    internal fun post(app: Context, station: StationIdentity, rule: AlertRule, entry: AlertOccurrence,
                      reading: ReadingPreferences, threshold: Double, receivedAt: Instant) {
        val locale = app.resources.configuration.locales[0]
        val heightUnits = reading.heightUnits(locale)
        val clock = cardTimeFormatter(locale, station.plotZone())
        val label = alertNotificationLabel(app, rule.trigger, entry.noWindow, heightUnits)
        val time = clock.format(entry.event)
        val body = when (rule.trigger) {
            AlertTrigger.SlackWindowOpens -> if (slackWindowIsOff(threshold)) time else {
                val speedUnit = reading.speedUnit
                val value = if (speedUnit == SpeedUnit.KNOTS) formatSpeedValue(threshold, speedUnit.kind, locale) else {
                    NumberFormat.getNumberInstance(locale).apply {
                        maximumFractionDigits = 3
                        minimumFractionDigits = 1
                        roundingMode = RoundingMode.DOWN
                    }.format(threshold * speedUnit.kind.perKnot)
                }
                val speed = app.getString(R.string.card_value_unit, value, app.getString(speedUnit.unitLabel))
                val end = entry.end
                when {
                    entry.noWindow -> app.getString(R.string.calendar_no_window, time, speed)
                    end != null -> app.getString(R.string.calendar_window_range, time, clock.format(end), speed)
                    else -> time
                }
            }
            is AlertTrigger.TideExtreme -> entry.heightM?.let { height ->
                val imperial = heightUnits == HeightUnits.IMPERIAL
                val level = app.getString(R.string.card_value_unit, formatHeightValue(height, imperial, locale),
                    app.getString(if (imperial) R.string.unit_feet else R.string.unit_metres))
                app.getString(R.string.alert_subject_time, time, level)
            } ?: time
            else -> time
        }
        // Give minute-level leads room for normal alarm latency without advertising an overdue lead.
        val leadTolerance = if (rule.leadSeconds % 60 == 0L) 30L else 1L
        val text = if (rule.leadSeconds > 0 && entry.originalFire == null && receivedAt < entry.fire.plusSeconds(leadTolerance)) {
            val lead = app.getString(R.string.notification_lead, notificationLead(rule.leadSeconds, locale))
            app.getString(R.string.alert_subject_time, body, lead)
        } else body
        val open = PendingIntent.getActivity(app, 0, AlertDestination.intent(app, station.id, entry.event),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(app, AlarmScheduler.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("${station.name} - $label")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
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
    AlertTrigger.SlackWindowOpens -> context.getString(if (noWindow) R.string.card_slack else R.string.chart_window)
    AlertTrigger.Slack -> context.getString(R.string.card_slack)
    AlertTrigger.Eclipse -> context.getString(R.string.pdf_lunar)
    is AlertTrigger.CurrentPeak -> context.getString(if (trigger.flood) R.string.chart_max_flood else R.string.chart_max_ebb)
    is AlertTrigger.TideExtreme -> context.getString(if (trigger.high) {
        if (trigger.ofDay) R.string.notification_higher_high else R.string.notification_high
    } else if (trigger.ofDay) R.string.notification_lower_low else R.string.notification_low)
    is AlertTrigger.TideCrossing -> tideCrossingName(context.resources, trigger, heightUnits)
}

private fun notificationLead(seconds: Long, locale: java.util.Locale): String {
    val measure = when {
        seconds % 86_400 == 0L -> Measure(seconds / 86_400, MeasureUnit.DAY)
        seconds % 3_600 == 0L -> Measure(seconds / 3_600, MeasureUnit.HOUR)
        seconds % 60 == 0L -> Measure(seconds / 60, MeasureUnit.MINUTE)
        else -> Measure(seconds, MeasureUnit.SECOND)
    }
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).format(measure)
}
