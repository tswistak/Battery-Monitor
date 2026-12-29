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
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ChargerDiagnosticsTest {
    private fun dump(flag: String) = AdvancedBatteryStatsCollector.collect(
        object : CommandExecutor {
            override fun run(command: String): String? = if (command == "dumpsys battery") {
                """
                Current OPLUS Battery Service state:
                  ChargeFastCharger: $flag
                Current Battery Service state:
                  AC powered: true
                  status: 2
                  Max charging current: 0
                  Max charging voltage: 0
                """.trimIndent()
            } else null
        },
        AdvancedBatterySnapshot.ACCESS_ROOT,
        0,
        null,
        false,
        now = { BatteryMeasurementTime(100, 100) },
    )

    private fun broadcast(vararg extras: Pair<String, String>) = AdvancedBatterySnapshot().apply {
        accessMethod = "Android"
        val fields = mapOf(*extras)
        for ((key, value) in fields) {
            serviceLabels.add(key)
            serviceValues.add(value)
            // The wall clock went backwards since the privileged dump.
            sourceReadTimes["ACTION_BATTERY_CHANGED / $key"] = BatteryMeasurementTime(90, 200)
        }
        AdvancedBatteryStatsCollector.projectBatteryIntentFields(this, fields)
    }

    private fun rows(vararg sources: AdvancedBatterySnapshot) =
        mergedDiagnosticGroups(sources.toList(), 1, locale = Locale.US).flatMap { it.rows }.associateBy { it.rawKey }

    @Test
    fun `OnePlus inactive fast charging flag differs from an unavailable reading and never excludes other methods`() {
        val inactive = dump("false")
        val assessment = rows(inactive).getValue("fast_charging")
        assertEquals("false", assessment.rawValue)
        assertEquals("dumpsys battery / ChargeFastCharger", assessment.source)
        assertEquals(100L, assessment.observedElapsedMillis)
        assertTrue(assessment.valueLabel != 0)
        assertFalse(assessment.valueLabel in setOf(R.string.diag_no, R.string.yes))
        val raw = rawDiagnosticGroups(inactive).first().rows.single { it.rawKey == "ChargeFastCharger" }
        assertEquals("false", raw.rawValue)
        val groups = normalizedDiagnosticGroups(inactive, 1) + rawDiagnosticGroups(inactive)
        assertTrue(diagnosticReport(groups, Int::toString, true).contains("ChargeFastCharger: false"))
        assertFalse(diagnosticReport(groups, Int::toString, false).contains("ChargeFastCharger:"))

        for (invalid in listOf("1", "unknown", "")) {
            val unknown = rows(dump(invalid)).getValue("fast_charging")
            assertNull(formattedDiagnosticValue(unknown) { it.toString() })
        }
    }

    @Test
    fun `positive signal requires contemporaneous charging and power even with negative battery current`() {
        val active = dump("true").apply { currentNowUa = -339062 }
        assertEquals(R.string.yes, rows(active).getValue("fast_charging").valueLabel)
        val laterReports = listOf(
            broadcast("status" to "2", "plugged" to "0"),
            broadcast("status" to "3", "plugged" to "1"),
            broadcast("status" to "4", "plugged" to "1"),
            broadcast("status" to "5", "plugged" to "2"),
            broadcast("status" to "2", "plugged" to "1", "android.os.extra.CHARGING_STATUS" to "3"),
        )
        for (later in laterReports) {
            assertNull(rows(active, later).getValue("fast_charging").rawValue)
            assertNull(rows(later, active).getValue("fast_charging").rawValue)
        }
        for (status in BatteryInfo.STATUS_UNKNOWN..BatteryInfo.STATUS_FULLY_CHARGED) {
            if (status == BatteryInfo.STATUS_CHARGING) continue
            val stopped = broadcast("ChargeFastCharger" to "true", "status" to "$status", "plugged" to "1")
            assertNull(rows(stopped).getValue("fast_charging").rawValue)
            val raw = rawDiagnosticGroups(stopped).first().rows.single { it.rawKey == "ChargeFastCharger" }
            assertEquals("true", raw.rawValue)
        }
        active.sourceReadTimes["dumpsys battery / ChargeFastCharger"] = BatteryMeasurementTime(99, 99)
        assertNull(rows(active).getValue("fast_charging").rawValue)
    }

    @Test
    fun `failed refresh keeps the raw flag without claiming fast charging`() {
        val latest = AdvancedBatterySnapshot().apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            recordCheck("dumpsys battery", emptyList(), BatteryMeasurementTime(200, 200), failed = true)
        }.retainFailedReadingsFrom(dump("true"))
        assertNull(rows(latest).getValue("fast_charging").rawValue)
        val retained = rawDiagnosticGroups(latest).first().rows.single { it.rawKey == "ChargeFastCharger" }
        assertEquals("true", retained.rawValue)
        assertTrue(retained.retained)
    }

    @Test
    fun `zero maxima remain available in raw diagnostics without becoming zero current or voltage`() {
        val zero = broadcast("max_charging_current" to "0", "max_charging_voltage" to "0")
        for (snapshot in listOf(zero, dump("true"))) {
            val interpreted = rows(snapshot)
            for (key in listOf("max_charging_current", "max_charging_voltage")) {
                val row = interpreted.getValue(key)
                assertEquals("0", row.rawValue)
                assertNull(formattedDiagnosticValue(row) { it.toString() })
                val raw = rawDiagnosticGroups(snapshot).first().rows.single { it.source == row.source }
                assertEquals("0", raw.rawValue)
            }
        }
        val sysfs = AdvancedBatterySnapshot().apply {
            sysfsLabels.addAll(listOf("usb/type", "usb/current_max", "usb/voltage_max"))
            sysfsValues.addAll(listOf("USB", "0", "0"))
        }
        val limits = deviceDiagnosticGroups(listOf(sysfs), charging = true).single().rows
        assertEquals(2, limits.size)
        assertTrue(limits.all { it.value == null && it.rawValue == "0" })
    }

    @Test
    fun `high Android maxima stay unscaled and cannot substitute for measured battery power`() {
        for ((current, voltage) in listOf("7844000" to "10000000", "8106000" to "10000000")) {
            val snapshot = broadcast(
                "max_charging_current" to current,
                "max_charging_voltage" to voltage,
                "voltage" to "4246",
            )
            val withoutCurrent = rows(snapshot)
            assertEquals(current, withoutCurrent.getValue("max_charging_current").rawValue)
            assertEquals(voltage, withoutCurrent.getValue("max_charging_voltage").rawValue)
            assertNull(withoutCurrent.getValue("battery_power").value)
            assertNull(withoutCurrent.getValue("fast_charging").rawValue)
            snapshot.currentNowUa = 6939843
            val measured = rows(snapshot)
            assertEquals("29.47\u00A0W", measured.getValue("battery_power").value)
            assertEquals("${current.toInt() / 1000}\u00A0mA", measured.getValue("max_charging_current").value)
            assertEquals("10.00\u00A0V", measured.getValue("max_charging_voltage").value)
            val newer = dump("true").apply {
                sourceReadTimes["dumpsys battery / Max charging current"] = BatteryMeasurementTime(300, 300)
            }
            assertNull(rows(snapshot, newer).getValue("max_charging_current").value)
        }
    }
}
