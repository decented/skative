package dev.forgesworn.skative.notify

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import java.util.concurrent.TimeUnit

/** What the settings come to as WorkManager sees them. */
data class InboxCheckPlan(val intervalMinutes: Long, val networkType: NetworkType)

/**
 * The periodic inbox check (§25d): one unique job, "inbox-check".
 *
 * Re-established in `SkativeContainer.startSocial` as the automatic backup's is,
 * and on every change in Settings; scheduling again replaces, it does not stack.
 */
class InboxCheckScheduler(private val context: Context, private val owner: String?) {

    private val workManager get() = WorkManager.getInstance(context)

    fun schedule(intervalHours: Int, wifiOnly: Boolean) {
        val plan = plan(intervalHours, wifiOnly)
        val request = PeriodicWorkRequestBuilder<InboxCheckWorker>(plan.intervalMinutes, TimeUnit.MINUTES)
            .setInputData(androidx.work.workDataOf("rider" to owner))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(plan.networkType).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
            .build()
        workManager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun cancel() {
        workManager.cancelUniqueWork(WORK_NAME)
        workManager.cancelUniqueWork(NOW_WORK_NAME)
    }

    /**
     * One check now, outside the period.
     *
     * Forcing the periodic job's JobScheduler job cannot do this: WorkManager
     * skips a periodic run that starts before its period is up, so after the
     * first run a forced one ends in milliseconds without reaching the worker.
     */
    fun checkNow(wifiOnly: Boolean) {
        workManager.enqueueUniqueWork(NOW_WORK_NAME, ExistingWorkPolicy.KEEP, checkNowRequest(wifiOnly, owner))
    }

    companion object {
        const val WORK_NAME = "inbox-check"
        const val NOW_WORK_NAME = "inbox-check-now"

        /** [checkNow]'s request: the same worker and network rule as the periodic one, once and at once. */
        fun checkNowRequest(wifiOnly: Boolean, owner: String? = null): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<InboxCheckWorker>()
                .setInputData(androidx.work.workDataOf("rider" to owner))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(networkFor(wifiOnly)).build())
                .build()

        /** The periodic job runs only for a rider who is logged in and has switched notifications on. */
        fun wanted(loggedIn: Boolean, enabled: Boolean): Boolean = loggedIn && enabled

        /** Pure, so the mapping is tested without WorkManager. Wi-Fi only is "unmetered"; otherwise any connection. */
        fun plan(intervalHours: Int, wifiOnly: Boolean) = InboxCheckPlan(
            intervalMinutes = NotificationPreferences.validInterval(intervalHours) * 60L,
            networkType = networkFor(wifiOnly),
        )

        private fun networkFor(wifiOnly: Boolean) = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
    }
}
