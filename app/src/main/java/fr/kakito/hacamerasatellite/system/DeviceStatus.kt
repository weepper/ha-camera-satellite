package fr.kakito.hacamerasatellite.system

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/**
 * Battery / thermal readings published to HA and shown on the dashboard.
 *
 * Honesty note: Android exposes no direct SoC temperature API on most
 * devices. We publish (a) battery temperature from the sticky
 * BATTERY_CHANGED intent and (b) the thermal *status* enum (API 29+,
 * [ThermalPolicy] names). On API 30+ [PowerManager.currentThermalStatus]
 * headroom exists too; we keep to status for API 26 compatibility.
 */
data class DeviceStatus(
    val batteryPercent: Int,
    val batteryTemperatureC: Double?,
    val thermalStatus: Int,
    val isCharging: Boolean
) {
    val thermalName: String get() = ThermalPolicy.nameOf(thermalStatus)
}

object DeviceStatusReader {

    fun read(context: Context): DeviceStatus {
        val batteryIntent: Intent? = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        // Tenths of a degree Celsius.
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?: Int.MIN_VALUE
        val batteryTempC = if (tempTenths == Int.MIN_VALUE) null else tempTenths / 10.0
        val charging = batteryIntent?.getIntExtra(
            BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN
        ) == BatteryManager.BATTERY_STATUS_CHARGING ||
            batteryIntent?.getIntExtra(
                BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN
            ) == BatteryManager.BATTERY_STATUS_FULL

        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.currentThermalStatus ?: ThermalPolicy.STATUS_NONE
        } else {
            ThermalPolicy.STATUS_NONE
        }
        return DeviceStatus(percent, batteryTempC, thermalStatus, charging)
    }
}
