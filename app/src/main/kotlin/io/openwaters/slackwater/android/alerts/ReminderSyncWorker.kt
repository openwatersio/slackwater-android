package io.openwaters.slackwater.android.alerts

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.openwaters.slackwater.android.data.DeliveryPlanStore
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * Runs a failed reminder alarm sync again after the receiver or process that started it has ended. It refills and
 * syncs the saved plan, neither of which claims a delivery, so a delivery's claim is never made twice. Its tags carry
 * the alarms failed syncs did not install, which a fresh process would otherwise not know it owes: one job holds them
 * all, and each new failure replaces it with the union.
 */
class ReminderSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        return run(AlarmScheduler.get(app), owed(tags)) {
            DeliveryPlanStore.get(app).refill(emptySet(), Instant.now(), ReminderAccessStore.get(app).current(), keepDueBroadcasts = true)
        }
    }

    companion object {
        internal const val NAME = "reminder-alarm-sync"
        private const val OWED = "owed:"
        // WorkManager doubles the wait after each failed try and caps it at five hours.
        private const val RETRY_SECONDS = 10L

        internal fun owed(tags: Collection<String>): Set<String> =
            tags.filter { it.startsWith(OWED) }.mapTo(mutableSetOf()) { it.removePrefix(OWED) }

        /**
         * A failed receiver refill is redone here. It keeps due broadcasts, since it cannot know which alarms Android
         * still holds, and alarms ahead are installed from the plan either way.
         */
        internal suspend fun run(scheduler: AlarmScheduler, owed: Set<String>, refill: suspend () -> Unit): ListenableWorker.Result {
            // Any failure is retried: a failed job would end, and with it the only copy of what it owes.
            val refilled = try {
                refill()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The saved plan's alarms ahead are still worth installing now.
                Log.w("Slackwater", "Reminder plan still not refilled; will retry", e)
                false
            }
            return try {
                scheduler.syncLatest(owed, retryNew = true)
                if (refilled) ListenableWorker.Result.success() else ListenableWorker.Result.retry()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Slackwater", "Reminder alarms still unavailable; will retry", e)
                ListenableWorker.Result.retry()
            }
        }

        /** The owed alarms of the job still waiting, which may come from a process that has ended. */
        internal fun pending(context: Context): Set<String> =
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(NAME).get()
                .filter { !it.state.isFinished }.flatMapTo(mutableSetOf()) { owed(it.tags) }

        /**
         * Replaces the waiting job with one that owes [owed] as well as what the waiting job owed, unless [forget], and
         * waits until WorkManager has saved it, since the caller's process may end as soon as this returns.
         */
        internal fun retry(context: Context, owed: Set<String>, forget: Boolean = false): Unit = synchronized(this) {
            // Callers outside the scheduler's lock, such as a failed refill, must not interleave read and replace.
            val all = if (forget) owed else owed + pending(context)
            val request = OneTimeWorkRequestBuilder<ReminderSyncWorker>()
                .setInitialDelay(RETRY_SECONDS, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_SECONDS, TimeUnit.SECONDS)
            all.forEach { request.addTag(OWED + it) }
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request.build()).result.get()
        }

        internal fun retries(context: Context) = object : AlarmScheduler.SyncRetries {
            override fun retry(owed: Set<String>) = ReminderSyncWorker.retry(context, owed)
            // Denied notifications end what failed syncs owed; the job stays, to refill and sync once they return.
            override fun forget() = synchronized(ReminderSyncWorker) {
                if (pending(context).isNotEmpty()) ReminderSyncWorker.retry(context, emptySet(), forget = true)
            }
        }
    }
}
