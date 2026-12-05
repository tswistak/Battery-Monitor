/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.diagnostics

import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemClock
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReading
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class OemDiagnosticProjectionTest {
    private val format = DiagnosticsFormat(2, false, Locale.US)

    @Test
    fun `Samsung equivalent discharge cycles use the localized label and Shizuku source name`() {
        val source = "dumpsys battery / mSavedBatteryUsage"
        val reading = reading(
            "samsung.battery_service",
            source,
            metric("equivalent_discharge_cycles", source, "133.84", OemUnit.COUNT, OemScope.PACK)
        ).copy(backend = AdvancedBatterySnapshot.ACCESS_SHIZUKU, uid = 2000)
        val row =
            interpretedOemDiagnosticGroups(listOf(snapshot(reading)), format).single().rows.single()

        assertEquals(R.string.diag_field_equivalent_discharge_cycles, row.label)
        assertEquals("Shizuku", diagnosticSourceName(row.accessMethod))
        assertEquals("133.84", row.value)
    }

    @Test
    fun `interpreted readings keep provider and channel identity and raw keeps denied backends`() {
        val source = "/sys/class/oem/fuel_gauge/current"
        val app = reading(
            "provider.first",
            source,
            metric("current_now", source, "-3000", OemUnit.UA),
            metric("cell_current", source, "-1000", OemUnit.UA, OemScope.CELL, "0"),
            metric("cell_current", source, "0", OemUnit.UA, OemScope.CELL, "1")
        ).copy(backend = "App UID", uid = 10213)
        val refused = reading("provider.first", source).copy(
            backend = "Shizuku",
            uid = 2000,
            raw = OemRaw(source, availability = OemAvailability.INACCESSIBLE),
            latestAvailability = OemAvailability.INACCESSIBLE
        )
        val sameLeaf = reading(
            "provider.other",
            "/sys/class/other/fuel_gauge/current",
            metric("current_now", "/sys/class/other/fuel_gauge/current", "-2000", OemUnit.UA)
        )
        val snapshots = listOf(snapshot(app), snapshot(refused, sameLeaf))
        val cache = DiagnosticsProjectionCache()
        val battery = cache.groups(snapshots, format, 1)
            .single { it.title == R.string.diag_section_oem_battery }.rows
        assertEquals(4, battery.distinctBy { it.rawKey }.size)
        assertEquals(
            setOf("-6\u00A0mA", "-4\u00A0mA", "-1\u00A0mA", "0\u00A0mA"),
            battery.map { it.value }.toSet()
        )
        assertEquals(setOf("0", "1"), battery.mapNotNull { it.oem?.channel }.toSet())
        val raw = cache.groups(snapshots, format, 3)
            .single { it.title == R.string.diag_section_oem_raw }.rows
        assertEquals(3, raw.distinctBy { it.rawKey }.size)
        assertEquals(
            setOf(app.raw.path, refused.raw.path, sameLeaf.raw.path), raw.map { it.source }.toSet()
        )
        assertEquals("inaccessible", raw.single { it.accessMethod == "Shizuku" }.oem?.status)
        assertTrue(raw.single { it.accessMethod == "Shizuku" }.checkFailed)
    }

    @Test
    fun `component counters stay in Raw with their units and retained logs keep both clocks`() {
        val source = "/sys/bus/iio/devices/iio:device12/energy_value"
        val component = reading(
            "provider.meter",
            source,
            metric("energy", source, "123", OemUnit.MICROJOULES, OemScope.RAIL, "rail0")
        )
        val chargerPath = "logcat / battery_tag"
        val old = reading(
            "provider.log",
            chargerPath,
            metric("input_current", chargerPath, "0", OemUnit.MA, OemScope.INPUT_PORT).copy(
                sourceTimestampMillis = 99L, sourceClock = OemClock.BOOT
            )
        ).copy(
            retained = true,
            latestAvailability = OemAvailability.NOT_READY,
            attempt = BatteryMeasurementTime(4_000L, 400L)
        )
        val snapshots = listOf(snapshot(component, old))
        val cache = DiagnosticsProjectionCache()
        val battery = cache.groups(snapshots, format, 1)
        assertFalse(battery.any { it.title == R.string.diag_section_oem_battery })
        val charging = cache.groups(snapshots, format, 2)
            .single { it.title == R.string.diag_section_oem_charging }.rows.single()
        assertEquals("0\u00A0mA", charging.value)
        assertEquals(1000L, charging.observedAtMillis)
        assertEquals(4000L, charging.checkedAtMillis)
        assertEquals(99L, charging.oem?.sourceTimestampMillis)
        assertEquals("boot", charging.oem?.sourceClock)
        assertEquals("not_ready", charging.oem?.status)
        assertTrue(charging.retained)
        val raw = cache.groups(snapshots, format, 3)
            .single { it.title == R.string.diag_section_oem_raw }.rows
        assertEquals(
            "energy [rail0] = 123 µJ", raw.single { it.source == source }.oem?.normalizedValue
        )
    }

    @Test
    fun `report includes all normalized groups in either order and keeps numeric identifiers opt in`() {
        val source = "/sys/class/oem/charger/input"
        val identifier = "/sys/class/oem/gauge/serial"
        val identifierMetric = "/sys/class/oem/gauge/serial_segment"
        val snapshots = listOf(
            snapshot(
                reading(
                    "provider.charger",
                    source,
                    metric("input_current", source, "0", OemUnit.MA, OemScope.CHARGER)
                ), reading(
                    "provider.gauge",
                    identifier,
                    metric("serial_number", identifier, "90811", OemUnit.NONE)
                ).copy(
                    raw = OemRaw(
                        identifier, "90811", sensitivity = OemSensitivity.IDENTIFIER
                    )
                ), reading(
                    "provider.gauge",
                    identifierMetric,
                    metric("serial_segment", identifierMetric, "65209", OemUnit.NONE).copy(
                        sensitivity = OemSensitivity.IDENTIFIER
                    )
                )
            ).apply {
                sysfsLabels.addAll(listOf("bms/type", "bms/voltage_ocv", "usb/type", "usb/online"))
                sysfsValues.addAll(listOf("BMS", "4050000", "USB", "1"))
            })
        val cache = DiagnosticsProjectionCache()
        val groups = listOf(3, 1, 2).flatMap { cache.groups(snapshots, format, it) }
        for (ordered in listOf(groups, groups.reversed())) {
            val summary = diagnosticReport(ordered, Int::toString, includeRaw = false)
            assertTrue(summary.contains("usb/online: ${R.string.diag_supply_fixed}"))
            assertTrue(summary.contains("bms/voltage_ocv: 4.050\u00A0V"))
            assertTrue(summary.contains("source=$source"))
            assertTrue(summary.contains("normalized=0"))
            assertFalse(summary.contains("90811"))
            assertFalse(summary.contains("65209"))
            assertFalse(summary.contains(identifier))
            assertFalse(summary.contains("raw="))
            val full = diagnosticReport(ordered, Int::toString, includeRaw = true)
            assertTrue(full.contains("90811"))
            assertTrue(full.contains("source=$identifier"))
        }
    }

    @Test
    fun `unknown-unit and raw-classified fields stay in Raw`() {
        val source = "/sys/class/oem/charger/private_record"
        val snapshots = listOf(
            snapshot(
                reading(
                    "provider.charger",
                    source,
                    metric("firmware_value", source, "123", OemUnit.UNKNOWN, OemScope.CHARGER),
                    metric("private_value", source, "456", OemUnit.COUNT, OemScope.CHARGER).copy(
                        sensitivity = OemSensitivity.RAW
                    )
                ).copy(raw = OemRaw(source, "123 456"))
            )
        )
        val cache = DiagnosticsProjectionCache()
        val charging = cache.groups(snapshots, format, 2)
        assertFalse(charging.any { it.title == R.string.diag_section_oem_charging })
        val raw =
            cache.groups(snapshots, format, 3).single { it.title == R.string.diag_section_oem_raw }
        assertEquals("123 456", raw.rows.single().rawValue)
    }

    @Test
    fun `interpreted labels preserve original names and paths in the source data`() {
        val resistancePath = "/sys/class/power_supply/battery/esr"
        val devicePath = "dumpsys battery / OEM_BatteryMode"
        val snapshots = listOf(
            snapshot(
                reading(
                    "vendor.gauge",
                    resistancePath,
                    metric("battery_esr", resistancePath, "12000", OemUnit.MICRO_OHM)
                ), reading(
                    "vendor.framework",
                    devicePath,
                    metric("OEM_BatteryMode", devicePath, "Long_Life", OemUnit.NONE)
                )
            )
        )
        val rows = interpretedOemDiagnosticGroups(
            snapshots,
            format
        ).single().rows.associateBy { it.source }
        val resistance = rows.getValue(resistancePath)
        val device = rows.getValue(devicePath)

        assertEquals(R.string.diag_oem_field_battery_esr, resistance.label)
        assertEquals(0, device.label)
        assertEquals("OEM_BatteryMode", device.titleOverride)
        assertEquals("Long_Life", device.value)
        assertFalse(device.isRaw)
        val raw = rawOemDiagnosticGroups(snapshots).single().rows.single { it.source == devicePath }
        assertTrue(raw.rawKey.endsWith(devicePath))
    }

    private fun snapshot(vararg readings: OemReading) =
        AdvancedBatterySnapshot().apply { oemReadings = readings.toList() }

    private fun reading(
        provider: String, path: String, vararg measurements: OemMeasurement
    ): OemReading {
        val time = BatteryMeasurementTime(1000L, 100L)
        return OemReading(
            provider,
            "fixture-1",
            OemRaw(path, "raw", time = time),
            measurements.toList(),
            "Root",
            0,
            attempt = time
        )
    }

    private fun metric(
        name: String,
        path: String,
        value: String,
        unit: OemUnit,
        scope: OemScope = OemScope.BATTERY,
        channel: String? = null
    ) = OemMeasurement(name, path, value, unit, scope = scope, channel = channel)
}
