package app.zeno.studio.cloud

import android.app.ActivityManager
import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.zeno.studio.ProjectStore
import zeno.cloud.SupabaseAuth
import zeno.cloud.SupabaseProjectSync
import zeno.cloud.SyncScheduling

class RecSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        return try {
            val manager = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val appForeground = manager.runningAppProcesses?.any {
                it.processName == applicationContext.packageName &&
                    it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            } == true
            if (appForeground) {
                // The open editor/note owns the live project, so do not sync
                // under it. But a one-time request (edit/login) must NOT be
                // reported as done: retry keeps it alive until background,
                // instead of silently consuming it with nothing uploaded.
                // Periodic runs may skip: UI resume/home sync covers foreground.
                return if (inputData.getBoolean(SyncScheduling.KEY_ONE_TIME, false)) {
                    Result.retry()
                } else Result.success()
            }
            val auth = SupabaseAuth(applicationContext, "app.zeno.studio://auth-callback")
            if (auth.validSession() == null) return Result.success()
            val store = ProjectStore(applicationContext)
            val result = SupabaseProjectSync(applicationContext, auth, RecProjectSyncPort(applicationContext, store), "rec").syncNow()
            // A partial sync (some projects still waiting) is not "done":
            // WorkManager retries with exponential backoff instead of
            // silently consuming the request until the periodic run.
            if (result.warnings > 0 && runAttemptCount < 5) Result.retry()
            else Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 8) Result.retry() else Result.success()
        }
    }
}
