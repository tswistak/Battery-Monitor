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
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess

internal object OnyxFrontlightSource : OemDataSource {
    override val id = "onyx.frontlight"
    override fun matches(device: OemDevice) = device.isBrand("Onyx", "BOOX", "Onyx International")
    override fun collect(access: OemReadAccess) = access.files(
        listOf("/sys/class/backlight/onyx_bl_br/brightness", "/sys/class/backlight/onyx_bl_ct/brightness"),
    ).map { raw ->
        if (raw.availability != OemAvailability.SUCCESS) raw.copy(value = null)
        else if (raw.value?.trim()?.toIntOrNull()?.let { it >= 0 } == true) raw
        else raw.copy(value = null, availability = OemAvailability.MALFORMED)
    }

    override fun interpret(raw: List<OemRaw>) = emptyList<OemMeasurement>()
}
