/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.monitoring

import codes.swistak.batterymonitor.widgets.WidgetSnapshot

internal val BatteryInfo.chargingOrFull: Boolean
    get() = status == BatteryInfo.STATUS_CHARGING || status == BatteryInfo.STATUS_FULLY_CHARGED ||
        reachedDeviceLimit != null

internal fun BatteryInfo.showChargingIndicator(enabled: Boolean, includeFull: Boolean = false): Boolean =
    enabled && reachedDeviceLimit == null && !chargingRestricted &&
        (status == BatteryInfo.STATUS_CHARGING || (includeFull && status == BatteryInfo.STATUS_FULLY_CHARGED))

internal data class LimitNotification(val sample: WidgetSnapshot, val statusMinutes: Int, val live: Boolean) {
    fun equivalentTo(previous: LimitNotification?): Boolean =
        previous != null && sample.sameDeviceLimitHold(previous.sample) &&
            live == previous.live && statusMinutes == previous.statusMinutes &&
            sample.health == previous.sample.health &&
            sample.temperatureTenthsCelsius == previous.sample.temperatureTenthsCelsius &&
            sample.voltageMillivolts == previous.sample.voltageMillivolts &&
            sample.currentMicroAmps == previous.sample.currentMicroAmps &&
            sample.remainingChargeMicroampHours == previous.sample.remainingChargeMicroampHours
}

internal fun shouldRequestLiveUpdate(
    supported: Boolean,
    enabledInSystem: Boolean,
    mode: String,
    chargingOrFull: Boolean,
): Boolean = supported && enabledInSystem && when (mode) {
    "always" -> true
    "charging" -> chargingOrFull
    else -> false
}
