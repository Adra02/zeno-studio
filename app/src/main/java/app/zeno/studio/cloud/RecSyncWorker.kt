package app.zeno.studio.cloud

import android.app.ActivityManager
import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.zeno.studio.ProjectStore
import zeno.cloud.SupabaseAuth
import zeno.cloud.SupabaseProjectSync

class RecSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        return try {
            val manager = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val appForeground = manager.runningAppProcesses?.any {
                it.processName == applicationContext.packageName &&
                    it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            } == true
            if (appForeground) return Result.success() // UI/manual sync owns the live project; periodic sync waits for background.
            val auth = SupabaseAuth(applicationContext, "app.zeno.studio://auth-callback")
            if (auth.validSession() == null) return Result.success()
            val store = ProjectStore(applicationContext)
            SupabaseProjectSync(applicationContext, auth, RecProjectSyncPort(applicationContext, store), "rec").syncNow()
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
