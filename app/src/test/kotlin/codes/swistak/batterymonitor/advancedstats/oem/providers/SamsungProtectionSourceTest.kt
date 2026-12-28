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

import android.app.Application
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemReadTransport
import codes.swistak.batterymonitor.advancedstats.oem.OemTelemetry
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SamsungProtectionSourceTest {
    private val measured = BatteryMeasurementTime(1000, 100)
    private val device = OemDevice(brand = "Samsung", soc = "SM8550")

    @Test
    fun manualDiagnosticsReuseTheExistingDumpAndKeepDefaultAndMaximumDistinct() {
        var dumps = 0
        val executor = object : CommandExecutor {
            override fun run(command: String): String? {
                if (command != "dumpsys battery") return null
                dumps++
                return """
                    Current Battery Service state:
                      mProtectBatteryMode: 1
                      mMaximumProtectionThreshold = 90
                      mProtectionThreshold: 85
                      mFullCapacityEnable=true
                      mProtectBatteryModeDate: 123
                      batteryMiscEvent: 16777216
                """.trimIndent()
            }
        }
        val snapshot = AdvancedBatteryStatsCollector.collect(
            executor,
            "root",
            0,
            null,
            false,
            now = { measured },
            device = device,
            explicitRefresh = true,
        )
        val rows = snapshot.oemReadings.filter { it.provider == "samsung.battery_protection" }
        assertEquals(1, dumps)
        assertTrue(snapshot.serviceLabels.none { "ProtectionThreshold" in it || "mProtectBattery" in it })
        assertTrue(snapshot.serviceValues.none { it == "123" })
        assertEquals(4, rows.size)
        assertTrue(rows.all { it.raw.time == measured && it.uid == 0 })
        val metrics = rows.flatMap { it.measurements }.associateBy { it.metric }
        assertEquals("1", metrics.getValue("samsung_protect_battery_mode").value)
        assertEquals("90", metrics.getValue("samsung_maximum_protection_threshold").value)
        assertEquals("85", metrics.getValue("samsung_protection_threshold").value)
        assertEquals("true", metrics.getValue("samsung_full_capacity_enable").value)
        assertTrue(metrics.values.none { it.kind == OemKind.LIMIT })
    }

    @Test
    fun onlyExactKeysWithOneConsistentValueCanSupplyFrameworkMetadata() {
        val fields = SamsungProtectionSource.dumpFields(
            """
                Current Battery Service state:
                mProtectBatteryMode=2
                mProtectBatteryMode: 2
                mProtectionThresholdDate: 123
                mFullCapacityEnable: false
                mFullCapacityEnable: true
                mMaximumProtectionThreshold: 80 other text
                batteryMiscEvent: 16777216
            """.trimIndent(),
        )
        assertEquals(setOf("mProtectBatteryMode", "mFullCapacityEnable", "mMaximumProtectionThreshold"), fields.keys)
        assertTrue(SamsungProtectionSource.dumpFields("mProtectBatteryMode: 1").isEmpty())
        val access = OemReadTransport(null, device, { measured }, fields, measured)
        val rows = SamsungProtectionSource.collect(access)
        assertEquals(2, rows.count { it.availability == OemAvailability.MALFORMED })
        val mode = SamsungProtectionSource.interpret(rows).single()
        assertEquals("2", mode.value)
        assertEquals(OemKind.METADATA, mode.kind)
    }

    @Test
    fun offWithSavedThresholdHasNoLimitAndComparisonsUseOnlyMatchingSettings() {
        val dump = mapOf(
            "mProtectBatteryMode" to "0",
            "mMaximumProtectionThreshold" to "85",
            "mProtectionThreshold" to "75",
            "mFullCapacityEnable" to "false",
        )
        val snapshot = AdvancedBatterySnapshot()
        val access = OemReadTransport(null, device, { measured }, dump, measured)
        OemTelemetry.collect(snapshot, access, listOf(SamsungProtectionSource))
        val readings = snapshot.oemReadings
        assertEquals(4, readings.size)
        assertTrue(readings.flatMap { it.measurements }.none { it.kind == OemKind.LIMIT })
        val keys = mutableListOf<String>()
        val compared = readings.map { reading ->
            SamsungProtectionSource.compareSettings(reading) { key ->
                keys += key
                if (key == "protect_battery") "1" else "90"
            }
        }
        assertEquals(listOf("battery_protection_threshold", "protect_battery"), keys.sorted())
        assertEquals(readings.map { it.raw }, compared.map { it.raw })
        assertEquals(2, compared.count { it !in readings })
        for (row in readings) {
            assertEquals(row, SamsungProtectionSource.compareSettings(row) { null })
            assertEquals(row, SamsungProtectionSource.compareSettings(row) { row.raw.value })
            val retained = row.copy(retained = true)
            assertEquals(retained, SamsungProtectionSource.compareSettings(retained) { error("Stale row") })
        }
    }

    @Test
    fun aSamsungModelOrSocCannotVerifyTheEventBitLayout() {
        val source = SamsungSm8550Source()
        for (candidate in listOf(device, OemDevice(brand = "Samsung", model = "SM-X200"))) {
            assertFalse(source.matches(candidate))
            val access = DriverAccess(candidate, emptyMap())
            assertTrue(source.collect(access).isEmpty())
            assertTrue(access.requested.isEmpty())
        }
        val raw = OemRaw("/sys/class/power_supply/battery/batt_misc_event", "16777216")
        assertTrue(source.interpret(listOf(raw)).isEmpty())
    }

    @Test
    fun verifiedDriverPreservesAllEventBitsAndSeparatesSleepThresholdFromRechargeFlag() {
        val source = SamsungSm8550Source { it == device }
        val access = DriverAccess(
            device,
            mapOf("batt_full_capacity" to "85", "batt_soc_rechg" to "1", "batt_misc_event" to "16777220"),
        )
        val rows = source.collect(access)
        assertEquals(3, access.requested.size)
        assertTrue(access.requested.all { it.startsWith("/sys/class/power_supply/battery/") })
        assertEquals("16777220", rows.single { it.path.endsWith("/batt_misc_event") }.value)
        val parsed = source.interpret(rows).associateBy { it.metric }
        assertEquals("85", parsed.getValue("samsung_full_capacity_threshold").value)
        assertEquals(OemUnit.NONE, parsed.getValue("samsung_soc_recharge").unit)
        assertEquals("true", parsed.getValue("samsung_full_capacity_event").value)
        assertTrue(source.interpret(listOf(OemRaw("dumpsys battery / batteryMiscEvent", "16777216"))).isEmpty())
    }

    @Test
    fun unrelatedBitsAndNonDecimalMasksCannotEstablishTheLimitEvent() {
        val source = SamsungSm8550Source { it == device }
        val values = mapOf("batt_full_capacity" to "100", "batt_soc_rechg" to "85", "batt_misc_event" to "4")
        val rows = source.collect(DriverAccess(device, values))
        val metrics = source.interpret(rows)
        assertTrue(metrics.none { it.kind == OemKind.LIMIT })
        assertEquals("false", metrics.single { it.metric == "samsung_full_capacity_event" }.value)
        assertEquals(OemAvailability.MALFORMED, rows.single { it.path.endsWith("batt_soc_rechg") }.availability)
        val invalid = source.collect(DriverAccess(device, mapOf("batt_misc_event" to "0x01000000")))
        assertTrue(source.interpret(invalid).isEmpty())
    }

    private class DriverAccess(override val device: OemDevice, val values: Map<String, String>) : OemReadAccess {
        val requested = mutableListOf<String>()

        override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> = paths.map {
            requested += it
            OemRaw(it, values[it.substringAfterLast('/')])
        }

        override fun entries(path: String): List<String> = error("Unexpected directory probe")
    }
}
