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
 * syncs the saved plan, neither of which claims a delivery, so a delivery's claim is never made twice. The saved plan
 * holds every reminder not yet delivered, so the job carries nothing of its own.
 */
class ReminderSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        return run(AlarmScheduler.get(app)) {
            DeliveryPlanStore.get(app).refill(emptySet(), Instant.now(), ReminderAccessStore.get(app).current())
        }
    }

    companion object {
        internal const val NAME = "reminder-alarm-sync"
        // WorkManager doubles the wait after each failed try and caps it at five hours.
        private const val RETRY_SECONDS = 10L

        /** A failed receiver refill is redone here, and alarms ahead are installed from the saved plan either way. */
        internal suspend fun run(scheduler: AlarmScheduler, refill: suspend () -> Unit): ListenableWorker.Result {
            // Any failure is retried, so one failed run does not end the job.
            val refilled = try {
                refill()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The saved plan's alarms are still worth installing now.
                Log.w("Slackwater", "Reminder plan still not refilled; will retry", e)
                false
            }
            return try {
                scheduler.syncLatest()
                if (refilled) ListenableWorker.Result.success() else ListenableWorker.Result.retry()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Slackwater", "Reminder alarms still unavailable; will retry", e)
                ListenableWorker.Result.retry()
            }
        }

        /** Replaces the waiting job and waits until WorkManager has saved it, since the caller's process may end. */
        internal fun retry(context: Context) {
            val request = OneTimeWorkRequestBuilder<ReminderSyncWorker>()
                .setInitialDelay(RETRY_SECONDS, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_SECONDS, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request).result.get()
        }

        internal fun retries(context: Context) = AlarmScheduler.SyncRetries { retry(context) }
    }
}
