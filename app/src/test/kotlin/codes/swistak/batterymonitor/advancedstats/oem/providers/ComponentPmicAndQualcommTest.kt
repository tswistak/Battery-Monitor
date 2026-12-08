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
import codes.swistak.batterymonitor.advancedstats.oem.OemClock
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemReadTransport
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComponentPmicAndQualcommTest {
    // Test values are synthetic. Text layouts follow the source show handlers.
    @Test
    fun `PAC1934 uses the IIO identity and preserves per instance energy and source clock`() {
        val iio = "/sys/bus/iio/devices"
        val first = "$iio/iio:device12"
        val second = "$iio/iio:device34"
        val unrelated = "$iio/iio:device56"
        val access = Fixture(
            entries = mapOf(iio to listOf("iio:device12", "iio:device34", "iio:device56")),
            files = mapOf(
                "$first/name" to "microchip,pac1934",
                "$second/name" to "microchip,pac1934",
                "$unrelated/name" to "s2mpg15-odpm",
                "$first/sampling_rate" to "1024",
                "$first/enabled_rails" to "vdd_cpu:apss\nvdd_gpu:gfx",
                "$first/energy_value" to "1234\nvdd_cpu, 0\nvdd_gpu, 8000000\nbroken line",
                "$second/energy_value" to "1256\nvdd_cpu, 422",
            ),
        )
        val snapshot = ComponentPac1934Provider.collect(access)
        val readings = ComponentPac1934Provider.interpret(snapshot)
        val cpus = readings.filter { it.channel == "vdd_cpu" && it.metric == "rail_energy" }

        assertEquals(listOf("0", "422"), cpus.map { it.value })
        assertEquals(listOf("$first/energy_value", "$second/energy_value"), cpus.map { it.path })
        assertEquals(listOf(1234L, 1256L), cpus.map { it.sourceTimestampMillis })
        assertTrue(cpus.all { it.unit == OemUnit.MICROJOULES && it.sourceClock == OemClock.BOOT })
        assertEquals("1024", readings.single { it.metric == "sample_rate" }.value)
        assertEquals(
            "apss",
            readings.single { it.metric == "rail_subsystem" && it.channel == "vdd_cpu" }.value,
        )
        assertTrue(access.reads.contains("$first/energy_value" to true))
        assertFalse(access.reads.any { it.first == "$unrelated/energy_value" })
    }

    @Test
    fun `PAC1934 rejects duplicate rail labels and unrelated ODPM header`() {
        val path = "/sys/bus/iio/devices/iio:device12/energy_value"
        val broken = listOf(
            "1234\nvdd_cpu, 42\nvdd_cpu, 71",
            "t=1234\nCH0(T=100)[vdd_cpu], 21",
            "1234\nvdd_cpu, -22",
        )
        for (text in broken) {
            assertTrue(ComponentPac1934Provider.interpret(listOf(OemRaw(path, text))).isEmpty())
        }
    }

    @Test
    fun `EPM collects thermal only when the bound driver owns the DT phandle`() {
        val powercap = "/sys/class/powercap/epm"
        val driver = "/sys/bus/platform/drivers/qti-epm-hw"
        val thermal = "/sys/class/thermal"
        val dtZones = "/sys/firmware/devicetree/base/thermal-zones"
        val access = Fixture(
            entries = mapOf(
                powercap to listOf("epm:0", "other:1"),
                driver to listOf("aabb000.qcom,epm-device"),
                thermal to listOf("thermal_zone2", "thermal_zone29", "thermal_zone30"),
            ),
                files = mapOf(
                "$powercap/epm:0/name" to "apc0",
                "$thermal/thermal_zone2/type" to "battery",
                "$thermal/thermal_zone29/type" to "pmic-die",
                "$thermal/thermal_zone30/type" to "bad-phandles",
                "$thermal/thermal_zone29/temp" to "-4000",
            ),
                binary = mapOf(
                "$driver/aabb000.qcom,epm-device/of_node/phandle" to "00000009",
                "$dtZones/battery/thermal-sensors" to "0000000800000000",
                "$dtZones/pmic-die/thermal-sensors" to "0000000900000002",
                "$dtZones/bad-phandles/thermal-sensors" to "00000009000000020000000800000000",
            ),
        )
        val raw = ComponentQtiEpmProvider.collect(access)
        val reading =
            ComponentQtiEpmProvider.interpret(raw).single { it.metric == "pmic_die_temperature" }

        assertEquals("-4", reading.value)
        assertEquals(OemUnit.CELSIUS, reading.unit)
        assertEquals("pmic-die", reading.channel)
        assertEquals(
            OemAvailability.EXCLUDED,
            raw.single { it.path.endsWith("power_uw") }.availability,
        )
        assertFalse(access.reads.any { it.first.endsWith("power_uw") })
        assertFalse(
            access.reads.any {
            it.first.endsWith("thermal_zone2/temp") || it.first.endsWith(
                "thermal_zone30/temp",
            )
        },
        )
    }

    @Test
    fun `Samsung meter discovery reads safe controls and leaves hazardous getters unqueried`() {
        val pmic = "/sys/class/pmic"
        val old = "$pmic/s2mps22_adc"
        val display = "$pmic/s2dos05-powermeter@2-0060"
        val buck = "$pmic/s2mps25-regulator-powermeter@s"
        val access = Fixture(
            entries = mapOf(
                pmic to listOf(
                    "s2mps22_adc",
                    "s2dos05-powermeter@2-0060",
                    "s2mps25-regulator-powermeter@s",
                    "unknown-powermeter@1",
                ),
            ),
                files = mapOf(
                "$old/adc_reg_0" to "0x04",
                "$old/adc_mode" to "CURRENT MODE (1)",
                "$display/adc_sync_mode" to "ASYNC_MODE (2)",
                "$buck/adc_en" to "ADC enable(0x01)",
            ),
        )
        val raw = ComponentSamsungPmicProvider.collect(access)
        val exclusionPaths =
            raw.filter { it.availability == OemAvailability.EXCLUDED }.map { it.path }.toSet()
        val metric =
            ComponentSamsungPmicProvider.interpret(raw).single { it.metric == "adc_regulator_id" }

        assertEquals("CH0", metric.channel)
        assertEquals("0x04", metric.value)
        assertTrue(
            exclusionPaths.containsAll(
                listOf(
                    "$old/power_val_all",
                    "$old/current_val_all",
                    "$old/adc_en",
                    "$display/adc_validity",
                    "$display/adc_val_all",
                    "$buck/power_val_all",
                    "$buck/adc_val_7",
                ),
            ),
        )
        assertFalse(access.reads.any { it.first in exclusionPaths || it.first.contains("unknown-powermeter") })
    }

    @Test
    fun `component transport blocks unsafe getters but allows documented controls and batches DT properties`() {
        val safePaths = listOf(
            "/sys/class/pmic/s2mps22_adc/adc_mode",
            "/sys/class/pmic/s2mps25-regulator-powermeter@s/adc_en",
        )
        val excludedPaths = listOf(
            "/sys/class/pmic/s2mps22_adc/adc_en",
            "/sys/class/pmic/s2dos05-powermeter@2-0060/adc_mode",
            "/sys/class/pmic/s2mps25-regulator-powermeter@s/power_val_all",
            "/sys/class/powercap/epm/epm:0/power_uw",
        )
        val deviceTreePaths = listOf(
            "/sys/firmware/devicetree/base/thermal-zones/die1/thermal-sensors",
            "/sys/firmware/devicetree/base/thermal-zones/die2/thermal-sensors",
        )
        val commands = mutableListOf<String>()
        val transport = OemReadTransport(
            executor = object : CommandExecutor {
            override fun run(command: String): String {
                commands += command
                val files = if ("od -An" in command) deviceTreePaths else safePaths
                return files.joinToString("") { path ->
                    "\n__BATTERY_MONITOR_OEM_FILE__$path\nSUCCESS\n 00 01 02 03\n"
                }
            }
        },
            device = OemDevice(),
            now = { BatteryMeasurementTime(1_000L) },
        )

        val results = transport.files(safePaths + excludedPaths).associateBy { it.path }
        val binary =
            transport.binaries(deviceTreePaths + excludedPaths.last()).associateBy { it.path }

        assertTrue(safePaths.all { results.getValue(it).availability == OemAvailability.SUCCESS })
        assertTrue(excludedPaths.all { results.getValue(it).availability == OemAvailability.EXCLUDED })
        assertTrue(deviceTreePaths.all { binary.getValue(it).value == "00010203" })
        assertEquals(OemAvailability.EXCLUDED, binary.getValue(excludedPaths.last()).availability)
        assertEquals(2, commands.size)
        assertTrue(safePaths.all { it in commands[0] } && deviceTreePaths.all { it in commands[1] })
        assertFalse(commands.any { command -> excludedPaths.any { it in command } })
    }

    @Test
    fun `Redbull decodes master hexadecimal ticks and the system accumulated duration independently`() {
        val master = "/sys/power/rpmh_stats/master_stats"
        val system = "/sys/power/system_sleep/stats"
        val access = Fixture(
            files = mapOf(
                master to """APSS
                |  Version:0x1
                |  Sleep Count:0x0
                |  Sleep Last Entered At:0x4b00
                |  Sleep Accumulated Duration:0x9600
                |
                |UNKNOWN
                |  Sleep Count:0xff
                |MPSS
                |  Sleep Count:broken
                |  Sleep Accumulated Duration:0x0
            """.trimMargin(),
                    system to """RPM Mode:aosd
                |  count:25
                |time in last mode(msec):9000
                |time since last mode(sec):80
                |actual last sleep(msec):70000
            """.trimMargin(),
            ),
        )
        val readings = ComponentRpmhProvider.interpret(ComponentRpmhProvider.collect(access))
        val durations =
            readings.filter { it.metric == "sleep_duration" }.associate { it.channel to it.value }

        assertTrue(
            ComponentRpmhProvider.matches(
                OemDevice(
                    manufacturer = "Google",
                    device = "redfin",
                ),
            ),
        )
        assertFalse(
            ComponentRpmhProvider.matches(
                OemDevice(
                    manufacturer = "Google",
                    device = "lynx",
                ),
            ),
        )
        assertEquals(mapOf("APSS" to "2", "MPSS" to "0", "aosd" to "70000"), durations)
        assertEquals("1", readings.single { it.metric == "sleep_last_entered" }.value)
        assertEquals(
            "0",
            readings.single { it.channel == "APSS" && it.metric == "sleep_count" }.value,
        )
        assertTrue(readings.none { it.channel == "UNKNOWN" })
    }

    @Test
    fun `Qualcomm debugfs uses documented counters and never reads reset or arbitrary leaves`() {
        val soc = "/sys/kernel/debug/qcom_sleep_stats"
        val cpu = "/sys/kernel/debug/qcom_cpuss_sleep_stats"
        val access = Fixture(
            entries = mapOf(
                soc to listOf("aosd", "ddr_stats", "refresh"),
                cpu to listOf("stats", "reset", "pcpu1"),
            ),
                files = mapOf(
                "$soc/aosd" to "Count = 0\nLast Entered At = 10\nLast Exited At = 34\nAccumulated Duration = 123",
                "$soc/ddr_stats" to
                    "LPM 1:\tName:0xab\tcount:2\tDuration (ticks):58 (~5%)\n" +
                        "Freq 451Mhz:\tCP IDX:1\tDuration (ticks):172 (~95%)",
                "$cpu/stats" to "pcpu1: C1_count: 21\npcpu2: C2_residency: 0\nD4_count: 7\nother: D1_count: 9",
            ),
        )
        val raw = ComponentQcomSleepProvider.collect(access)
        val readings = ComponentQcomSleepProvider.interpret(raw)

        assertEquals(
            setOf("$soc/aosd" to true, "$soc/ddr_stats" to true, "$cpu/stats" to true),
            access.reads.toSet(),
        )
        assertEquals(OemUnit.COUNT, readings.single { it.metric == "C1_count" }.unit)
        assertEquals(OemUnit.UNKNOWN, readings.single { it.metric == "C2_residency" }.unit)
        assertEquals(
            listOf("58", "172"),
            readings.filter { it.metric == "ddr_residency" }.map { it.value },
        )
        assertEquals("L3", readings.single { it.metric == "D4_count" }.channel)
        assertTrue(readings.none { it.metric == "D1_count" })
    }

    private class Fixture(
        private val entries: Map<String, List<String>> = emptyMap(),
        private val files: Map<String, String> = emptyMap(),
        private val binary: Map<String, String> = emptyMap(),
    ) : OemReadAccess {
        override val device = OemDevice()
        val reads = mutableListOf<Pair<String, Boolean>>()

        override fun entries(path: String) = entries[path].orEmpty()
        override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> = paths.map {
            reads += it to multiline
            files[it]?.let { value -> OemRaw(it, value) } ?: OemRaw(
                it,
                availability = OemAvailability.MISSING,
            )
        }

        override fun binary(path: String): OemRaw = binary[path]?.let { OemRaw(path, it) } ?: OemRaw(
                path,
            availability = OemAvailability.MISSING,
            )
    }
}
