package io.openwaters.slackwater.android.data

import android.content.Context
import android.util.Log
import io.openwaters.slackwater.android.alerts.AlarmScheduler
import io.openwaters.slackwater.android.alerts.ReminderAccessStore
import io.openwaters.slackwater.android.alerts.activeAt
import io.openwaters.slackwater.android.alerts.postSlackReview
import io.openwaters.slackwater.android.alerts.withdrawSlackReviews
import io.openwaters.slackwater.android.core.planning.*
import io.openwaters.slackwater.android.core.prediction.TimeSpan
import io.openwaters.slackwater.android.core.station.StationIdentity
import io.openwaters.slackwater.android.core.station.StationResolution
import java.io.IOException
import java.time.DateTimeException
import java.time.Clock
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/** A transient store failure must not detach the process from future changes. */
internal fun <T> Flow<T>.retryAlertReads(backoffMillis: Long = 1000): Flow<T> =
    retryWhen { cause, attempt ->
        if (cause !is IOException) return@retryWhen false
        if (attempt == 0L) Log.w("Slackwater", "Alert inputs unavailable; will retry", cause)
        delay(backoffMillis * (1L shl attempt.coerceAtMost(6).toInt()))
        true
    }

/**
 * Each pass reads the latest inputs, saves a plan, then installs its alarms. Changes during a pass wake the same
 * worker once more. A failed alarm sync wakes it again after a backoff that starts at [retryMillis].
 */
internal class AlertPassQueue(
    scope: CoroutineScope,
    sync: suspend () -> Unit,
    retryMillis: Long = 1000,
    plan: suspend (Set<UUID>) -> Unit,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val saved = mutableSetOf<UUID>()

    init {
        scope.launch {
            // Only this worker touches these.
            var syncFailures = 0
            var retry: Job? = null
            fun retryLater() {
                val wait = retryMillis * (1L shl syncFailures.coerceAtMost(6))
                syncFailures++
                retry?.cancel()
                retry = launch {
                    delay(wait)
                    request()
                }
            }
            for (signal in wake) {
                val ids = synchronized(saved) { saved.toSet().also { saved.clear() } }
                // Any failure is caught, not only storage errors, so one bad pass cannot end this worker and crash the
                // process. Only this worker's own cancellation ends it.
                try {
                    plan(ids)
                } catch (e: Exception) {
                    ensureActive()
                    synchronized(saved) { saved.addAll(ids) }
                    // A retry that cannot plan keeps retrying, or the failed sync's alarms wait for another change.
                    if (syncFailures > 0) retryLater()
                    else Log.w("Slackwater", "Could not plan reminders; retrying on the next change", e)
                    continue
                }
                // The saved plan holds the edits and their immediate reminders, so a failure here must not hand the
                // edits to the next pass, which would bring forward another reminder (alerts §6 at 96567d88).
                try {
                    sync()
                    syncFailures = 0
                    retry?.cancel()
                } catch (e: Exception) {
                    ensureActive()
                    // A reminder planned in this pass may be due before any other change arrives, so try again soon.
                    if (syncFailures == 0) Log.w("Slackwater", "Could not install reminder alarms; will retry", e)
                    retryLater()
                }
            }
        }
    }

    fun request(newRule: UUID? = null) {
        synchronized(saved) {
            newRule?.let(saved::add)
            wake.trySend(Unit)
        }
    }
}

class AlertReconciliation private constructor(context: Context) {
    private val app = context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clock = Clock.systemUTC()
    private val rules = AlertRuleStore.get(context)
    private val preferences = ReadingPreferencesStore.get(context)
    private val models = ModelStore.get(context)
    private val catalog = BundledStationCatalog(context.assets)
    private val predictions = AndroidPredictionRepository(context, models)
    private val plans = DeliveryPlanStore.get(context)
    private val entitlement = ReminderAccessStore.get(context)
    private val alarms = AlarmScheduler.get(context)
    private val passes = AlertPassQueue(scope, alarms::syncLatest, plan = ::reconcile)

    init {
        scope.launch {
            // Alarm delivery checks the saved threshold immediately, so request a new plan on each change.
            val settings = preferences.preferences.map {
                val prefs = it.getOrThrow()
                prefs.slackWindowKnots to prefs.stationDeltasKn
            }.distinctUntilChanged().retryAlertReads()
            combine(rules.rules.retryAlertReads(), settings, models.revision, entitlement.changes.retryAlertReads()) { _, _, _, _ -> Unit }
                .collect { passes.request() }
        }
    }

    fun foreground() = passes.request()

