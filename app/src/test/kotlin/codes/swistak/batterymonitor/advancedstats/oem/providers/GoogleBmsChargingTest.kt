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
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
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
class GoogleBmsChargingTest {
    private val battery = "/sys/class/power_supply/battery"
    private val pixel = OemDevice(brand = "Google", model = "Pixel", board = "gs201")
    private val commands = mutableListOf<String>()
    private val sample = mapOf(
        "charging_policy" to "4",
        "charging_state" to "5",
        "charging_speed" to "0",
        "charge_to_limit" to "0",
        "charge_limit" to "80",
        "charge_stage" to "Active",
        "charge_deadline" to "120",
    )

    private fun collect(
        values: Map<String, String> = sample,
        manual: Boolean = true,
        device: OemDevice = pixel,
        markers: String = "charge_details\nttf_stats",
        denied: Boolean = false,
    ) = AdvancedBatteryStatsCollector.collect(
        object : CommandExecutor {
            override fun run(command: String): String? {
                commands += command
                return when {
                    command == "ls /sys/class/power_supply 2>/dev/null" -> "battery"

                    command == "ls $battery 2>/dev/null" ->
                        values.keys.joinToString("\n") + "\n$markers\ntime_to_full_now"

                    command.startsWith("for node in") -> values.entries.filter { "'$battery/${it.key}'" in command }
                        .joinToString("") { (name, value) ->
                            val reply = if (denied) "INACCESSIBLE" else "SUCCESS\n$value"
                            listOf("", "__BATTERY_MONITOR_OEM_FILE__$battery/$name", reply, "").joinToString("\n")
                        }

                    else -> null
                }
            }
        },
        "root",
        0,
        null,
        false,
        now = { BatteryMeasurementTime(1000, 100) },
        device = device,
        explicitRefresh = manual,
    ).oemReadings.filter { it.provider == PixelBatterySource.id && it.raw.path.substringAfterLast('/') in sample }

    @Test
    fun onlyMatchedManualObservationsReadTheNewNodesInAnExistingBatch() {
        val rows = collect()
        assertEquals(7, rows.size)
        val observations = commands.filter { "'$battery/charging_policy'" in it }
        assertEquals(1, observations.size)
        assertTrue(sample.keys.all { "'$battery/$it'" in observations.single() })
        assertTrue(rows.all { it.raw.time == BatteryMeasurementTime(1000, 100) && it.uid == 0 })
        val batchCount = commands.count { it.startsWith("for node in") }
        commands.clear()
        collect(markers = "")
        assertEquals(batchCount, commands.count { it.startsWith("for node in") })
        collect(device = OemDevice(brand = "other", model = "Pixel"))
        assertFalse(commands.any { "$battery/charging_policy" in it })
        commands.clear()
        collect(manual = false)
        assertFalse(
            commands.any {
                "$battery/charging_state" in it || "/time_to_full_now" in it ||
                    "/charge_deadline" in it
            },
        )
    }

    @Test
    fun csiFiveAndPolicyFiveAreDistinctAndNeitherIsAConfiguredTarget() {
        for ((code, vote) in listOf(
            "2" to "ADAPTIVE_AON",
            "4" to "LONG_LIFE",
            "5" to "FORCE_FULL",
            "4" to "LONG_LIFE",
        )) {
            val metrics = collect(sample + ("charging_policy" to code)).flatMap {
                it.measurements
            }.associateBy { it.metric }
            assertEquals(vote, metrics.getValue("google_charging_policy").value)
            assertEquals("ADAPTIVE", metrics.getValue("google_charging_state").value)
            assertEquals("0", metrics.getValue("google_charge_to_limit").value)
            assertEquals("Active", metrics.getValue("charge_stage").value)
            assertEquals("80", metrics.getValue("charge_limit").value)
            assertTrue(metrics.values.none { it.batteryStatistic != null })
            assertEquals(OemKind.STATE, metrics.getValue("google_charging_policy").kind)
        }
        assertTrue(
            collect(denied = true).all {
                it.latestAvailability == OemAvailability.INACCESSIBLE &&
                    it.measurements.isEmpty()
            },
        )
    }

    @Test
    fun allDriverCodesAreIndependentAndUnknownNumbersStayLocal() {
        val states = listOf("NORMAL", "COLD", "HOT", "LONG_LIFE", "ADAPTIVE")
        val votes = listOf("DEFAULT", "ADAPTIVE_AON", "ADAPTIVE_AC", "LONG_LIFE", "FORCE_FULL")
        for ((metric, expected) in mapOf("charging_policy" to votes, "charging_state" to states)) {
            for ((index, name) in expected.withIndex()) {
                assertEquals(name, GoogleBmsCharging.measurement("$battery/$metric", (index + 1).toString())?.value)
            }
            for (value in listOf("-1", "0", "7", "4294967301", "malformed")) {
                val row = collect(sample + (metric to value)).single { it.raw.path == "$battery/$metric" }
                assertEquals(value, row.raw.value?.trim())
                assertFalse(row.latestAvailability == OemAvailability.SUCCESS)
                assertTrue(row.measurements.isEmpty())
            }
        }
        val missing = collect(sample - "charging_policy")
        assertTrue(missing.none { it.raw.path.endsWith("/charging_policy") })
        assertTrue(missing.flatMap { it.measurements }.none { it.value == "FORCE_FULL" })
    }

    @Test
    fun relativeSpeedRejectsMissingAndOutOfRangeValuesButKeepsZero() {
        for ((value, availability) in mapOf(
            "-1" to OemAvailability.NOT_READY,
            "0" to OemAvailability.SUCCESS,
            "100" to OemAvailability.SUCCESS,
            "101" to OemAvailability.MALFORMED,
            "bad" to OemAvailability.MALFORMED,
        )) {
            val row = collect(sample + ("charging_speed" to value)).single { it.raw.path.endsWith("/charging_speed") }
            assertEquals(availability, row.latestAvailability)
            if (availability == OemAvailability.SUCCESS) {
                assertEquals(OemUnit.PERCENT, row.measurements.single().unit)
                assertEquals(value, row.measurements.single().value)
            } else assertTrue(row.measurements.isEmpty())
        }
    }
}
