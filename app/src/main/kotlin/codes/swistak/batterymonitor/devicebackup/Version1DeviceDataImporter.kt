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
import codes.swistak.batterymonitor.monitoring.Predictor
import java.math.BigDecimal

internal object Version1DeviceDataImporter {
    const val VERSION = 1

    const val KEY_LOG_STATUS = "status"
    const val KEY_LOG_CHARGE = "charge"
    const val KEY_LOG_TIME = "time"
    const val KEY_LOG_TEMPERATURE = "temperature"
    const val KEY_LOG_VOLTAGE = "voltage"

    const val KEY_LAST_LOG_EXPORT_TIME = "lastLogExportTime"

    const val KEY_AVERAGE_DISCHARGE = "averageDischarge"
    const val KEY_AVERAGE_RECHARGE_AC = "averageRechargeAc"
    const val KEY_AVERAGE_RECHARGE_WIRELESS = "averageRechargeWireless"
    const val KEY_AVERAGE_RECHARGE_USB = "averageRechargeUsb"

    val predictorPreferenceKeysByBackupKey: Map<String, String> = linkedMapOf(
        KEY_AVERAGE_DISCHARGE to Predictor.KEY_AVERAGE[0],
        KEY_AVERAGE_RECHARGE_AC to Predictor.KEY_AVERAGE[1],
        KEY_AVERAGE_RECHARGE_WIRELESS to Predictor.KEY_AVERAGE[2],
        KEY_AVERAGE_RECHARGE_USB to Predictor.KEY_AVERAGE[3],
    )

    fun restoreLog(values: Map<String, Any?>): LogRecord = LogRecord(
        status = values.requiredStatus(),
        charge = values.optionalInt(KEY_LOG_CHARGE),
        time = values.requiredTime(),
        temperature = values.optionalInt(KEY_LOG_TEMPERATURE),
        voltage = values.optionalInt(KEY_LOG_VOLTAGE),
    )

    fun restorePredictor(values: Map<String, Any?>): Map<String, Float> = buildMap {
        for ((backupKey, preferenceKey) in predictorPreferenceKeysByBackupKey) {
            if (!values.containsKey(backupKey)) continue
            val value = values[backupKey]
            require(value is Number) { "Invalid predictor value for '$backupKey'" }
            val floatValue = value.toFloat()
            require(floatValue.isFinite()) { "Invalid predictor value for '$backupKey'" }
            put(preferenceKey, floatValue)
        }
    }

    private fun Map<String, Any?>.requiredStatus(): Int {
        val key = KEY_LOG_STATUS
        require(containsKey(key)) { "Missing log value '$key'" }
        return integerValue(key, get(key))
    }

    private fun Map<String, Any?>.optionalInt(key: String): Int? {
        val value = get(key) ?: return null
        return integerValue(key, value)
    }

    private fun Map<String, Any?>.requiredTime(): Long {
        val key = KEY_LOG_TIME
        require(containsKey(key)) { "Missing log value '$key'" }
        return requireNotNull(get(key).backupTimestamp()) { "Invalid log value for '$key'" }
    }

    private fun integerValue(key: String, value: Any?): Int {
        val longValue = requireNotNull(value.backupTimestamp()) { "Invalid log value for '$key'" }
        require(longValue in Int.MIN_VALUE..Int.MAX_VALUE) { "Invalid log value for '$key'" }
        return longValue.toInt()
    }
}

internal fun Any?.backupTimestamp(): Long? {
    if (this is Long) return this
    if (this is Int) return toLong()
    if (this !is Number) return null
    val value = toString().toBigDecimalOrNull() ?: return null
    return if (value >= BigDecimal.valueOf(Long.MIN_VALUE) && value <= BigDecimal.valueOf(Long.MAX_VALUE) &&
        value.stripTrailingZeros()
            .scale() <= 0
    ) value.toLong() else null
}
