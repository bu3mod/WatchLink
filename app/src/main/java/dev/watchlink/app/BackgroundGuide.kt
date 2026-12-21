package dev.watchlink.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Deep links into the battery / autostart settings that decide whether
 * Xiaomi (MIUI/HyperOS) and Samsung (One UI) let this app keep running.
 *
 * Every opener tries the manufacturer-specific page first and falls back
 * to generic system pages, finally to this app's details page. A missing
 * or renamed settings activity must never crash the app — these intents
 * are undocumented and vary by ROM version.
 */
object BackgroundGuide {

    val maker: MakerFamily
        get() = MakerDetect.detect(Build.MANUFACTURER, Build.BRAND)

    fun isBatteryExempt(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** One-tap system dialog: exempt this app from battery optimization. */
    fun requestBatteryExemption(context: Context) {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${context.packageName}"))
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        tryStart(context, listOf(direct, list))
    }

    /** Xiaomi/Redmi/POCO: autostart permission list (MIUI security center). */
    fun openXiaomiAutostart(context: Context) {
        val autostart = Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        )
        val permissions = Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.permissions.PermissionsEditorActivity"
            )
        ).putExtra("extra_pkgname", context.packageName)
        tryStart(context, listOf(autostart, permissions))
    }

    /** Xiaomi: per-app battery saver page (powerkeeper), else app details. */
    fun openXiaomiBattery(context: Context) {
        val hiddenApps = Intent().setComponent(
            ComponentName(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
            )
        )
            .putExtra("package_name", context.packageName)
            .putExtra("package_label", "WatchLink")
        tryStart(context, listOf(hiddenApps, batteryListIntent()))
    }

    /** Samsung: Device care battery page (never-sleeping apps lives there). */
    fun openSamsungBattery(context: Context) {
        val candidates = listOf(
            ComponentName(
                "com.samsung.android.lool",
                "com.samsung.android.sm.ui.battery.BatteryActivity"
            ),
            ComponentName(
                "com.samsung.android.sm",
                "com.samsung.android.sm.ui.battery.BatteryActivity"
            ),
            ComponentName(
                "com.samsung.android.lool",
                "com.samsung.android.sm.battery.ui.BatteryActivity"
            )
        ).map { Intent().setComponent(it) }
        tryStart(context, candidates + batteryListIntent())
    }

    fun openBatterySettings(context: Context) {
        tryStart(context, listOf(batteryListIntent()))
    }

    fun openAppDetails(context: Context) {
        tryStart(context, emptyList())
    }

    private fun batteryListIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    private fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${context.packageName}"))

    private fun tryStart(context: Context, intents: List<Intent>) {
        for (intent in intents + appDetailsIntent(context)) {
            try {
                context.startActivity(
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            } catch (_: Exception) {
                // Renamed/missing on this ROM: try the next candidate.
            }
        }
    }
}
