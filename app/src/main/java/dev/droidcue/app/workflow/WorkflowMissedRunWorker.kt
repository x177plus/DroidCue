package dev.droidcue.app.workflow

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.droidcue.app.DroidCueApp
import java.util.concurrent.TimeUnit

/**
 * 周期巡检漏跑（15 分钟，WorkManager 周期任务最小间隔）：只做漏跑检查与缺失闹钟恢复，
 * 未漏跑时不改写/推迟既有计划（幂等）；漏跑仍只提示用户，不自动补跑。
 */
class WorkflowMissedRunWorker(
    appContext: Context,
    params: WorkerParameters,
) : Worker(appContext, params) {
    override fun doWork(): Result = runMissedCheck(DroidCueApp.container.scheduler)

    companion object {
        const val UNIQUE_NAME = "droidcue_workflow_missed_check"
        const val INTERVAL_MINUTES = 15L

        /** H10-02 test seam: runs the exact background inspection path against a real scheduler. */
        internal fun runMissedCheck(scheduler: WorkflowScheduler): Result = runCatching {
            scheduler.checkMissedRuns()
            Result.success()
        }.getOrElse { Result.retry() }

        fun ensureScheduled(context: Context) {
            val request = PeriodicWorkRequestBuilder<WorkflowMissedRunWorker>(
                INTERVAL_MINUTES,
                TimeUnit.MINUTES,
            ).build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
