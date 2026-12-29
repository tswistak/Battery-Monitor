package codes.swistak.batterymonitor.monitoring.probe

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import codes.swistak.batterymonitor.advancedstats.AdbBatteryPermission
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.common.getIntPropertyCompat
import codes.swistak.batterymonitor.monitoring.BatteryCurrent
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.privileged.PrivilegedAccess

private const val HEADROOM_INTERVAL_MS = 10_000L
private val percentages = 0..BatteryInfo.FULL_PERCENT

private val headroom = ThermalHeadroomSampler()

internal class ThermalHeadroomSampler {
    private var nextReadMs = 0L

    @Synchronized
    fun sample(elapsedMs: Long, read: () -> Float): Float? {
        if (elapsedMs < nextReadMs) return null
        nextReadMs = elapsedMs + HEADROOM_INTERVAL_MS
        return runCatching(read).getOrNull()?.takeIf { it.isFinite() && it >= 0f }
    }
}

internal class ProbeSystem(private val context: Context) {
    private var healthPermissionDenied = false

    fun collect(elapsedMs: Long): ProbeFields {
        val fields = ProbeFields()
        runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()?.let {
            fields.addPower(it, elapsedMs)
        }
        runCatching { context.getSystemService(BatteryManager::class.java) }.getOrNull()?.let {
            fields.addBattery(it)
        }
        return fields
    }

    private fun ProbeFields.addPower(power: PowerManager, elapsedMs: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            put("thermalHeadroom", headroom.sample(elapsedMs) { power.getThermalHeadroom(0) })
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(
                "thermalStatus",
                runCatching { power.currentThermalStatus }.getOrNull()
                    ?.takeIf { it in PowerManager.THERMAL_STATUS_NONE..PowerManager.THERMAL_STATUS_SHUTDOWN },
            )
        }
        put("isPowerSaveMode", runCatching { power.isPowerSaveMode }.getOrNull())
        put("isDeviceIdleMode", runCatching { power.isDeviceIdleMode }.getOrNull())
        put("isInteractive", runCatching { power.isInteractive }.getOrNull())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val ms = runCatching { power.batteryDischargePrediction?.toMillis() }.getOrNull()
            put("dischargeTimeRemainingMs", ms?.takeIf { it >= 0 })
        }
    }

    private fun ProbeFields.addBattery(battery: BatteryManager) {
        fun current(id: Int) = battery.property(id)?.toLong()?.takeIf(BatteryCurrent::isValidMicroAmps)

        fun counter(id: Int) = runCatching { battery.getLongProperty(id) }.getOrNull()?.takeIf { it >= 0 }

        put("currentNowUa", current(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))
        put("currentAverageUa", current(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE))
        put("chargeCounterUah", counter(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER))
        put("energyCounterNwh", counter(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER))
        put("capacityPct", battery.property(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in percentages })
        val statuses = BatteryManager.BATTERY_STATUS_UNKNOWN..BatteryManager.BATTERY_STATUS_FULL
        put("bmStatus", battery.property(BatteryManager.BATTERY_PROPERTY_STATUS)?.takeIf { it in statuses })
        put("isCharging", runCatching { battery.isCharging }.getOrNull())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val ms = runCatching { battery.computeChargeTimeRemaining() }.getOrNull()
            put("chargeTimeRemainingMs", ms?.takeIf { it >= 0 })
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) addPolicyAndHealth(battery)
    }

    private fun BatteryManager.property(id: Int) = runCatching { getIntPropertyCompat(id) }.getOrNull()

    private fun ProbeFields.addPolicyAndHealth(battery: BatteryManager) {
        val granted = runCatching { AdbBatteryPermission.BATTERY_STATS.isGranted(context) }.getOrNull() ?: return
        val enabled = granted && PrivilegedAccess.settings.adb
        if (enabled) {
            val policy = battery.property(AdvancedBatteryStatsCollector.BATTERY_PROPERTY_CHARGING_POLICY)
            put("chargingPolicy", policy?.takeIf { it >= 0 })
        }
        val canTryUnprivileged = !granted && !healthPermissionDenied
        if (enabled || AdvancedBatteryStatsCollector.publicStateOfHealth || canTryUnprivileged) {
            val health = runCatching {
                battery.getIntPropertyCompat(AdvancedBatteryStatsCollector.BATTERY_PROPERTY_STATE_OF_HEALTH)
            }.onFailure { if (it is SecurityException) healthPermissionDenied = true }.getOrNull()
            put("stateOfHealthPct", health?.takeIf { it in percentages })
        }
    }
}
