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

import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

internal class OnePlusQpnpChargerSource(private val verifiedDriver: (OemDevice) -> Boolean = { false }) :
    OemDataSource {
    override val id = "oneplus.qpnp_smbcharger"

    override fun matches(device: OemDevice) = device.isBrand("OnePlus") &&
        OnePlusQpnpSource.hasOnePlus2Identifier(device) && verifiedDriver(device)

    override fun collect(access: OemReadAccess): List<OemRaw> {
        if (!matches(access.device)) return emptyList()
        return access.files(paths).map { raw ->
            if (raw.availability != OemAvailability.SUCCESS) raw
            else raw.copy(availability = availability(raw.path, raw.successValue()?.toIntOrNull()))
        }
    }

    private fun availability(path: String, number: Int?): OemAvailability = when {
        number == null || number < 0 -> OemAvailability.MALFORMED
        path in flags && number > 1 -> OemAvailability.MALFORMED
        path == AICL_LIMIT && number == 0 -> OemAvailability.NOT_READY
        path == PROTECTION && number !in reasons -> OemAvailability.UNSUPPORTED
        else -> OemAvailability.SUCCESS
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.mapNotNull { row ->
        val path = row.path
        val value = row.successValue()?.toIntOrNull() ?: return@mapNotNull null
        if (availability(path, value) != OemAvailability.SUCCESS) return@mapNotNull null
        val metric = when (path) {
            PROTECTION -> "qpnp_protection_reason"
            AICL_LIMIT -> "qpnp_aicl_limit"
            THERMAL -> "qpnp_thermal_level"
            else -> flags[path] ?: return@mapNotNull null
        }
        val currentLimit = path == AICL_LIMIT
        OemMeasurement(
            metric,
            path,
            value.toString(),
            if (currentLimit) OemUnit.UA else OemUnit.NONE,
            if (currentLimit) OemKind.LIMIT else OemKind.STATE,
            if (currentLimit) OemScope.INPUT_PORT else OemScope.CHARGER,
            note = if (path == PROTECTION) reasons[value] else null,
        )
    }

    private companion object {
        const val BATTERY = "/sys/class/power_supply/battery"
        const val PROTECTION = "$BATTERY/chg_protect_status"
        const val AICL_LIMIT = "$BATTERY/input_current_max"
        const val THERMAL = "$BATTERY/system_temp_level"

        val flags = mapOf(
            "$BATTERY/battery_charging_enabled" to "qpnp_battery_user_allowed",
            "$BATTERY/charging_enabled" to "qpnp_input_user_allowed",
            "$BATTERY/input_current_settled" to "qpnp_aicl_complete",
        )
        val paths = flags.keys.toList() + listOf(PROTECTION, AICL_LIMIT, THERMAL)

        // Code 8 is declared but the reviewed vendor getter does not return it.
        val reasons = mapOf(
            0 to "No reason reported. This also occurs without an input source.",
            1 to "The driver reports input overvoltage.",
            2 to "The driver reports a battery presence problem.",
            3 to "The driver reports a charging timeout.",
            4 to "The driver reports battery overvoltage.",
            5 to "The driver reports a hot battery.",
            6 to "The driver reports a cold battery.",
            7 to "The driver reports a slightly cold battery.",
            9 to "The driver reports a warm battery.",
        )
    }
}
