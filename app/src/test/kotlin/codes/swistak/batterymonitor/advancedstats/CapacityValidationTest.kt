/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.advancedstats

import android.app.Application
import android.os.BatteryManager
import codes.swistak.batterymonitor.advancedstats.oem.DiagnosticProbe
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemReadTransport
import codes.swistak.batterymonitor.advancedstats.oem.OemTelemetry
import codes.swistak.batterymonitor.advancedstats.oem.ServiceDiagnosticsSource
import codes.swistak.batterymonitor.advancedstats.oem.commandRows
import codes.swistak.batterymonitor.advancedstats.oem.providers.OnePlusQpnpSource
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.diagnostics.SystemPowerProfileSnapshot
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.monitoring.projectPrivilegedBatteryReading
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsFormat
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsProjectionCache
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsTab
import codes.swistak.batterymonitor.ui.diagnostics.capacityHealth
import codes.swistak.batterymonitor.ui.diagnostics.diagnosticReport
import codes.swistak.batterymonitor.ui.diagnostics.inconsistentCapacities
import codes.swistak.batterymonitor.ui.diagnostics.mergedDiagnosticGroups
import codes.swistak.batterymonitor.ui.diagnostics.mergedRawDiagnosticGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CapacityValidationTest {
    private val onePlus2 = OemDevice(brand = "OnePlus", model = "ONE A2003")
    private val gauge = mapOf(
        "bms/capacity" to "74\n",
        "bms/charge_full" to "18772000\n",
        "bms/charge_full_design" to "3292000\n",
        "bms/charge_now" to "0\n",
        "bms/cycle_count" to "0\n",
        "bms/current_now" to "-302274\n",
        "bms/voltage_now" to "4081397\n",
        "bms/temp" to "277\n",
    )

    private fun project(files: Map<String, String>, counter: Int? = null) = AdvancedBatterySnapshot().apply {
        accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
        if (counter != null) AdvancedBatteryStatsCollector.collectBatteryManagerReadings(
            this,
            getIntProperty = { if (it == BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) counter else Int.MIN_VALUE },
            getLongProperty = { Long.MIN_VALUE },
        )
        sysfsLabels.addAll(files.keys)
        sysfsValues.addAll(files.values)
        val access = OemReadTransport(null, onePlus2, { BatteryMeasurementTime(1000L) })
        OemTelemetry.collect(this, access, listOf(OnePlusQpnpSource.LEGACY))
        AdvancedBatteryStatsCollector.projectCollectedFields(this, emptyMap())
    }

    @Test
    fun onePlus2RejectsOnlyInconsistentInputsAndKeepsEvidenceAcrossTransport() {
        val snapshot = AdvancedBatterySnapshot.fromBundle(project(gauge).toBundle())
        assertNull(snapshot.fullChargeUah)
        assertNull(capacityHealth(snapshot))
        assertEquals(3_292_000L, snapshot.designChargeUah)
        assertEquals(0L, snapshot.cycleCount)
        assertEquals(gauge, snapshot.sysfsLabels.zip(snapshot.sysfsValues).toMap())
        val reading = projectPrivilegedBatteryReading(snapshot)
        assertNull(reading.remainingChargeUah)
        assertEquals(74, reading.percent)
        assertEquals(-302274L, reading.currentNowUa)
        assertEquals(4081, reading.voltageMillivolts)
        assertEquals(277, reading.temperatureTenthsC)

        val groups = mergedDiagnosticGroups(listOf(snapshot), 1)
        assertTrue(groups.any(::inconsistentCapacities))
        val raw = mergedRawDiagnosticGroups(listOf(snapshot))
        val rows = raw.flatMap { it.rows }.associateBy { it.rawKey }
        for (key in listOf("bms/charge_full", "bms/charge_now")) {
            assertTrue(rows.getValue(key).validationMessage != 0)
        }
        val report = diagnosticReport(groups + raw, Int::toString, true)
        assertTrue("18772000" in report && "3292000" in report)
        assertTrue("validation=" in report)
        assertFalse("570." in report)
    }

    @Test
    fun counterAndChargeNowAreIndependentAndOnlySameSupplyCanContradictZero() {
        val platform = project(gauge, counter = 2_500_000)
        assertEquals(2_500_000L, projectPrivilegedBatteryReading(platform).remainingChargeUah)
        assertTrue(platform.fieldSources.getValue("charge_counter").startsWith("BatteryManager /"))
        val empty = project(gauge + ("bms/capacity" to "0"), counter = 0)
        assertEquals(0L, projectPrivilegedBatteryReading(empty).remainingChargeUah)
        val unrelated = project(gauge - "bms/capacity" + ("battery/capacity" to "74"))
        for (snapshot in listOf(empty, unrelated)) {
            val rows = mergedRawDiagnosticGroups(listOf(snapshot)).flatMap { it.rows }
            assertEquals(0, rows.single { it.rawKey == "bms/charge_now" }.validationMessage)
        }
    }

    @Test
    fun validPairBeatsInvalidFirstSupplyAndMinorExcessIsNotClamped() {
        val files = gauge.mapKeys { it.key.replace("bms/", "battery/") } + mapOf(
            "bms/charge_full" to "4050000",
            "bms/charge_full_design" to "4000000",
        )
        val snapshot = project(files)
        assertEquals(4_050_000L, snapshot.fullChargeUah)
        assertEquals(101.25, requireNotNull(capacityHealth(snapshot)), 0.0)
        assertFalse(mergedDiagnosticGroups(listOf(snapshot), 1).any(::inconsistentCapacities))
        assertEquals(files, snapshot.sysfsLabels.zip(snapshot.sysfsValues).toMap())
        val split = project(mapOf("bms/charge_full" to "4050000", "battery/charge_full_design" to "4000000"))
        assertNull(capacityHealth(split))
        assertFalse(mergedDiagnosticGroups(listOf(split), 1).any(::inconsistentCapacities))
        for (invalid in listOf("4000", "4000 mAh", Long.MAX_VALUE.toString(), "9223372036854775808")) {
            val bad = project(gauge + ("bms/charge_full" to invalid))
            assertNull(bad.fullChargeUah)
            assertNull(capacityHealth(bad))
            assertEquals(3_292_000L, bad.designChargeUah)
        }
    }

    @Test
    fun malformedAndOverflowingCapacitiesKeepRawEvidenceAndExplainOnlyTheAffectedField() {
        val pair = mapOf("bms/charge_full" to "3766000", "bms/charge_full_design" to "4500000")
        for (key in pair.keys) {
            fun validation(input: String): Int {
                val snapshot = AdvancedBatterySnapshot.fromBundle(project(pair + (key to input)).toBundle())
                assertNull(capacityHealth(snapshot))
                val groups = mergedRawDiagnosticGroups(listOf(snapshot))
                val rows = groups.flatMap { it.rows }.associateBy { it.rawKey }
                val affected = rows.getValue(key)
                assertEquals(input, affected.rawValue)
                assertEquals("µAh", affected.unit)
                assertTrue(affected.validationMessage != 0)
                assertEquals(0, rows.getValue(pair.keys.single { it != key }).validationMessage)
                val report = diagnosticReport(groups, Int::toString, includeRaw = true)
                assertTrue("raw=$input; unit=µAh; validation=${affected.validationMessage}" in report)
                assertFalse(key in diagnosticReport(groups, Int::toString, includeRaw = false))
                return affected.validationMessage
            }
            val malformed = validation(" 4000 mAh\n")
            val overflow = validation("9223372036854775808\n")
            assertTrue(malformed != overflow)
            for (input in listOf("", "not available", "1.5", "+")) assertEquals(malformed, validation(input))
            for (input in listOf("-9223372036854775809", Long.MAX_VALUE.toString(), "100000001", "-1", "0")) {
                assertEquals(overflow, validation(input))
            }
        }
    }

    @Test
    fun standaloneCapacityBoundsAreInclusiveAndPreserveFormatting() {
        for (key in listOf("battery/charge_full", "battery/charge_full_design")) {
            for (input in listOf(" 1\n", "+100000000")) {
                val groups = mergedRawDiagnosticGroups(listOf(project(mapOf(key to input))))
                val row = groups.flatMap { it.rows }.single { it.rawKey == key }
                assertEquals(input, row.rawValue)
                assertEquals(0, row.validationMessage)
            }
        }
    }

    @Test
    fun onePlus9ProAndRedmi7AKeepLearnedEstimatesAndNominalCapacitySeparate() {
        val fixtures = mapOf(
            4500 to mapOf("Last learned" to 3766, "Min learned" to 3708, "Max learned" to 3790),
            4000 to mapOf("Estimated" to 3923, "Min learned" to 3968, "Max learned" to 3968),
        )
        for ((nominal, readings) in fixtures) {
            val summary = readings.entries.joinToString("\n", postfix = "\n__SUMMARY_END__") {
                "${it.key} battery capacity: ${it.value} mAh"
            }
            val transport = OemReadTransport(
                object : CommandExecutor {
                    override fun run(command: String) = summary.takeIf { command == DiagnosticProbe.ANDROID.command }
                },
                OemDevice(),
                { BatteryMeasurementTime(1000L) },
                probes = setOf(DiagnosticProbe.ANDROID),
            )
            val snapshot = AdvancedBatterySnapshot()
            OemTelemetry.collect(snapshot, transport, listOf(ServiceDiagnosticsSource))
            OemTelemetry.fillBatteryStatistics(snapshot)
            val profile = SystemPowerProfileSnapshot(nominal.toDouble(), emptyList(), emptyList())
            val rows = DiagnosticsProjectionCache().groups(
                listOf(snapshot),
                DiagnosticsFormat(1, false, Locale.US),
                DiagnosticsTab.BATTERY,
                profile,
            ).flatMap { it.rows }
            assertEquals(nominal.toDouble(), rows.single { it.rawKey == "battery.capacity" }.rawValue?.toDouble())
            assertEquals(
                readings.values.sorted(),
                rows.mapNotNull { it.oem?.normalizedValue?.toInt() }.sorted(),
            )
            assertNull(snapshot.fullChargeUah)
            assertNull(capacityHealth(snapshot))
        }
        val missing = DiagnosticProbe.MIUI.commandRows("Can't find service: miui.battery").single()
        assertEquals(OemAvailability.UNSUPPORTED, missing.availability)
        assertTrue(ServiceDiagnosticsSource.interpret(listOf(missing)).isEmpty())
    }
}
