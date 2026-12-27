package zeno.cloud

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import java.util.concurrent.TimeUnit

/** Persisted Android WorkManager scheduling: network constraint + exponential retry. */
object SyncScheduling {
    const val KEY_ONE_TIME = "zeno-sync-one-time"

    fun periodic(context: Context, worker: Class<out Worker>, uniqueName: String) {
        val request = PeriodicWorkRequest.Builder(worker, 15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        // UPDATE: an old periodic request enqueued by a previous version must
        // not keep running with stale constraints forever.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(uniqueName, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /**
     * Queue a sync. REPLACE + optional delay debounces bursts of edits into
     * one run; KEEP silently dropped the request whenever an older one was
     * still pending, so edits made after it never uploaded.
     */
    fun now(context: Context, worker: Class<out Worker>, uniqueName: String, delaySeconds: Long = 0) {
        val request = OneTimeWorkRequest.Builder(worker)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInputData(Data.Builder().putBoolean(KEY_ONE_TIME, true).build())
            .apply { if (delaySeconds > 0) setInitialDelay(delaySeconds, TimeUnit.SECONDS) }
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, request)
    }
}
