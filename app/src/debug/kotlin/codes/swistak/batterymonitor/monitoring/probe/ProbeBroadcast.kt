package codes.swistak.batterymonitor.monitoring.probe

import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import codes.swistak.batterymonitor.advancedstats.AndroidCycleCount
import codes.swistak.batterymonitor.monitoring.AndroidChargingProfile
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageValidator

private val temperaturesDeciC = -1000..2000
private val statuses = BatteryInfo.STATUS_UNKNOWN..BatteryInfo.STATUS_MAX
private val healthCodes = BatteryInfo.HEALTH_UNKNOWN..BatteryInfo.HEALTH_MAX

internal fun ProbeFields.addBroadcast(intent: Intent) {
    if (intent.action != Intent.ACTION_BATTERY_CHANGED) return
    fun reading(key: String) = intent.getIntExtra(key, Int.MIN_VALUE)

    val level = reading(BatteryManager.EXTRA_LEVEL)
    val scale = reading(BatteryManager.EXTRA_SCALE)
    if (scale > 0 && level in 0..scale) put("levelPct", level.toLong() * BatteryInfo.FULL_PERCENT / scale)
    put("status", reading(BatteryManager.EXTRA_STATUS).takeIf { it in statuses })
    put("health", reading(BatteryManager.EXTRA_HEALTH).takeIf { it in healthCodes })
    val plugged = reading(BatteryManager.EXTRA_PLUGGED)
    val dock = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && plugged == BatteryManager.BATTERY_PLUGGED_DOCK
    if (plugged == 0 || BatteryInfo.isConnected(plugged) || dock) put("plugged", plugged)
    put("voltageMv", reading(BatteryManager.EXTRA_VOLTAGE).takeIf(BatteryVoltageValidator::isValidBroadcastMillivolts))
    put("temperatureDeciC", reading(BatteryManager.EXTRA_TEMPERATURE).takeIf { it in temperaturesDeciC })
    put("maxChargingCurrentUa", reading("max_charging_current").takeIf { it >= 0 })
    put("maxChargingVoltageUv", reading("max_charging_voltage").takeIf { it >= 0 })
    put("cycleCount", AndroidCycleCount.read(intent))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val status = reading(BatteryManager.EXTRA_CHARGING_STATUS)
        if (AndroidChargingProfile.entries.any { it.code == status }) put("chargingStatus", status)
    }
    intent.extras?.let { addOemExtras(it) }
}

@Suppress("DEPRECATION")
private fun Bundle.code(vararg names: String): Long? = names.firstNotNullOfOrNull { key ->
    when (val value = get(key)) {
        is Int -> value.toLong().takeIf { it >= 0 }
        is Long -> value.takeIf { it >= 0 }
        else -> null
    }
}

@Suppress("DEPRECATION")
private fun Bundle.flag(vararg names: String): Boolean? = names.firstNotNullOfOrNull { key ->
    when (get(key)) {
        true, 1, 1L -> true
        false, 0, 0L -> false
        else -> null
    }
}

private fun ProbeFields.addOemExtras(extras: Bundle) {
    val values = mapOf(
        "oemChargeType" to extras.code("charge_type", "ChargeType", "charger_type", "charging_type"),
        "oemChargerTechnology" to extras.code("ChargerTechnology", "charger_technology"),
        "oemHvCharger" to when (extras.flag("hv_charger")) {
            true -> 1L
            false -> 0L
            null -> extras.code("hv_charger")
        },
        "oemProtocolType" to extras.code("protocol_type"),
        "oemAdapterPowerW" to extras.code("adapter_power_w"),
        "oemFastCharge" to extras.flag("ChargeFastCharger", "fast_charge"),
        "oemSuperFastCharge" to extras.flag("ChargeSuperFastCharger", "SuperFastCharger", "super_fast_charge"),
    ).filterValues { it != null }
    if (values.isNotEmpty()) put("oemSource", "broadcast")
    values.forEach { (name, value) -> put(name, value) }
}
