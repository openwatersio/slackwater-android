package io.openwaters.slackwater.android.alerts

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import io.openwaters.slackwater.android.R
import io.openwaters.slackwater.android.core.planning.DeliveryPlan
import io.openwaters.slackwater.android.data.DeliveryPlanStore
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import io.openwaters.slackwater.android.core.planning.AlertOccurrence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class AlarmAccess(val notificationsAllowed: Boolean, val exactAllowed: Boolean)

/**
 * Every plan entry still waiting for delivery gets an alarm. Delivery's claim removes an entry from the saved plan, so
 * one whose reminder time has passed while its event is ahead was never sent, and it goes now, as Android delivers a
 * delayed inexact alarm (#249). [silenced] holds reminders whose alarms denied notifications cancelled; one of those
 * that fell due meanwhile is not sent late. [notBefore] holds a later time for a reminder whose delivery failed, which
 * gives way to the last time an alarm can still be delivered.
 *
 * Android holds a newly set alarm for at least five seconds, and delivery takes a moment, so an overdue reminder whose
 * delivery window closes within [LAST_ARMING] gets no new alarm: a replacement would arrive too late, and an alarm
 * Android may still hold for it is left alone.
 */
internal fun alarmsToSchedule(
    plan: DeliveryPlan?,
    now: Instant,
    access: AlarmAccess,
    silenced: Set<String> = emptySet(),
    notBefore: Map<String, Instant> = emptyMap(),
): Map<String, Instant> {
    if (plan == null || now > plan.horizon || !access.notificationsAllowed) return emptyMap()
    return plan.notifications.filter { entry ->
        entry.isDeliverableAt(now) && entry.fire <= plan.horizon &&
            (entry.fire >= now || (entry.lastArming >= now && (entry.originalFire != null || entry.key !in silenced)))
    }.associate { entry ->
        val retry = notBefore[entry.key]?.let { minOf(it, entry.lastArming) }
        entry.key to listOfNotNull(entry.fire, now, retry).max()
    }
}

internal val LAST_ARMING: Duration = Duration.ofSeconds(10)

/** The last moment an alarm set for this reminder can still be delivered in its window. */
private val AlertOccurrence.lastArming: Instant
    get() = (if (atEventTime) event.truncatedTo(ChronoUnit.MINUTES).plusSeconds(60) else event).minus(LAST_ARMING)

/**
 * After a failed delivery, the next try waits a minute, doubling to about an hour, so a lasting failure wakes the app
 * about once a minute at most, plus one last try before the window closes.
 */
internal fun deliveryRetryDelay(failures: Int): Duration = Duration.ofMinutes(1L shl (failures - 1).coerceIn(0, 6))

