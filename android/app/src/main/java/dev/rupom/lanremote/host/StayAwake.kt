package dev.rupom.lanremote.host

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings

/**
 * Battery managers that keep a host from answering. Xiaomi freezes even apps with a foreground service a few
 * seconds after the screen goes off, unless the owner exempts them. Only the owner can change these settings.
 */
internal object StayAwake {
    val xiaomi = listOf("xiaomi", "redmi", "poco").any { it.equals(Build.MANUFACTURER, true) || it.equals(Build.BRAND, true) }

    fun exempt(context: Context) =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    /** Android's own question. Xiaomi shows its battery page for this app instead. */
    @SuppressLint("BatteryLife") // Hosting does not work without it on some phones.
    fun askExemption(context: Context) {
        val app = Uri.parse("package:" + context.packageName)
        for (action in listOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
            if (runCatching { context.startActivity(Intent(action, app)) }.isSuccess) return
    }

    /** Xiaomi delivers the start of the phone only to apps with Autostart. Null when it does not say. */
    fun autostart(context: Context): Boolean? {
        if (!xiaomi) return true
        return try {
            val mode = AppOpsManager::class.java.getMethod("checkOpNoThrow", Int::class.java, Int::class.java, String::class.java)
                .invoke(context.getSystemService(AppOpsManager::class.java), OP_AUTOSTART, Process.myUid(), context.packageName) as Int
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) { null }
    }
    fun openAutostart(context: Context) {
        val page = Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
        if (runCatching { context.startActivity(page) }.isFailure)
            runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))) }
    }
    private const val OP_AUTOSTART = 10008
}
