package com.example.vision

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlin.math.abs

/**
 * 讀取耗電和溫度，用來評估省電程度。
 * 注意：充電時電流數值沒有意義，量耗電請拔掉充電線。
 */
class PowerMonitor(private val context: Context) {

    private val battery = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    fun read(): String {
        val intent: Intent? = context.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
        val plugged = (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val tempC = (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val mV = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0

        // 大多數手機回報微安培（µA），少數回報毫安培
        val current = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val mA = if (current == Int.MIN_VALUE || current == 0) null
        else abs(current).let { if (it > 20_000) it / 1000 else it }

        val sb = StringBuilder()
        if (plugged) sb.append("充電中（耗電不準）")
        else if (mA != null) {
            val watts = mA * mV / 1_000_000f
            sb.append("耗電 %d mA ≈ %.1f W".format(mA, watts))
        } else sb.append("耗電：不支援")
        sb.append("\n電池 %.1f°C  %s".format(tempC, thermal()))
        return sb.toString()
    }

    private fun thermal(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
        return when (power.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "溫度正常"
            PowerManager.THERMAL_STATUS_LIGHT -> "微熱"
            PowerManager.THERMAL_STATUS_MODERATE -> "偏熱（可能降速）"
            PowerManager.THERMAL_STATUS_SEVERE -> "過熱（降速中）"
            else -> "嚴重過熱"
        }
    }
}
