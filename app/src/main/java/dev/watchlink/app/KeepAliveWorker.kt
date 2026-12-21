package dev.watchlink.app

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Backstop revival: every ~15 minutes (WorkManager minimum period), if a
 * MAC is saved and the user still wants auto-reconnect + keep-alive, make
 * sure the foreground service and the BLE connection are alive.
 *
 * This matters on Xiaomi/Samsung, where the FGS process can be killed
 * despite START_STICKY. Even when the OS refuses a background FGS start,
 * this worker's process can still (re)issue the pending autoConnect GATT
 * connection, which then lives in the Bluetooth stack.
 *
 * It never fights the user: manual disconnect, auto-reconnect off, or
 * keep-alive off all make it a no-op (and scheduling is cancelled then).
 */
class KeepAliveWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    override fun doWork(): Result {
        Prefs.init(applicationContext)
        if (!WatchManager.shouldKeepAlive()) return Result.success()
        WatchManager.init(applicationContext)
        WatchManager.log("定期チェック: 接続と常駐サービスを確認")
        if (!WatchService.running) WatchService.start(applicationContext)
        WatchManager.watchdogTick()
        NotificationForwarderService.ensureBound(applicationContext)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "watchlink-keepalive"

        fun schedule(context: Context) {
            try {
                val request = PeriodicWorkRequestBuilder<KeepAliveWorker>(
                    15, TimeUnit.MINUTES
                )
                    .setConstraints(Constraints.Builder().build())
                    .build()
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(
                        WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request
                    )
            } catch (_: Exception) {
                // WorkManager unavailable: FGS + alarms still apply.
            }
        }

        fun cancel(context: Context) {
            try {
                WorkManager.getInstance(context.applicationContext)
                    .cancelUniqueWork(WORK_NAME)
            } catch (_: Exception) {}
        }
    }
}
