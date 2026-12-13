package com.harkphone.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import org.json.JSONObject

/** Battery, screen aur app-naam jaisi chhoti jaankari ek jagah. */
object DeviceInfo {

    /** Battery pratishat (0-100), na mile to -1. */
    fun batteryPercent(context: Context): Int {
        val intent = context.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return -1
        return (level * 100) / scale
    }

    fun isCharging(context: Context): Boolean {
        val intent = context.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return false
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    fun batteryJson(context: Context): JSONObject = JSONObject()
        .put("percent", batteryPercent(context))
        .put("charging", isCharging(context))

    fun isScreenOn(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive ?: false
    }

    /** Package ka versionName (route memory me app version parkhne ke liye). */
    fun appVersion(context: Context, packageName: String?): String {
        if (packageName.isNullOrBlank()) return ""
        return try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    /** Package ka dikhne wala naam, na mile to package hi. */
    fun appLabel(context: Context, packageName: String?): String {
        if (packageName.isNullOrBlank()) return ""
        return try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            packageName
        }
    }
}
