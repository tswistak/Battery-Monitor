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
package codes.swistak.batterymonitor.devicebackup

import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation

internal object Version4DeviceDataImporter {
    const val VERSION = 4
    const val POLICY = "remainingChargeAssessment"
    const val WARNING = "remainingChargeWarning"
    const val SESSION = "remainingChargeSession"

    fun restoreLog(values: Map<String, Any?>, powerMonitors: List<PowerMonitorObservation>): LogRecord {
        val record = Version3DeviceDataImporter.restoreLog(values, powerMonitors)
        val warning = values[WARNING]
        require(warning == null || warning is Boolean)
        require(warning != true || record.remainingChargeMicroampHours != null)
        return record.copy(chargeWarning = warning == true)
    }
}
