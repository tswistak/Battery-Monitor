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

import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemReadTransport
import codes.swistak.batterymonitor.advancedstats.oem.OemTelemetry
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnyxFrontlightSourceTest {
    @Test
    fun `local Onyx channels retain zero brightness and inaccessible warmth as raw data`() {
        val commands = mutableListOf<String>()
        val executor = object : CommandExecutor {
            override fun run(command: String): String? {
                commands += command
                if ("onyx_bl_br" !in command || "onyx_bl_ct" !in command) return null
                val output = """
                    __BATTERY_MONITOR_OEM_FILE__/sys/class/backlight/onyx_bl_br/brightness
                    SUCCESS
                    0
                    __BATTERY_MONITOR_OEM_FILE__/sys/class/backlight/onyx_bl_ct/brightness
                    INACCESSIBLE
                """.trimIndent()
                return "\n$output\n"
            }
        }
        val now = BatteryMeasurementTime(1000L, 500L)
        val local = AdvancedBatterySnapshot().apply { accessMethod = "App UID" }
        val boox = OemReadTransport(executor, OemDevice(brand = "BOOX"), { now })

        OemTelemetry.collect(local, boox, providers = listOf(OnyxFrontlightSource))

        assertEquals(1, commands.size)
        val (brightness, warmth) = local.oemReadings
        assertEquals("0", brightness.raw.value?.trim())
        assertEquals(OemAvailability.INACCESSIBLE, warmth.latestAvailability)
        assertTrue(local.oemReadings.all { it.measurements.isEmpty() })
        assertFalse(OnyxFrontlightSource.matches(OemDevice(brand = "OnePlus")))
    }
}
