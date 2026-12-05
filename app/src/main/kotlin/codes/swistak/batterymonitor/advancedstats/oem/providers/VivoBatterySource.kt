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

/** Fixed ACTION_BATTERY_CHANGED extra names documented by Charging Observation Platform. */
internal object VivoBatterySource : OemDataSource {
    override val id = "vivo.battery_broadcast"
    override val schema = "charging-extra-int-1"

    private val fields =
        setOf("charging_speed", "adapter_power", "reverse_wireless_chg_state", "wls_otg_status")

    override fun matches(device: OemDevice) = device.isBrand("vivo", "iqoo")

    override fun collect(access: OemReadAccess): List<OemRaw> =
        access.batteryExtras(fields).map { reading ->
            val number = reading.value?.toIntOrNull()
            when {
                reading.availability != OemAvailability.SUCCESS -> reading
                number == null -> reading.copy(availability = OemAvailability.MALFORMED)
                number < 0 -> reading.copy(availability = OemAvailability.NOT_READY)
                else -> reading
            }
        }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.mapNotNull { reading ->
        val number = reading.value?.toIntOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
        val metric = reading.path.substringAfterLast(" / ")
        if (reading.availability != OemAvailability.SUCCESS || metric !in fields || metric == "adapter_power") {
            return@mapNotNull null
        }
        OemMeasurement(
            metric,
            reading.path,
            number.toString(),
            OemUnit.NONE,
            OemKind.STATE,
            OemScope.CHARGER,
            note = "vivo charging state code"
        )
    }
}
