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

import codes.swistak.batterymonitor.advancedstats.PowerSupplyReadPolicy
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnePlusChargerDiagnosticsTest {
    private val phone = OemDevice(brand = "OnePlus", device = "oneplus2", soc = "msm8994")
    private val battery = "/sys/class/power_supply/battery"
    private val verified = OnePlusQpnpChargerSource { true }
    private val values = mapOf(
        "battery_charging_enabled" to "1",
        "charging_enabled" to "1",
        "input_current_settled" to "1",
        "input_current_max" to "1500000",
        "system_temp_level" to "2",
        "chg_protect_status" to "5",
    )

    private inner class Access(override val device: OemDevice = phone, val fields: Map<String, String> = values) :
        OemReadAccess {
        override val bmsDriver = OemRaw("/sys/class/power_supply/bms/device/uevent", "DRIVER=qcom,qpnp-fg")
        val batches = mutableListOf<List<String>>()

        override fun entries(path: String): List<String> = error("Unexpected listing of $path")
        override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> {
            batches.add(paths)
            return paths.map { path -> OemRaw(path, fields[path.substringAfterLast('/')]) }
        }
    }

    @Test
    fun `a model and fuel gauge alone cannot enable charger reads`() {
        val unsupported = Access()
        val source = OnePlusQpnpChargerSource()
        assertFalse(source.matches(phone))
        assertTrue(source.collect(unsupported).isEmpty())
        assertTrue(unsupported.batches.isEmpty())
        for (device in listOf(phone.copy(brand = "Other"), phone.copy(device = "oneplus2t"))) {
            val other = Access(device)
            assertFalse(verified.matches(device))
            assertTrue(verified.collect(other).isEmpty())
            assertTrue(other.batches.isEmpty())
        }
        assertTrue(values.keys.none { PowerSupplyReadPolicy.allows("battery", it, phone) })
    }

    @Test
    fun `user permissions can coexist with a hot protection reason`() {
        val access = Access()
        val rows = verified.collect(access)
        assertEquals(values.keys.map { "$battery/$it" }.toSet(), access.batches.single().toSet())
        val metrics = verified.interpret(rows).associateBy { it.metric }
        assertEquals("1", metrics.getValue("qpnp_battery_user_allowed").value)
        assertEquals("1", metrics.getValue("qpnp_input_user_allowed").value)
        assertEquals("5", metrics.getValue("qpnp_protection_reason").value)
        assertEquals(OemUnit.NONE, metrics.getValue("qpnp_thermal_level").unit)
        assertEquals(OemUnit.UA, metrics.getValue("qpnp_aicl_limit").unit)
        assertEquals(OemKind.LIMIT, metrics.getValue("qpnp_aicl_limit").kind)
        assertTrue(metrics.values.none { it.kind == OemKind.MEASUREMENT || it.batteryStatistic != null })
    }

    @Test
    fun `AICL completion is independent of an unavailable input limit`() {
        for (limit in listOf(null, "0")) {
            val fields = if (limit == null) values - "input_current_max" else values + ("input_current_max" to limit)
            val rows = verified.collect(Access(fields = fields))
            val current = rows.single { it.path == "$battery/input_current_max" }
            val expected = if (limit == null) OemAvailability.FAILED else OemAvailability.NOT_READY
            assertEquals(expected, current.availability)
            val metrics = verified.interpret(rows).associateBy { it.metric }
            assertEquals("1", metrics.getValue("qpnp_aicl_complete").value)
            assertEquals(OemUnit.NONE, metrics.getValue("qpnp_aicl_complete").unit)
            assertFalse("qpnp_aicl_limit" in metrics)
        }
    }

    @Test
    fun `zero can occur without input and undocumented protection codes remain raw`() {
        val noInput = verified.collect(Access(fields = mapOf("chg_protect_status" to "0")))
        val zero = verified.interpret(noInput).single()
        assertEquals("qpnp_protection_reason", zero.metric)
        assertEquals("0", zero.value)
        assertEquals(OemKind.STATE, zero.kind)
        for (code in listOf("8", "23")) {
            val rows = verified.collect(Access(fields = mapOf("chg_protect_status" to code)))
            val raw = rows.single { it.path == "$battery/chg_protect_status" }
            assertEquals(code, raw.value)
            assertEquals(OemAvailability.UNSUPPORTED, raw.availability)
            assertTrue(verified.interpret(rows).isEmpty())
        }
    }

    @Test
    fun `invalid flags and indices do not become measurements`() {
        val fields = values.mapValues { (field, _) ->
            when (field) {
                "input_current_max" -> "-1"
                "system_temp_level" -> "-1"
                "chg_protect_status" -> "unknown"
                else -> "2"
            }
        }
        val rows = verified.collect(Access(fields = fields))
        assertTrue(rows.all { it.availability == OemAvailability.MALFORMED })
        assertTrue(verified.interpret(rows).isEmpty())
    }

    @Test
    fun `configfs project metadata is distinct from session protocol and framework keys`() {
        val root = "/sys/class/oplus_chg"
        val rows = listOf(
            OemRaw("$root/battery/charge_technology", "17"),
            OemRaw("$root/usb/fast_chg_type", "2"),
            OemRaw("$root/common/protocol_type", "3"),
            OemRaw("ChargerTechnology", "99"),
            OemRaw("ChargeFastCharger", "1"),
        )
        val metrics = OplusConfigfsSource.interpret(rows).associateBy { it.metric }
        assertEquals(3, metrics.size)
        assertEquals("17", metrics.getValue("charge_technology").value)
        assertEquals(OemKind.METADATA, metrics.getValue("charge_technology").kind)
        assertEquals("2", metrics.getValue("fast_chg_type").value)
        assertEquals("3", metrics.getValue("protocol_type").value)
        assertTrue(metrics.values.all { it.unit == OemUnit.NONE })
    }
}
