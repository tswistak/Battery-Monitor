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
import codes.swistak.batterymonitor.advancedstats.oem.providers.GoogleBmsCharging
import codes.swistak.batterymonitor.diagnostics.appendOemReadings
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class OemDiagnosticProjectionTest {
    private val format = DiagnosticsFormat(2, false, Locale.US)

    @Test
    fun `Google CSI and policy localize code five separately and retain its raw origin`() {
        val data = snapshot(googleReading("charging_state", "5"), googleReading("charging_policy", "5"))
        val rows = interpretedOemDiagnosticGroups(listOf(data), format).single().rows
        val state = rows.single { it.source.endsWith("/charging_state") }
        val vote = rows.single { it.source.endsWith("/charging_policy") }
        assertTrue(state.label != 0 && vote.label != 0 && state.label != vote.label)
        assertTrue(state.valueLabel != 0 && vote.valueLabel != 0 && state.valueLabel != vote.valueLabel)
        assertEquals("ADAPTIVE", state.oem?.normalizedValue)
        assertEquals("FORCE_FULL", vote.oem?.normalizedValue)
        for (row in listOf(state, vote)) {
            assertEquals("5", row.rawValue)
            assertEquals(row.valueLabel.toString(), formattedDiagnosticValue(row, Int::toString))
        }
        assertEquals(0, chargingRow("google_charging_policy", "ADAPTIVE").valueLabel)
        assertEquals(0, chargingRow("google_charging_state", "FORCE_FULL").valueLabel)
        assertEquals(0, chargingRow("google_charging_policy", "FORCE_FULL", provider = "other").valueLabel)
    }

    @Test
    fun `Google adaptive threshold is distinct from a device cap and relative speed preserves zero`() {
        val adaptive = chargingRow("charge_limit", "80", OemUnit.PERCENT)
        val other = chargingRow("charge_limit", "80", OemUnit.PERCENT, provider = "another.provider")
        assertTrue(adaptive.label != 0 && adaptive.label != other.label)
        assertEquals("80%", adaptive.value)
        assertTrue(chargingRow("charge_stage", "Active").valueLabel != 0)
        val speed = chargingRow("google_charging_speed", "0", OemUnit.PERCENT)
        assertTrue(speed.label != 0)
        assertEquals("0%", formattedDiagnosticValue(speed, Int::toString))
        val inactive = chargingRow("google_charge_to_limit", "0", OemUnit.PERCENT)
        assertTrue(inactive.valueLabel != 0)
        assertEquals("0", inactive.rawValue)
    }

    @Test
    fun `retained policy is kept in Raw without claiming a current override`() {
        val stale = googleReading("charging_policy", "5").copy(
            retained = true,
            latestAvailability = OemAvailability.FAILED,
        )
        val snapshots = listOf(snapshot(stale))
        assertTrue(interpretedOemDiagnosticGroups(snapshots, format).isEmpty())
        val raw = rawOemDiagnosticGroups(snapshots).single().rows.single()
        assertTrue(raw.retained && raw.checkFailed)
        assertEquals("5", raw.rawValue)
    }

    @Test
    fun `charging reports only export approved normalized fields even when Raw is included`() {
        val known = googleReading("charging_state", "5")
        val unknown = reading("pixel.google_battery", "/sys/class/power_supply/battery/charging_policy").copy(
            raw = OemRaw("/sys/class/power_supply/battery/charging_policy", "unrecognized input"),
        )
        val snapshots = listOf(snapshot(known, unknown))
        val raw = rawOemDiagnosticGroups(snapshots)
        assertTrue(raw.single().rows.any { it.rawValue == "unrecognized input" })
        val groups = interpretedOemDiagnosticGroups(snapshots, format) + raw
        val report = diagnosticReport(groups, Int::toString, includeRaw = true)
        assertTrue(report.contains("normalized=ADAPTIVE"))
        assertFalse(report.contains("unrecognized input"))
        assertFalse(report.contains("raw=5"))
    }

    @Test
    fun `driver flags and protection reasons remain distinct from version specific modes`() {
        val qpnp = "oneplus.qpnp_smbcharger"
        val permitted = chargingRow("qpnp_battery_user_allowed", "1", provider = qpnp)
        val hot = chargingRow("qpnp_protection_reason", "5", provider = qpnp)
        assertTrue(permitted.valueLabel != 0 && hot.valueLabel != 0 && permitted.valueLabel != hot.valueLabel)
        assertEquals(0, chargingRow("qpnp_protection_reason", "8", provider = qpnp).valueLabel)
        val samsung = "samsung.battery_protection"
        val mode = chargingRow("samsung_protect_battery_mode", "2", provider = samsung)
        assertTrue(mode.label != 0)
        assertEquals(0, mode.valueLabel)
        assertEquals("2", mode.value)
        val maximum = chargingRow("samsung_maximum_protection_threshold", "90", OemUnit.PERCENT, samsung)
        val default = chargingRow("samsung_protection_threshold", "85", OemUnit.PERCENT, samsung)
        assertTrue(maximum.label != 0 && default.label != 0 && maximum.label != default.label)
    }

    private fun googleReading(field: String, raw: String): OemReading {
        val path = "/sys/class/power_supply/battery/$field"
        val measurement = checkNotNull(GoogleBmsCharging.measurement(path, raw))
        val reading = reading("pixel.google_battery", path, measurement)
        return reading.copy(raw = reading.raw.copy(value = raw))
    }

    private fun chargingRow(
        name: String,
        value: String,
        unit: OemUnit = OemUnit.NONE,
        provider: String = "pixel.google_battery",
    ): DiagnosticRow {
        val path = "/sys/class/power_supply/battery/${name.removePrefix("google_")}"
        val reading = reading(provider, path, metric(name, path, value, unit, OemScope.CHARGER))
        val data = snapshot(reading.copy(raw = reading.raw.copy(value = value)))
        return interpretedOemDiagnosticGroups(listOf(data), format).single().rows.single()
    }

    @Test
    fun `Samsung equivalent discharge cycles use the localized label and Shizuku source name`() {
        val source = "dumpsys battery / mSavedBatteryUsage"
        val reading = reading(
            "samsung.battery_service",
            source,
            metric("equivalent_discharge_cycles", source, "133.84", OemUnit.COUNT, OemScope.PACK),
        ).copy(backend = AdvancedBatterySnapshot.ACCESS_SHIZUKU, uid = 2000)
        val row =
            interpretedOemDiagnosticGroups(listOf(snapshot(reading)), format).single().rows.single()

        assertEquals(R.string.diag_field_equivalent_discharge_cycles, row.label)
        assertEquals("Shizuku", diagnosticSourceName(row.accessMethod))
        assertEquals("133.84", row.value)
    }

    @Test
    fun `interpreted readings keep channel identity and Raw omits denied readings without a value`() {
        val source = "/sys/class/oem/fuel_gauge/current"
        val app = reading(
            "provider.first",
            source,
            metric("current_now", source, "-3000", OemUnit.UA),
            metric("cell_current", source, "-1000", OemUnit.UA, OemScope.CELL, "0"),
            metric("cell_current", source, "0", OemUnit.UA, OemScope.CELL, "1"),
        ).copy(backend = "App UID", uid = 10213)
        val deniedPath = "$source/denied"
        val refused = reading("provider.first", deniedPath).copy(
            backend = "Shizuku",
            uid = 2000,
            raw = OemRaw(deniedPath, availability = OemAvailability.INACCESSIBLE),
            latestAvailability = OemAvailability.INACCESSIBLE,
        )
        val sameLeaf = reading(
            "provider.other",
            "/sys/class/other/fuel_gauge/current",
            metric("current_now", "/sys/class/other/fuel_gauge/current", "-2000", OemUnit.UA),
        )
        val snapshots = listOf(snapshot(app), snapshot(refused, sameLeaf))
        val cache = DiagnosticsProjectionCache()
        val battery = cache.groups(snapshots, format, DiagnosticsTab.BATTERY)
            .single { it.title == R.string.diag_section_oem_battery }.rows
        assertEquals(4, battery.distinctBy { it.rawKey }.size)
        assertEquals(
            setOf("-6\u00A0mA", "-4\u00A0mA", "-1\u00A0mA", "0\u00A0mA"),
            battery.map { it.value }.toSet(),
        )
        assertEquals(setOf("0", "1"), battery.mapNotNull { it.oem?.channel }.toSet())
        val raw = cache.groups(snapshots, format, DiagnosticsTab.RAW)
            .single { it.title == R.string.diag_section_oem_raw }.rows
        assertEquals(2, raw.distinctBy { it.rawKey }.size)
        assertEquals(
            setOf(app.raw.path, sameLeaf.raw.path),
            raw.map { it.source }.toSet(),
        )
        val fullReport =
            buildString { appendOemReadings(listOf(app, refused, sameLeaf), includeRaw = true) }
        assertTrue(fullReport.contains(source))
        assertFalse(fullReport.contains(deniedPath))
    }

    @Test
    fun `Raw preserves retained OEM data when a later attempt is denied`() {
        val source = "/sys/class/oem/fuel_gauge/status"
        val retained = reading("provider.gauge", source).copy(
            raw = OemRaw(source, "Permission denied"),
            latestAvailability = OemAvailability.INACCESSIBLE,
            retained = true,
        )
        val row = rawOemDiagnosticGroups(listOf(snapshot(retained))).single().rows.single()
        assertEquals("Permission denied", row.rawValue)
        assertTrue(row.checkFailed && row.retained)
    }

    @Test
    fun `Raw omits failed Samsung node without a reading and preserves reported zero`() {
        val source = "/sys/class/power_supply/sc27xx-fgu/energy_full_design"
        val failed = reading("samsung.sc27xx_fgu", source).copy(
            raw = OemRaw(source, availability = OemAvailability.FAILED),
            latestAvailability = OemAvailability.FAILED,
        )
        assertTrue(rawOemDiagnosticGroups(listOf(snapshot(failed))).isEmpty())
        val summary = buildString { appendOemReadings(listOf(failed), includeRaw = false) }
        val report = buildString { appendOemReadings(listOf(failed), includeRaw = true) }
        assertTrue(summary.contains("$source: failed"))
        assertFalse(report.contains(source))

        val zero = failed.copy(
            raw = OemRaw(source, "0", availability = OemAvailability.NOT_READY),
            latestAvailability = OemAvailability.NOT_READY,
        )
        val row = rawOemDiagnosticGroups(listOf(snapshot(zero))).single().rows.single()
        assertEquals("0", row.rawValue)
        val zeroReport = buildString { appendOemReadings(listOf(zero), includeRaw = true) }
        assertTrue(zeroReport.contains("$source: not_ready"))
        assertTrue(zeroReport.lineSequence().any { it == "    0" })
    }

    @Test
    fun `decoded OEM data without a raw payload is reported without a blank Raw row`() {
        val source = "/sys/class/oem/fuel_gauge/charge"
        val decoded = reading(
            "provider.gauge",
            source,
            metric("charge_counter", source, "123", OemUnit.UAh),
        ).copy(raw = OemRaw(source, availability = OemAvailability.SUCCESS))

        assertTrue(rawOemDiagnosticGroups(listOf(snapshot(decoded))).isEmpty())
        val report = buildString { appendOemReadings(listOf(decoded), includeRaw = true) }
        assertTrue(report.contains("charge_counter: 123"))
    }

    @Test
    fun `rail energy is attributed in Components and retained logs keep both clocks`() {
        val source = "/sys/bus/iio/devices/iio:device12/energy_value"
        val component = reading(
            "provider.meter",
            source,
            metric("energy", source, "123", OemUnit.MICROJOULES, OemScope.RAIL, "rail0"),
        )
        val chargerPath = "logcat / battery_tag"
        val old = reading(
            "provider.log",
            chargerPath,
            metric("input_current", chargerPath, "0", OemUnit.MA, OemScope.INPUT_PORT).copy(
                sourceTimestampMillis = 99L,
                sourceClock = OemClock.BOOT,
            ),
        ).copy(
            retained = true,
            latestAvailability = OemAvailability.NOT_READY,
            attempt = BatteryMeasurementTime(4_000L, 400L),
        )
        val snapshots = listOf(snapshot(component, old))
        val cache = DiagnosticsProjectionCache()
        val battery = cache.groups(snapshots, format, DiagnosticsTab.BATTERY)
        assertFalse(battery.any { it.title == R.string.diag_section_oem_battery })
        val rail = cache.groups(snapshots, format, DiagnosticsTab.COMPONENTS)
            .single { it.title == R.string.diag_components_oem }.rows.single()
        assertEquals("123\u00A0µJ", rail.value)
        assertEquals("provider.meter", rail.oem?.provider)
        assertEquals("rail0", rail.oem?.channel)
        assertEquals(source, rail.source)
        val charging = cache.groups(snapshots, format, DiagnosticsTab.CHARGING)
            .single { it.title == R.string.diag_section_oem_charging }.rows.single()
        assertEquals("0\u00A0mA", charging.value)
        assertEquals(1000L, charging.observedAtMillis)
        assertEquals(4000L, charging.checkedAtMillis)
        assertEquals(99L, charging.oem?.sourceTimestampMillis)
        assertEquals("boot", charging.oem?.sourceClock)
        assertEquals("not_ready", charging.oem?.status)
        assertTrue(charging.retained)
        val raw = cache.groups(snapshots, format, DiagnosticsTab.RAW)
            .single { it.title == R.string.diag_section_oem_raw }.rows
        assertEquals(
            "energy [rail0] = 123 µJ",
            raw.single { it.source == source }.oem?.normalizedValue,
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
                    metric("input_current", source, "0", OemUnit.MA, OemScope.CHARGER),
                ),
                reading(
                    "provider.gauge",
                    identifier,
                    metric("serial_number", identifier, "90811", OemUnit.NONE),
                ).copy(
                    raw = OemRaw(
                        identifier,
                        "90811",
                        sensitivity = OemSensitivity.IDENTIFIER,
                    ),
                ),
                reading(
                    "provider.gauge",
                    identifierMetric,
                    metric("serial_segment", identifierMetric, "65209", OemUnit.NONE).copy(
                        sensitivity = OemSensitivity.IDENTIFIER,
                    ),
                ),
            ).apply {
                sysfsLabels.addAll(listOf("bms/type", "bms/voltage_ocv", "usb/type", "usb/online"))
                sysfsValues.addAll(listOf("BMS", "4050000", "USB", "1"))
            },
        )
        val cache = DiagnosticsProjectionCache()
        val groups = listOf(
            DiagnosticsTab.RAW,
            DiagnosticsTab.BATTERY,
            DiagnosticsTab.CHARGING,
        ).flatMap { cache.groups(snapshots, format, it) }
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
                        sensitivity = OemSensitivity.RAW,
                    ),
                ).copy(raw = OemRaw(source, "123 456")),
            ),
        )
        val cache = DiagnosticsProjectionCache()
        val charging = cache.groups(snapshots, format, DiagnosticsTab.CHARGING)
        assertFalse(charging.any { it.title == R.string.diag_section_oem_charging })
        val raw = cache.groups(snapshots, format, DiagnosticsTab.RAW)
            .single { it.title == R.string.diag_section_oem_raw }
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
                    metric("battery_esr", resistancePath, "12000", OemUnit.MICRO_OHM),
                ),
                reading(
                    "vendor.framework",
                    devicePath,
                    metric("OEM_BatteryMode", devicePath, "Long_Life", OemUnit.NONE),
                ),
            ),
        )
        val rows = interpretedOemDiagnosticGroups(
            snapshots,
            format,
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

    private fun reading(provider: String, path: String, vararg measurements: OemMeasurement): OemReading {
        val time = BatteryMeasurementTime(1000L, 100L)
        return OemReading(
            provider,
            "fixture-1",
            OemRaw(path, "raw", time = time),
            measurements.toList(),
            "Root",
            0,
            attempt = time,
        )
    }

    private fun metric(
        name: String,
        path: String,
        value: String,
        unit: OemUnit,
        scope: OemScope = OemScope.BATTERY,
        channel: String? = null,
    ) = OemMeasurement(name, path, value, unit, scope = scope, channel = channel)
}
