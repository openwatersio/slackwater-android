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
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class AlarmAccess(val notificationsAllowed: Boolean, val exactAllowed: Boolean)

/** [missed] holds keys whose alarms a failed sync did not install; like a delayed inexact alarm, one past due still goes. */
internal fun alarmsToSchedule(
    plan: DeliveryPlan?,
    now: Instant,
    access: AlarmAccess,
    missed: Set<String> = emptySet(),
): Map<String, Instant> {
    if (plan == null || now > plan.horizon || !access.notificationsAllowed) return emptyMap()
    return plan.notifications.filter { entry ->
        entry.isDeliverableAt(now) && entry.fire <= plan.horizon &&
            (entry.fire >= now || entry.originalFire != null || entry.key in missed)
    }.associate { it.key to maxOf(it.fire, now) }
}

class AlarmScheduler internal constructor(
    private val app: Context,
    private val inventory: android.content.SharedPreferences,
    private val clock: Clock = Clock.systemUTC(),
    private val latestPlan: suspend () -> DeliveryPlan? = { DeliveryPlanStore.get(app).plan.first() },
    private val retries: SyncRetries = ReminderSyncWorker.retries(app),
    private val accessForTest: AlarmAccess? = null,
) {
    /** The durable retry job, as [ReminderSyncWorker] keeps it. */
    internal interface SyncRetries {
        /** Queues a retry that owes [owed] as well as what a waiting retry owes. */
        fun retry(owed: Set<String>)
        /** Drops what a waiting retry owes. */
        fun forget()
    }

    private val alarmManager = app.getSystemService(AlarmManager::class.java)
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val lock = Mutex()
    // Process memory; passes run one at a time under [lock]. The retry job keeps a copy that outlives the process.
    private val missed = mutableSetOf<String>()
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

    /**
     * [owed] adds keys earlier failed syncs did not install, as the retry job carries them. With [retryNew], the job's
     * own sync, a failure queues a new retry only when it skipped an alarm [owed] does not hold; otherwise the job
     * retries itself.
     */
    suspend fun syncLatest(owed: Set<String> = emptySet(), retryNew: Boolean = false) =
        sync(owed) { retryNew && !owed.containsAll(it) }

    /**
     * For a caller whose process may end once it returns, such as a receiver: a failed sync is retried by a scheduled
     * job, which carries the alarms this process still owes so a fresh process can install them. [alarmsCleared] says
     * Android has dropped every alarm, as at boot, so the saved alarm list names none that exist.
     */
    suspend fun syncOrRetryLater(alarmsCleared: Boolean = false) = sync(emptySet(), alarmsCleared) { true }

    private suspend fun sync(owed: Set<String>, alarmsCleared: Boolean = false, queue: (Set<String>) -> Boolean) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                missed += owed
                val access = accessForTest ?: access()
                if (!access.notificationsAllowed) quietly { retries.forget() }
                try {
                    applyPlan(latestPlan(), clock.instant(), access, alarmsCleared)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Any failure can leave alarms uninstalled, not only a storage error.
                    val owing = missed.toSet()
                    if (queue(owing)) quietly { retries.retry(owing) }
                    throw e
                }
            }
        }

    /** The sync's own outcome stands whether or not WorkManager can save the job. */
    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w("Slackwater", "Reminder alarm retry not updated", e)
        }
    }

    internal fun applyPlan(plan: DeliveryPlan?, now: Instant, access: AlarmAccess, alarmsCleared: Boolean = false) {
        // Denied notifications cancel installed alarms for good, so they also end what a failed sync still owed.
        if (access.notificationsAllowed) missed.retainAll(plan?.notifications.orEmpty().mapTo(mutableSetOf()) { it.key })
        else missed.clear()
        val desired = alarmsToSchedule(plan, now, access, missed)
        // After a boot the list still names alarms and tokens Android has dropped; none of them needs cancelling, and
        // every alarm this pass fails to install is owed.
        val previous = if (alarmsCleared) emptySet() else inventory.getStringSet("keys", emptySet()).orEmpty()
        // An inexact alarm may still be waiting in Android after its fire time.
        // Keep existing tokens for those entries; a reboot must not recreate the overdue alarm.
        val delayed = if (access.notificationsAllowed) plan?.notifications.orEmpty().filter {
            it.fire < now && it.isDeliverableAt(now) && it.key in previous && it.key !in desired
        }.mapTo(mutableSetOf()) { it.key } else emptySet()
        val keep = desired.keys + delayed
        // Record every possibly live token before touching AlarmManager so a retry can cancel it. A failed commit has
        // already put the new list in memory, which a later pass would read as alarms that exist, so put the old one
        // back; if its own disk write fails too, the next save writes the file. Alarms this pass did not install are
        // still owed: the next one in this process, or the retry job that carries them, installs them, now if their
        // reminder time has passed. The file always holds at least what memory lists, so with no new key the save only
        // brings the file up to date and need not stop the pass.
        try {
            saveInventory(previous + keep, required = !previous.containsAll(keep))
        } catch (e: IOException) {
            unsaved = !inventory.edit().putStringSet("keys", previous).commit()
            missed += desired.keys - previous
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
        missed -= desired.keys
        // If this commit fails, memory still lists exactly the alarms that now exist.
        saveInventory(keep)
    }

    private fun saveInventory(keys: Set<String>, required: Boolean = true) {
        // After a failed commit, memory can match while the file still holds an older list. SharedPreferencesImpl
        // writes an unchanged value then too, since the failed write left its disk state behind memory.
        if (!unsaved && inventory.getStringSet("keys", emptySet()) == keys) return
        unsaved = !inventory.edit().putStringSet("keys", keys).commit()
        if (unsaved && required) throw IOException("Could not save reminder alarm inventory")
    }

    private fun token(key: String, flags: Int): PendingIntent? = PendingIntent.getBroadcast(
        app, 0, intent(app, key), flags or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val CHANNEL_ID = "station_reminders"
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
