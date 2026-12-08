/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.devicebackup

import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation

internal object Version3DeviceDataImporter {
    const val VERSION = 3
    const val KEY_LOG_POWER_MONITORS = "powerMonitors"

    fun restoreLog(
        values: Map<String, Any?>, powerMonitors: List<PowerMonitorObservation>
    ): LogRecord = Version2DeviceDataImporter.restoreLog(values).copy(powerMonitors = powerMonitors)
}
