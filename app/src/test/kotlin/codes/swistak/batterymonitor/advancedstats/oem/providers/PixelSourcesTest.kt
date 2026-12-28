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
import codes.swistak.batterymonitor.advancedstats.oem.OemBatteryStatistic
import codes.swistak.batterymonitor.advancedstats.oem.OemClock
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic fixtures based on the referenced kernel getter and Android device-provider formats. */
class PixelSourcesTest {
    private val battery = "/sys/class/power_supply/battery"
    private val gauge = "/sys/class/power_supply/maxfg"
    private val iio = "/sys/bus/iio/devices"
    private val pixel = OemDevice(manufacturer = "Google", model = "Pixel 8 Pro", device = "husky")

    @Test
    fun `battery requires device identity and never reads gauge status or other register error getters`() {
        assertTrue(PixelBatterySource.matches(pixel))
        assertFalse(PixelBatterySource.matches(OemDevice(manufacturer = "Google")))
        assertFalse(
            PixelBatterySource.matches(
                OemDevice(
                    manufacturer = "Other",
                    model = pixel.model,
                ),
            ),
        )
        val access = TestAccess(
            pixel,
                mapOf(
                "$gauge/status" to "Full",
                "$gauge/present" to "1",
                "$gauge/current_now" to "-30000",
                "$gauge/charge_full" to "4500000",
                "$gauge/cycle_count" to "0",
                "$gauge/charge_counter" to "0",
            ),
        )
        val readings = PixelBatterySource.interpret(PixelBatterySource.collect(access))
            .associateBy { it.metric }
        assertTrue(
            access.requested.none {
            it in setOf(
                "$gauge/status",
                "$gauge/present",
                "$gauge/current_now",
                "$gauge/charge_full",
            )
        },
        )
        assertEquals("0", readings.getValue("gauge_cycle_count").value)
        assertEquals(
            OemBatteryStatistic.CYCLE_COUNT,
            readings.getValue("gauge_cycle_count").batteryStatistic,
        )
        assertEquals(OemKind.ESTIMATE, readings.getValue("gauge_charge_counter").kind)
    }

    @Test
    fun `driver defaults and unknown power scaling never become battery measurements`() {
        val access = TestAccess(
            pixel,
                mapOf(
                "$battery/health_index" to "100",
                "$battery/resistance" to "-1",
                "$battery/resistance_avg" to "30500",
                "$battery/charge_deadline" to "0",
                "$battery/charge_limit" to "80",
                "$battery/power_metrics_current" to "-25",
                "$battery/power_metrics_power" to "Not enough data.",
                "$battery/power_metrics_interval" to "60",
            ),
        )
        val raw = PixelBatterySource.collect(access)
        val outcomes = raw.associateBy { it.path }
        assertEquals("-25", outcomes.getValue("$battery/power_metrics_current").value)
        assertEquals(
            OemAvailability.NOT_READY,
            outcomes.getValue("$battery/power_metrics_power").availability,
        )
        assertEquals(
            OemAvailability.NOT_READY,
            outcomes.getValue("$battery/resistance").availability,
        )
        val readings = PixelBatterySource.interpret(raw).associateBy { it.metric }
        assertEquals(
            setOf(
                "resistance_avg",
                "charge_deadline",
                "charge_limit",
                "power_metrics_interval",
            ),
                readings.keys,
        )
        assertEquals(OemUnit.MICRO_OHM, readings.getValue("resistance_avg").unit)
        assertEquals("0", readings.getValue("charge_deadline").value)
        assertEquals(OemScope.CHARGER, readings.getValue("charge_limit").scope)
    }

    @Test
    fun `dates reject the activation placeholder and preserve the timestamp as metadata`() {
        val access = TestAccess(
            pixel,
                mapOf(
                "$battery/manufacturing_date" to "1693526400",
                "$battery/first_usage_date" to "1606780800",
            ),
        )
        val raw = PixelBatteryLifecycleSource.collect(access)
        assertEquals(
            OemAvailability.NOT_READY,
            raw.first { it.path.endsWith("first_usage_date") }.availability,
        )
        val date = PixelBatteryLifecycleSource.interpret(raw).single()
        assertEquals(OemUnit.UNIX_SECONDS, date.unit)
        assertEquals(OemKind.METADATA, date.kind)
        assertEquals("1693526400", date.value)
    }

