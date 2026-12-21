package dev.watchlink.app

import android.app.Application
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Application entry point. Its only job is installing a persistent crash
 * reporter before any Activity/Service runs, so a crash leaves a readable
 * log (files/crash.log, shown in 設定 → 診断ログ) instead of vanishing.
 * Added in v1.1.1 after the v1.1.0 WorkManager/R8 launch crash, which
 * happened in a ContentProvider before app code and left no app log.
 * (Provider crashes still precede Application.onCreate, so this cannot
 * capture those — the dex check in tools/check_dex.py guards that class.)
 */
class WatchLinkApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}

object CrashLog {

    private const val FILE_NAME = "crash.log"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.JAPAN)
                    .format(Date())
                File(appContext.filesDir, FILE_NAME).writeText(
                    "$stamp thread=${thread.name}\n$sw\n"
                )
            } catch (_: Exception) {
                // Never mask the original crash.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Last recorded crash, or null if none. Read by the diagnostics UI. */
    fun read(context: Context): String? = try {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (file.exists()) file.readText().takeIf { it.isNotBlank() } else null
    } catch (_: Exception) {
        null
    }
}
