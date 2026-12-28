/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.monitoring

import codes.swistak.batterymonitor.monitoring.charginglimit.MIN_PLAUSIBLE_OEM_PERCENT
import codes.swistak.batterymonitor.monitoring.charginglimit.ResolvedTarget
import codes.swistak.batterymonitor.monitoring.charginglimit.TargetSource

internal enum class AndroidBatteryStatus(val code: Int) {
    UNKNOWN(BatteryInfo.STATUS_UNKNOWN),
    CHARGING(BatteryInfo.STATUS_CHARGING),
    DISCHARGING(BatteryInfo.STATUS_DISCHARGING),
    NOT_CHARGING(BatteryInfo.STATUS_NOT_CHARGING),
    FULL(BatteryInfo.STATUS_FULLY_CHARGED),
    ;

    val chargingOrPaused: Boolean get() = this == CHARGING || this == NOT_CHARGING

    companion object {
        fun fromCode(code: Int): AndroidBatteryStatus? = entries.firstOrNull { it.code == code }
    }
}

private const val PROFILE_TOO_HOT = 3
private const val PROFILE_LONG_LIFE = 4
private const val PROFILE_ADAPTIVE = 5

internal enum class AndroidChargingProfile(val code: Int) {
    UNKNOWN(0),
    NORMAL(1),
    TOO_COLD(2),
    TOO_HOT(PROFILE_TOO_HOT),
    LONG_LIFE(PROFILE_LONG_LIFE),
    ADAPTIVE(PROFILE_ADAPTIVE),
    ;

    companion object {
        fun fromCode(code: Int): AndroidChargingProfile = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

internal sealed interface ChargingRestriction {
    data class Health(val code: Int) : ChargingRestriction
    data object TooCold : ChargingRestriction
    data object TooHot : ChargingRestriction
}

internal fun chargingRestriction(
    plugged: Int,
    status: Int,
    health: Int,
    profile: AndroidChargingProfile,
): ChargingRestriction? = when {
    AndroidBatteryStatus.fromCode(status)?.chargingOrPaused != true -> null
    health in (BatteryInfo.HEALTH_GOOD + 1)..BatteryInfo.HEALTH_MAX -> ChargingRestriction.Health(health)
    !BatteryInfo.isConnected(plugged) -> null
    profile == AndroidChargingProfile.TOO_COLD -> ChargingRestriction.TooCold
    profile == AndroidChargingProfile.TOO_HOT -> ChargingRestriction.TooHot
    else -> null
}

internal fun connectedChargingState(plugged: Int, status: Int): Boolean = BatteryInfo.isConnected(plugged) &&
    AndroidBatteryStatus.fromCode(status)?.chargingOrPaused == true

internal fun reachedDeviceLimit(
    target: ResolvedTarget?,
    level: Int?,
    plugged: Int,
    status: Int,
    restriction: ChargingRestriction?,
): Int? {
    if (target?.source != TargetSource.DEVICE ||
        target.percent !in MIN_PLAUSIBLE_OEM_PERCENT..<BatteryInfo.FULL_PERCENT
    ) {
        return null
    }
    return target.percent.takeIf {
        connectedChargingState(plugged, status) && restriction == null &&
            level in it..BatteryInfo.FULL_PERCENT
    }
}