    @Test
    fun `swelling exposure matches the header and preserves zero and valid partial rows`() {
        val reading = OemRaw(
            "$battery/swelling_data",
                """
            temp/soc  charge(s) discharge(s)
            35/80 0 42
            malformed row
            45/90 8 100
        """.trimIndent(),
        )
        val values = PixelBatterySource.interpret(listOf(reading))
        assertEquals(listOf("0", "42", "8", "100"), values.map { it.value })
        assertTrue(values.all { it.kind == OemKind.COUNTER && it.unit == OemUnit.SECONDS })
        assertTrue(
            PixelBatterySource.interpret(
                listOf(
                    reading.copy(value = reading.value!!.replace("charge(s)", "charge(ms)")),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun `ODPM discovery reads only reviewed leaves of named PMIC instances`() {
        val access = TestAccess(
            pixel,
                mapOf(
                "$iio/iio:device6/name" to "s2mpg15-odpm",
                "$iio/iio:device9/name" to "other-sensor",
                "$iio/iio:device6/energy_value" to "t=450\nCH0(T=100)[VDD_CORE], 0",
                "$iio/iio:device6/measurement_stop" to "buck2(VDD_OLD), 200, 300, 24000\nbuck3(BROKEN), 300, 200, 1",
            ),
                mapOf(
                iio to listOf(
                    "iio:device6",
                    "iio:device9",
                    "../iio:device1",
                    "iio:device10/name",
                ),
            ),
        )
        val raw = PixelOdpmSource.collect(access)
        val energy = raw.first { it.path.endsWith("/energy_value") }
        assertEquals(450L, energy.sourceTimestampMillis)
        assertEquals(OemClock.BOOT, energy.sourceClock)
        assertTrue(access.requested.none { it.startsWith("$iio/iio:device9/") && !it.endsWith("/name") })
        assertTrue(access.requested.none { "/lpf_" in it || "/../" in it })
        assertEquals(2, raw.count { it.availability == OemAvailability.EXCLUDED })
        val values = PixelOdpmSource.interpret(raw).associateBy { it.metric }
        assertEquals("0", values.getValue("rail_energy").value)
        assertEquals(350L, values.getValue("rail_energy").counterEpochMillis)
        assertEquals(100L, values.getValue("rail_energy").durationMillis)
        assertEquals(OemClock.BOOT, values.getValue("rail_energy").sourceClock)
        assertEquals("24000", values.getValue("stopped_rail_energy").value)
    }

    @Test
    fun `ODPM rejects malformed snapshots and invalid windows and keeps rail identity per instance`() {
        val a = "$iio/iio:device3"
        val b = "$iio/iio:device7"
        val raw = listOf(
            OemRaw("$a/name", "s2mpg10-odpm"),
            OemRaw("$b/name", "s2mpg11-odpm"),
            OemRaw(
                "$a/energy_value",
                    """
                t=450
                CH0(T=150)[VDD], 550
                CH1(T=0)[VDD_BAD_WINDOW], 100
                CH2(T=451)[VDD_BEFORE_BOOT], 100
                CH3(T=350)[VDD_DUPLICATE], 100
                CH3(T=350)[VDD_ALIAS], 100
            """.trimIndent(),
            ),
            OemRaw("$b/energy_value", "t=460\nCH0(T=100)[VDD], 600"),
        )
        val values = PixelOdpmSource.interpret(raw)
        assertEquals(listOf("$a/energy_value", "$b/energy_value"), values.map { it.path })
        assertEquals(listOf(300L, 360L), values.map { it.counterEpochMillis })
        assertTrue(values.all { it.unit == OemUnit.MICROJOULES })
        assertTrue(
            PixelOdpmSource.interpret(
                listOf(
                    raw.first(),
                    OemRaw("$a/energy_value", "unsupported-v2\nCH0(T=100)[VDD], 1"),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun `ODPM does not combine a previous energy window with a reset channel epoch`() {
        val meter = "$iio/iio:device6"
        val energy = OemRaw("$meter/energy_value", "t=450\nCH0(T=100)[VDD_CORE], 100")
        val start = OemRaw("$meter/measurement_start", "CH0[VDD_CORE], 350")
        val rows = listOf(OemRaw("$meter/name", "s2mpg15-odpm"), energy)
        assertTrue(PixelOdpmSource.interpret(rows + start).any { it.metric == "rail_energy" })
        val reset = PixelOdpmSource.interpret(rows + start.copy(value = "CH0[VDD_CORE], 430"))
        assertTrue(reset.none { it.metric == "rail_energy" })
        assertEquals(430L, reset.single().counterEpochMillis)
        assertEquals("t=450\nCH0(T=100)[VDD_CORE], 100", energy.value)
    }

    @Test
    fun `residency uses acquisition specific units and never invents sample time`() {
        val wifi = OemRaw(
            "/sys/wifi/power_stats",
                """
            WIFI
            AWAKE:
                count: 0x4
                duration_usec: 0x3e8
                last_entry_timestamp_usec: 0
                future_counter: 91
            UNKNOWN:
                duration_usec: 555
            ASLEEP:
                count: 12
            WIFI-PCIE
            L0:
                count: 42
                duration_usec: 11
        """.trimIndent(),
        )
        val ufs = OemRaw("/sys/bus/platform/devices/13200000.ufs/ufs_stats/hibern8_exit_cnt", "0")
        val aoc = OemRaw(
            "/sys/devices/platform/17000000.aoc/control/a32_wfi",
            "Counter: 2\nCumulative time: 49152\n",
        )
        val gpu =
            OemRaw("/sys/devices/platform/1f000000.mali/time_in_state", "150000 0\n250000 123\nnew")
        val measurements = PixelResidencySource.interpret(listOf(wifi, ufs, aoc, gpu))
        assertEquals(
            "1000",
            measurements.single { it.channel == "WIFI/AWAKE" && it.metric == "residency" }.value,
        )
        assertEquals(
            OemUnit.MILLISECONDS,
            measurements.single { it.channel == "AoC/a32_wfi" && it.metric == "residency" }.unit,
        )
        assertEquals(
            "2",
            measurements.single { it.channel == "AoC/a32_wfi" && it.metric == "residency" }.value,
        )
        assertEquals("0", measurements.single { it.metric == "exit_count" }.value)
        assertEquals("123", measurements.single { it.channel == "GPU/250000" }.value)
        assertTrue(measurements.none { it.value == "555" })
        assertNull(measurements.first().sourceTimestampMillis)
    }

    private class TestAccess(
        override val device: OemDevice,
        private val values: Map<String, String>,
        private val names: Map<String, List<String>> = emptyMap(),
    ) : OemReadAccess {
        override val manualBatteryEntries = values.keys.map { it.substringAfterLast('/') }.toSet()

        val requested = mutableListOf<String>()
        override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> = paths.map {
            requested += it
            val value =
                values[it]?.let { text -> if (multiline) text else text.lineSequence().first() }
            OemRaw(
                it,
                value,
                if (value == null) OemAvailability.MISSING else OemAvailability.SUCCESS,
            )
        }

        override fun entries(path: String) = names[path].orEmpty()
    }
}
