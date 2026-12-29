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

internal object Version5DeviceDataImporter {
    const val VERSION = 5
    const val CURRENT_SOURCE = "currentSource"
    const val CURRENT_MULTIPLIER = "currentMultiplier"
    const val CURRENT_MULTIPLIER_AUTOMATIC = "currentMultiplierAutomatic"
    private const val MAX_SOURCE_LENGTH = 512

    fun restoreLog(values: Map<String, Any?>, powerMonitors: List<PowerMonitorObservation>): LogRecord {
        val record = Version4DeviceDataImporter.restoreLog(values, powerMonitors)
        val multiplier = multiplier(values[CURRENT_MULTIPLIER])
        val source = source(values[CURRENT_SOURCE])
        require(record.currentMicroAmps != null || (source == null && multiplier == null))
        val automatic = values[CURRENT_MULTIPLIER_AUTOMATIC]?.let {
            require(it is Boolean && multiplier != null)
            it
        }
        return record.copy(
            currentSource = source,
            currentMultiplier = multiplier,
            currentMultiplierAutomatic = automatic,
        )
    }

    fun source(value: Any?): String? {
        if (value == null) return null
        require(value is String && value.length in 1..MAX_SOURCE_LENGTH && value.isNotBlank())
        require(value.none { it.isISOControl() } && value.trimStart().first() !in "=+-@")
        return value
    }

    fun multiplier(value: Any?): Int? {
        if (value == null) return null
        require(value is Int || value is Long)
        return requireNotNull(value.toString().toIntOrNull()).also { require(it != 0) }
    }
}
