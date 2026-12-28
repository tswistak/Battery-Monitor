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
package codes.swistak.batterymonitor.advancedstats.oem.providers

import codes.swistak.batterymonitor.advancedstats.FULL_BATTERY_PERCENT
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemReading
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

internal object SamsungProtectionSource : OemDataSource {
    override val id = "samsung.battery_protection"
    override val frameworkDump = true

    private val delimiters = charArrayOf(':', '=')
    private const val MODE = "mProtectBatteryMode"
    private const val MAX_MODE = 4
    private const val MAXIMUM = "mMaximumProtectionThreshold"
    private const val DEFAULT = "mProtectionThreshold"
    private const val ENABLE = "mFullCapacityEnable"
    val fields = setOf(MODE, MAXIMUM, DEFAULT, ENABLE)

    override fun matches(device: OemDevice) = device.isBrand("Samsung")

    fun dumpFields(rawDump: String?): Map<String, String> {
        if (rawDump == null || rawDump.lineSequence().none { it.trim() == "Current Battery Service state:" }) {
            return emptyMap()
        }
        return buildMap {
            for (line in rawDump.lineSequence()) {
                val separator = line.indexOfAny(delimiters)
                val field = line.take(separator.coerceAtLeast(0)).trim()
                if (field !in fields) continue
                val value = line.substring(separator + 1).trim()
                val scalar = value.toIntOrNull()?.toString() ?: value.toBooleanStrictOrNull()?.toString().orEmpty()
                put(field, if (field in this && get(field) != scalar) "" else scalar)
            }
        }
    }

    fun compareSettings(reading: OemReading, globalSetting: (String) -> String?): OemReading {
        if (reading.provider != id || reading.retained || reading.latestAvailability != OemAvailability.SUCCESS) {
            return reading
        }
        val measurement = reading.measurements.singleOrNull()
        val key = when (measurement?.metric) {
            "samsung_protect_battery_mode" -> "protect_battery"
            "samsung_maximum_protection_threshold" -> "battery_protection_threshold"
            else -> null
        }
        val configured = key?.let(globalSetting)?.toIntOrNull()
        return if (configured != null && measurement != null && configured != measurement.value.toIntOrNull()) {
            val note = "${measurement.note.orEmpty()} Conflict with Settings.Global.$key."
            reading.copy(measurements = listOf(measurement.copy(note = note)))
        } else reading
    }

    override fun collect(access: OemReadAccess) = access.batteryDump(fields).map { raw ->
        if (raw.availability != OemAvailability.SUCCESS || measurement(raw) != null) raw
        else raw.copy(availability = OemAvailability.MALFORMED)
    }

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull(::measurement)

    private fun measurement(raw: OemRaw): OemMeasurement? {
        val value = raw.successValue() ?: return null
        fun metadata(metric: String, note: String, unit: OemUnit = OemUnit.NONE) =
            OemMeasurement(metric, raw.path, value, unit, OemKind.METADATA, OemScope.CHARGER, note = note)

        return when (raw.path) {
            "dumpsys battery / $MODE" -> value.toIntOrNull()?.takeIf { it in 0..MAX_MODE }?.let {
                metadata(
                    "samsung_protect_battery_mode",
                    "Framework mode code. Its meaning depends on the One UI version.",
                )
            }

            "dumpsys battery / $MAXIMUM" -> value.toIntOrNull()?.takeIf { it in 0..FULL_BATTERY_PERCENT }?.let {
                metadata(
                    "samsung_maximum_protection_threshold",
                    "Maximum-mode setting or framework fallback. May remain set while protection is off.",
                    OemUnit.PERCENT,
                )
            }

            "dumpsys battery / $DEFAULT" -> value.toIntOrNull()?.takeIf { it in 0..FULL_BATTERY_PERCENT }?.let {
                metadata("samsung_protection_threshold", "Framework default threshold.", OemUnit.PERCENT)
            }

            "dumpsys battery / $ENABLE" -> value.toBooleanStrictOrNull()?.let {
                metadata("samsung_full_capacity_enable", "Compatibility flag from BatteryService.")
            }

            else -> null
        }
    }
}

internal class SamsungSm8550Source(private val verifiedDriver: ((OemDevice) -> Boolean)? = null) : OemDataSource {
    override val id = "samsung.sm8550_full_soc"
    override fun matches(device: OemDevice) = device.isBrand("Samsung") && verifiedDriver?.invoke(device) == true

    override fun collect(access: OemReadAccess): List<OemRaw> {
        if (!matches(access.device)) return emptyList()
        return access.files(listOf(CAPACITY, RECHARGE, EVENT)).map { raw ->
            if (raw.availability != OemAvailability.SUCCESS || measurement(raw) != null) raw
            else raw.copy(availability = OemAvailability.MALFORMED)
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> =
        if (verifiedDriver == null) emptyList() else raw.mapNotNull(::measurement)

    private fun measurement(raw: OemRaw): OemMeasurement? {
        val number = raw.successValue()?.toIntOrNull() ?: return null
        return when (raw.path) {
            CAPACITY -> number.takeIf { it in 0..FULL_BATTERY_PERCENT }?.let {
                OemMeasurement(
                    "samsung_full_capacity_threshold",
                    raw.path,
                    it.toString(),
                    OemUnit.PERCENT,
                    if (it in 1..<FULL_BATTERY_PERCENT) OemKind.LIMIT else OemKind.METADATA,
                    OemScope.CHARGER,
                    note = "Driver threshold, which can temporarily change during sleep.",
                )
            }

            RECHARGE -> number.takeIf { it == 0 || it == 1 }?.let {
                OemMeasurement(
                    "samsung_soc_recharge",
                    raw.path,
                    (it == 1).toString(),
                    OemUnit.NONE,
                    OemKind.STATE,
                    OemScope.CHARGER,
                )
            }

            EVENT -> OemMeasurement(
                "samsung_full_capacity_event",
                raw.path,
                (number and FULL_CAPACITY_BIT != 0).toString(),
                OemUnit.NONE,
                OemKind.STATE,
                OemScope.CHARGER,
                note = "Full capacity event bit from the SM8550 battery driver.",
            )

            else -> null
        }
    }

    private companion object {
        const val BASE = "/sys/class/power_supply/battery"
        const val CAPACITY = "$BASE/batt_full_capacity"
        const val RECHARGE = "$BASE/batt_soc_rechg"
        const val EVENT = "$BASE/batt_misc_event"
        const val FULL_CAPACITY_BIT = 0x01000000
    }
}
