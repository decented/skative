package dev.forgesworn.skative.data.export

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import java.util.concurrent.TimeUnit

/**
 * WorkManager scheduling for the automatic backup (decisions-v0.2 §35
 * session 4, decision 2): one unique periodic job, real constraints
 * (charging, battery not low, storage not low), and a one-off "run it now"
 * for the Settings button and the schedule's own first run.
 */
class AutoBackupScheduler(private val context: Context, private val owner: String?) {

    private val workManager get() = WorkManager.getInstance(context)

    private val constraints: Constraints
        get() = Constraints.Builder()
            .setRequiresCharging(true)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()

    /** (Re-)establishes the periodic job at [intervalDays]. Safe to call repeatedly -- it replaces, not stacks. */
    fun schedule(intervalDays: Int) {
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(intervalDays.toLong(), TimeUnit.DAYS)
            .setInputData(androidx.work.workDataOf("rider" to owner))
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /** The rider switched automatic backup off, or the folder permission was lost for good. */
    fun cancel() {
        workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        workManager.cancelUniqueWork(NOW_WORK_NAME)
    }

    /** "Back up now": runs immediately, constraints and schedule untouched. */
    fun runNow() {
        val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
            .setInputData(androidx.work.workDataOf("rider" to owner))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        workManager.enqueueUniqueWork(NOW_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "skative-auto-backup"
        private const val NOW_WORK_NAME = "skative-auto-backup-now"
    }
}