    suspend fun save(rule: AlertRule, confirmHeight: Boolean = false): Boolean {
        if (!entitlement.current().activeAt(clock.instant())) return false
        val crossing = rule.trigger as? AlertTrigger.TideCrossing
        // Only a window alert records the comfort current setting it was chosen under.
        val threshold = if (rule.windowRule) preferences.preferences.first().getOrThrow().effectiveThresholdKn(rule.stationId) else null
        val changed = if (confirmHeight && crossing != null) rules.confirmHeight(rule, crossing.heightM, byUser = true)
            else rules.upsert(rule, byUser = true, thresholdKnots = threshold)
        // Only an edit can bring an overdue reminder forward; saving the rule unchanged is not one (alerts §6 at 96567d88).
        passes.request(if (changed) rule.id else null)
        return true
    }

    private suspend fun reconcile(newRules: Set<UUID>) {
        val now = clock.instant()
        val stored = rules.rules.first()
        val access = entitlement.current()
        val settings = preferences.preferences.first().getOrThrow()
        val resolutions = mutableMapOf<UUID, RuleResolution>()
        val stations = mutableMapOf<UUID, StationIdentity>()
        for (rule in stored.filter { it.enabled && !it.heightNeedsReview && !it.slackNeedsReview }) {
            val threshold = settings.effectiveThresholdKn(rule.stationId)
            val station = (catalog.resolve(rule.stationId) as? StationResolution.Live)?.identity
            station?.let { stations[rule.id] = it }
            // Holding a window alert needs no predictions, so it is decided whatever the tier.
            rule.heldState(threshold, now)?.let {
                resolutions[rule.id] = RuleResolution(emptyList(), it)
                continue
            }
            if (station == null) {
                resolutions[rule.id] = RuleResolution(emptyList(), RuleState.UNAVAILABLE)
                continue
            }
            if (access == ReminderEntitlement.Free) continue
            val zone = station.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
            val searchSeconds = NOTIFICATION_HORIZON.seconds + rule.leadSeconds.coerceAtMost(CALENDAR_HORIZON.seconds)
            val start = if (rule.leadSeconds == 0L) now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES) else now
            val span = TimeSpan(start, now.plusSeconds(minOf(searchSeconds, CALENDAR_HORIZON.seconds)))
            try {
                resolutions[rule.id] = OccurrenceResolver.resolveRule(rule, predictions, span, zone,
                    station.latitude, station.longitude, threshold, now)
            } catch (e: DateTimeException) {
                Log.w("Slackwater", "Rule ${rule.id} has an unsupported time", e)
            } catch (e: IllegalArgumentException) {
                Log.w("Slackwater", "Rule ${rule.id} is outside prediction limits", e)
            }
        }
        // Alerts §6: a window alert whose moment came while it was held needs review instead of moving to another window.
        val review = resolutions.filterValues { it.state == RuleState.REVIEW_DUE }.keys
        val expired = expiredRuleIds(stored, resolutions, now)
        // The setting can change during the pass; a review is decided on the setting as it stands when it is written.
        rules.applyPass(stored, review - expired, expired) { rule ->
            val latest = preferences.preferences.first().getOrThrow().effectiveThresholdKn(rule.stationId)
            rule.heldState(latest, now) == RuleState.REVIEW_DUE
        }
        val current = rules.rules.first()
        noticeReviews(current, stations, access.activeAt(now))
        val active = current.filter { it.enabled && !it.heightNeedsReview && !it.slackNeedsReview }
        val occurrences = active.flatMap { resolutions[it.id]?.occurrences.orEmpty() }
        val states = resolutions.mapValues { it.value.state }.filterValues { it != RuleState.ACTIVE && it != RuleState.REVIEW_DUE }
        plans.rebuild(active, occurrences, emptyList(), now, access, newRules, states)
    }

    /** Alerts §6: a review notice is posted once, when Premium and notifications allow it, and retried on later passes. */
    private suspend fun noticeReviews(current: List<AlertRule>, stations: Map<UUID, StationIdentity>, premium: Boolean) {
        val reviewing = current.filter { it.slackNeedsReview }
        withdrawSlackReviews(app, reviewing.mapTo(mutableSetOf()) { it.id })
        if (!premium || !alarms.access().notificationsAllowed) return
        for (rule in reviewing.filter { !it.reviewNotified }) {
            val station = stations[rule.id] ?: (catalog.resolve(rule.stationId) as? StationResolution.Known)?.identity ?: continue
            postSlackReview(app, station, rule)
            rules.markReviewNotified(rule.id)
        }
    }

    companion object {
        @Volatile private var instance: AlertReconciliation? = null
        fun get(context: Context): AlertReconciliation = instance ?: synchronized(this) {
            instance ?: AlertReconciliation(context.applicationContext).also { instance = it }
        }
    }
}
