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
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

private enum class GoogleCsi(val code: String) { NORMAL("1"), COLD("2"), HOT("3"), LONG_LIFE("4"), ADAPTIVE("5") }
private enum class GooglePolicyVote(val code: String, val note: String? = null) {
    DEFAULT("1"),
    ADAPTIVE_AON("2", "An adaptive threshold can match a fixed limit."),
    ADAPTIVE_AC("3"),
    LONG_LIFE("4"),
    FORCE_FULL("5", "Temporary full-charge policy can override a configured limit."),
}

internal object GoogleBmsCharging {
    private const val BATTERY = "/sys/class/power_supply/battery"
    private val stages = setOf("Inactive", "Disabled", "Enabled", "Active", "Done")

    val markers = setOf("charge_details", "ttf_stats", "charge_stage", "charge_limit")
    val fields =
        setOf("charging_policy", "charging_state", "charge_to_limit", "charging_speed", "charge_stage", "charge_limit")
    val paths = (fields + "charge_deadline").mapTo(mutableSetOf()) { "$BATTERY/$it" }

    fun recognized(device: OemDevice, entries: Set<String>) = device.hasPixelBattery() && entries.containsAll(markers)

    fun classify(reading: OemRaw): OemRaw {
        if (reading.availability != OemAvailability.SUCCESS || reading.path !in paths) return reading
        val value = reading.value.orEmpty().trim()
        val number = value.toLongOrNull()
        val availability = when {
            measurement(reading.path, value) != null -> OemAvailability.SUCCESS

            number == null -> OemAvailability.MALFORMED

            reading.path == "$BATTERY/charge_deadline" && number < 0 -> OemAvailability.NOT_READY

            reading.path == "$BATTERY/charging_policy" || reading.path == "$BATTERY/charging_state" ->
                if (number == -1L || number == 0L) OemAvailability.NOT_READY else OemAvailability.UNSUPPORTED

            number == -1L && reading.path != "$BATTERY/charge_stage" -> OemAvailability.NOT_READY

            else -> OemAvailability.MALFORMED
        }
        return reading.copy(availability = availability)
    }

    fun measurement(path: String, value: String): OemMeasurement? {
        val code = value.trim()
        val field = path.substringAfterLast('/')
        fun state(metric: String, name: String, note: String? = null) =
            OemMeasurement(metric, path, name, OemUnit.NONE, OemKind.STATE, OemScope.CHARGER, note = note)

        return when (path) {
            "$BATTERY/charging_state" -> GoogleCsi.entries.firstOrNull { it.code == code }?.let {
                state("google_charging_state", it.name)
            }

            "$BATTERY/charging_policy" -> GooglePolicyVote.entries.firstOrNull { it.code == code }?.let {
                state("google_charging_policy", it.name, it.note)
            }

            "$BATTERY/charge_stage" -> value.trim().takeIf { it in stages }?.let {
                state(field, it, if (it == "Active") "This stage includes charging pauses." else null)
            }

            "$BATTERY/charge_deadline" -> code.toLongOrNull()?.takeIf { it >= 0 }?.let {
                OemMeasurement(
                    field,
                    path,
                    it.toString(),
                    OemUnit.SECONDS,
                    OemKind.ESTIMATE,
                    OemScope.CHARGER,
                    note = "Time remaining. Zero also denotes an expired or inactive session.",
                )
            }

            "$BATTERY/charge_limit", "$BATTERY/charge_to_limit", "$BATTERY/charging_speed" ->
                percentage(path, code.toIntOrNull())

            else -> null
        }
    }

    private fun percentage(path: String, number: Int?): OemMeasurement? {
        val field = path.substringAfterLast('/')
        if (number !in 0..FULL_BATTERY_PERCENT) return null
        val speed = field == "charging_speed"
        val note = when (field) {
            "charging_speed" -> "Relative to the driver's adjusted request."
            "charge_to_limit" -> "Zero means only this threshold mechanism is inactive."
            else -> "Adaptive charging's always-on SOC threshold."
        }
        return OemMeasurement(
            if (field == "charge_limit") field else "google_$field",
            path,
            number.toString(),
            OemUnit.PERCENT,
            if (speed) OemKind.MEASUREMENT else OemKind.LIMIT,
            OemScope.CHARGER,
            note = note,
        )
    }
}
