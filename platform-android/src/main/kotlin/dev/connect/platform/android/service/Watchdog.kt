package dev.connect.platform.android.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Belt and braces against OEM killers: every 15 minutes, if the service should be running and is not, start it.
 * Not a substitute for the OEM settings — on an aggressive skin WorkManager itself gets deferred.
 */
class WatchdogWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val prefs = ServicePrefs(applicationContext)
        if (prefs.enabled && !ConnectService.isRunning) ConnectService.start(applicationContext, reason = "watchdog")
        return Result.success()
    }
}

object Watchdog {
    private const val NAME = "connect-watchdog"
    fun schedule(context: Context) {
        val req = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
    }
    fun cancel(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(NAME)
}