class AlarmScheduler internal constructor(
    private val app: Context,
    private val inventory: android.content.SharedPreferences,
    private val clock: Clock = Clock.systemUTC(),
    private val latestPlan: suspend () -> DeliveryPlan? = { DeliveryPlanStore.get(app).plan.first() },
    private val retries: SyncRetries = ReminderSyncWorker.retries(app),
    private val accessForTest: AlarmAccess? = null,
) {
    /** The durable retry job, as [ReminderSyncWorker] keeps it. */
    internal fun interface SyncRetries {
        fun retry()
    }

    private val alarmManager = app.getSystemService(AlarmManager::class.java)
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val lock = Mutex()
    // Process memory; passes run one at a time under [lock]. A new process tries a failed delivery again at once.
    private val failedDeliveries = mutableMapOf<String, Int>()
    private val notBefore = mutableMapOf<String, Instant>()
    private var unsaved = false

    fun access(): AlarmAccess {
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID, app.getString(R.string.reminder_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val granted = Build.VERSION.SDK_INT < 33 ||
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return AlarmAccess(
            granted && notifications.areNotificationsEnabled() &&
                notifications.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE,
            Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms(),
        )
    }

    /** A failed sync is retried by the caller, such as the reconciliation pass, or by the scheduled job itself. */
    suspend fun syncLatest() = sync(queue = false)

    /**
     * For a caller whose process may end once it returns, such as a receiver: a failed sync is retried by a scheduled
     * job. [failedDelivery] names a reminder whose delivery just failed; its next alarm waits ([deliveryRetryDelay]).
     */
    suspend fun syncOrRetryLater(failedDelivery: String? = null) = sync(queue = true, failedDelivery)

    private suspend fun sync(queue: Boolean, failedDelivery: String? = null) = withContext(Dispatchers.IO) {
        lock.withLock {
            val now = clock.instant()
            failedDelivery?.let { key ->
                val failures = failedDeliveries.getOrDefault(key, 0) + 1
                failedDeliveries[key] = failures
                notBefore[key] = now.plus(deliveryRetryDelay(failures))
            }
            try {
                applyPlan(latestPlan(), now, accessForTest ?: access())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Any failure can leave alarms uninstalled, not only a storage error. The saved plan still holds every
                // reminder not yet delivered, so the retry needs nothing from this process.
                if (queue) {
                    try {
                        retries.retry()
                    } catch (retryError: Exception) {
                        Log.w("Slackwater", "Reminder alarm retry not queued", retryError)
                    }
                }
                throw e
            }
        }
    }

    internal fun applyPlan(plan: DeliveryPlan?, now: Instant, access: AlarmAccess) {
        val planned = plan?.notifications.orEmpty()
        val keys = planned.mapTo(mutableSetOf()) { it.key }
        failedDeliveries.keys.retainAll(keys)
        notBefore.keys.retainAll(keys)
        // Denied notifications cancel every alarm for good: a reminder that falls due before they return is not sent
        // late. One still ahead when they return is installed as usual, so it leaves the record.
        val wasSilenced = inventory.getStringSet(SILENCED, emptySet()).orEmpty()
        val silenced = if (access.notificationsAllowed) {
            val due = planned.filter { it.fire < now }.mapTo(mutableSetOf()) { it.key }
            wasSilenced.filterTo(mutableSetOf()) { it in due }
        } else keys
        val desired = alarmsToSchedule(plan, now, access, silenced, notBefore)
        val previous = inventory.getStringSet(KEYS, emptySet()).orEmpty()
        // An overdue reminder too close to its deadline to arm again keeps any alarm Android may still hold for it,
        // such as a retry after a failed delivery. Keeping a token whose alarm has fired does no harm.
        val closing = if (access.notificationsAllowed) planned.filter {
            it.fire < now && it.isDeliverableAt(now) && it.key in previous && it.key !in desired && it.key !in silenced
        }.mapTo(mutableSetOf()) { it.key } else emptySet()
        val keep = desired.keys + closing
        // Record every possibly live token before touching AlarmManager so a retry can cancel it. A failed commit has
        // already put the new list in memory, which a later pass would read as alarms that exist, so put the old one
        // back; if its own disk write fails too, the next save writes the file. An alarm this pass did not install is
        // still in the saved plan, so any later sync, in this process or another, installs it, now if its reminder
        // time has passed. The file always holds at least what memory lists, so with no new key the save only brings
        // the file up to date and need not stop the pass. A grown silenced record must reach the file before alarms
        // are cancelled, or a new process would send those reminders late.
        try {
            saveInventory(previous + keep, silenced, required = !previous.containsAll(keep) || !wasSilenced.containsAll(silenced))
        } catch (e: IOException) {
            unsaved = !inventory.edit().putStringSet(KEYS, previous).putStringSet(SILENCED, wasSilenced).commit()
            throw e
        }
        for (key in previous - keep) {
            token(key, PendingIntent.FLAG_NO_CREATE)?.let {
                alarmManager.cancel(it)
                it.cancel()
            }
        }
        for ((key, fire) in desired) {
            val token = checkNotNull(token(key, PendingIntent.FLAG_UPDATE_CURRENT))
            val millis = fire.toEpochMilli() + if (fire.nano % 1_000_000 == 0) 0L else 1L
            if (access.exactAllowed) {
                try {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, token)
                    continue
                } catch (_: SecurityException) {
                    // Authorization may change between the check and scheduling.
                }
            }
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, token)
        }
        // If this commit fails, memory still lists exactly the alarms that now exist.
        saveInventory(keep, silenced)
    }

    private fun saveInventory(keys: Set<String>, silenced: Set<String>, required: Boolean = true) {
        // After a failed commit, memory can match while the file still holds an older list. SharedPreferencesImpl
        // writes an unchanged value then too, since the failed write left its disk state behind memory.
        if (!unsaved && inventory.getStringSet(KEYS, emptySet()) == keys &&
            inventory.getStringSet(SILENCED, emptySet()) == silenced) return
        unsaved = !inventory.edit().putStringSet(KEYS, keys).putStringSet(SILENCED, silenced).commit()
        if (unsaved && required) throw IOException("Could not save reminder alarm inventory")
    }

    private fun token(key: String, flags: Int): PendingIntent? = PendingIntent.getBroadcast(
        app, 0, intent(app, key), flags or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val CHANNEL_ID = "station_reminders"
        private const val KEYS = "keys"
        private const val SILENCED = "silenced"
        private const val ACTION = "io.openwaters.slackwater.android.REMINDER"
        private var shared: AlarmScheduler? = null

        @Synchronized
        fun get(context: Context): AlarmScheduler {
            val app = context.applicationContext
            return shared ?: AlarmScheduler(app, app.getSharedPreferences("reminder_alarm_inventory", Context.MODE_PRIVATE))
                .also { shared = it }
        }

        internal fun intent(context: Context, key: String) = Intent(context, AlertReceiver::class.java)
            .setAction(ACTION)
            .setData(Uri.Builder().scheme("slackwater-reminder").authority("occurrence").appendPath(key).build())

        fun occurrenceKey(intent: Intent): String? {
            val uri = intent.data ?: return null
            if (intent.action != ACTION || uri.scheme != "slackwater-reminder" || uri.authority != "occurrence") return null
            return uri.pathSegments.singleOrNull()?.takeIf { it.isNotEmpty() }
        }
    }
}
