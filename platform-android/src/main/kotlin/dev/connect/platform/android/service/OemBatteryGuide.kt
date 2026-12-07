package dev.connect.platform.android.service

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.net.toUri

/**
 * foreground-service.md "OEM-specific killing — the part that actually decides whether this works". Each vendor
 * hides its autostart/background screen somewhere else, and the activity names change between OS versions, so every
 * deep link is resolve-checked first and the written steps are always there to fall back on.
 */
object OemBatteryGuide {
    data class Guide(val brand: String, val steps: List<String>, val intent: Intent?)

    /** For the device we are running on; null on stock Android, where the AOSP exemption is enough. */
    fun forDevice(context: Context): Guide? = forManufacturer(Build.MANUFACTURER, context)

    fun forManufacturer(manufacturer: String, context: Context?): Guide? {
        fun tryIntent(vararg candidates: Pair<String, String>): Intent? = context?.let { ctx ->
            candidates.asSequence()
                .map { (pkg, cls) -> Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                .firstOrNull { it.resolveActivity(ctx.packageManager) != null }
        }
        return when (manufacturer.lowercase()) {
            "xiaomi", "redmi", "poco" -> Guide(
                brand = "Xiaomi / Redmi / Poco",
                steps = listOf(
                    "Settings → Apps → Manage apps → CONNECT",
                    "Turn on Autostart",
                    "Battery saver → set to No restrictions",
                    "Recents screen → long-press CONNECT → tap the lock icon",
                ),
                intent = tryIntent(
                    "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
                    "com.miui.securitycenter" to "com.miui.powercenter.PowerSettings",
                ),
            )
            "oppo", "realme", "oneplus" -> Guide(
                brand = "Realme / Oppo / OnePlus",
                steps = listOf(
                    "Settings → Battery → App battery management → CONNECT",
                    "Allow background activity + Allow auto-launch",
                    "Recents → lock CONNECT",
                ),
                intent = tryIntent(
                    "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                    "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
                    "com.oplus.battery" to "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                    "com.oneplus.security" to "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
                ),
            )
            "vivo", "iqoo" -> Guide(
                brand = "vivo / iQOO",
                steps = listOf(
                    "Settings → Battery → Background power consumption management → CONNECT → Allow",
                    "i Manager → App manager → Autostart manager → enable CONNECT",
                    "Recents → pull CONNECT down to lock it",
                ),
                intent = tryIntent(
                    "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                    "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                ),
            )
            "huawei", "honor" -> Guide(
                brand = "Huawei / Honor",
                steps = listOf(
                    "Settings → Battery → App launch → CONNECT",
                    "Turn off Manage automatically, then enable Auto-launch, Secondary launch and Run in background",
                    "Recents → pull CONNECT down to lock it",
                ),
                intent = tryIntent(
                    "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
                    "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                ),
            )
            "samsung" -> Guide(
                brand = "Samsung",
                steps = listOf(
                    "Settings → Apps → CONNECT → Battery → Unrestricted",
                    "Settings → Battery → Background usage limits → make sure CONNECT is not in Sleeping or Deep sleeping apps",
                    "Add CONNECT to Never sleeping apps",
                ),
                intent = tryIntent("com.samsung.android.lool" to "com.samsung.android.sm.battery.ui.BatteryActivity"),
            )
            else -> null
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    /**
     * The AOSP exemption dialog; explain why before calling (the UI does). Play allows this for apps that must keep
     * a connection to a companion device, which is exactly what CONNECT's foreground service does.
     */
    @SuppressLint("BatteryLife")
    fun batteryExemptionIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())

    /** Last resort when a vendor deep link does not resolve: the app's own settings page. */
    fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
