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
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungMediaTekAndOemLogTest {
    @Test
    fun `Samsung sec counters and charger fields preserve zero and avoid unsafe siblings`() {
        val source = SamsungBatterySource
        val access = FixtureAccess(
            device = OemDevice(brand = "samsung"),
            dt = mapOf(
                "battery,usb_thermal_source" to "00000002",
                "battery,usb_temp_table_adc" to "0000000300000005",
                "battery,usb_temp_table_data" to "0000000300000005",
                "battery,chg_thermal_source" to "00000000",
            ),
            files = mapOf(
                "cisd_data_d_json" to "must not be read",
                "cisd_wc_data" to "2 0x11:3 0x12:0",
                "cisd_power_data" to "2 15:3",
                "cisd_wire_count" to "0",
                "fg_asoc" to "-1",
                "usb_temp" to "-55",
                "chg_temp" to "22",
                "batt_current_ua_now" to "-40283",
            ),
        )
        assertTrue(source.matches(access.device))
        val raw = source.collect(access)
        val readings = source.interpret(raw)
        assertFalse(
            access.requested.any {
                it.substringAfterLast('/') in setOf(
                    "cisd_data_d_json",
                    "batt_current_ua_avg",
                    "chg_temp",
                )
            },
        )
        assertEquals(
            OemAvailability.MALFORMED,
            raw.first { it.path.endsWith("/cisd_power_data") }.availability,
        )
        assertEquals(
            OemAvailability.NOT_READY,
            raw.first { it.path.endsWith("/fg_asoc") }.availability,
        )
        assertEquals(
            listOf("0x11" to "3", "0x12" to "0"),
            readings.filter { it.metric == "wireless_pad_class_count" }
                .map { it.channel to it.value },
        )
        assertEquals("0", readings.first { it.metric == "samsung_cisd_wire_count" }.value)
        assertEquals("-5.5", readings.first { it.metric == "usb_temp" }.value)
        assertEquals("-40283", readings.first { it.metric == "samsung_gauge_current" }.value)
    }

    @Test
    fun `Samsung framework keeps physical pack indexes for partial arrays and estimates discharge cycles`() {
        val access = FixtureAccess(
            dump = mapOf(
                "mSavedBatteryAsoc" to "[94, , 85]",
                "mSavedBatteryBsoh" to "0",
                "mSavedBatteryUsage" to "[0, 1575, -1]",
                "battery FirstUseDate" to "[20240230, 20240229]",
            ),
        )
        val source = SamsungFrameworkSource
        val values = source.interpret(source.collect(access))
        assertEquals(
            listOf("0" to "94", "2" to "85"),
            values.filter { it.metric == "samsung_saved_asoc" }.map { it.channel to it.value },
        )
        assertTrue(values.none { it.metric == "samsung_saved_bsoh" })
        assertEquals(
            listOf("0" to "0", "1" to "15.75"),
            values.filter { it.metric == "equivalent_discharge_cycles" }
                .map { it.channel to it.value },
        )
        assertEquals("2024-02-29", values.single { it.metric == "first_use_date" }.value)
        assertTrue(access.requested.isEmpty())
    }

    @Test
    fun `Unisoc standard-looking energy fields represent charge and boot zero is unavailable`() {
        val source = SamsungSc27xxSource
        val access = FixtureAccess(
            device = OemDevice(brand = "samsung", device = "gta8wifi"),
            files = mapOf(
                "energy_full_design" to "7040000",
                "energy_now" to "-582",
                "voltage_boot" to "0",
                "current_avg" to "-415000",
            ),
        )
        assertTrue(source.matches(access.device))
        assertFalse(SamsungBatterySource.matches(access.device))
        assertFalse(source.matches(OemDevice(brand = "samsung", hardware = "qcom")))
        val raw = source.collect(access)
        val values = source.interpret(raw).associateBy { it.metric }
        assertEquals(
            OemAvailability.NOT_READY,
            raw.first { it.path.endsWith("/voltage_boot") }.availability,
        )
        assertEquals(OemBatteryStatistic.DESIGN_CHARGE, values["design_charge"]?.batteryStatistic)
        assertEquals(OemUnit.UAh, values["design_charge"]?.unit)
        assertEquals("-582", values["sc27xx_coulomb_accumulator"]?.value)
        assertEquals("-415000", values["sc27xx_average_current"]?.value)
    }

    @Test
    fun `vivo preserves zero enums without inventing a power unit`() {
        val source = VivoBatterySource
        val access = FixtureAccess(
            device = OemDevice(brand = "iQOO"),
            extras = mapOf(
                "charging_speed" to "0",
                "adapter_power" to "120",
                "wls_otg_status" to "-1",
                "irrelevant" to "92",
            ),
        )
        assertTrue(source.matches(access.device))
        val raw = source.collect(access)
        assertEquals(
            setOf("charging_speed", "adapter_power", "wls_otg_status"),
            raw.map { it.path.substringAfterLast(" / ") }.toSet(),
        )
        assertEquals("0", source.interpret(raw).single().value)
        assertEquals(OemUnit.NONE, source.interpret(raw).single().unit)
        assertEquals(
            OemAvailability.NOT_READY,
            raw.single { it.path.endsWith("wls_otg_status") }.availability,
        )
    }

    @Test
    fun `MT6375 gauge avoids reconfiguring hardware and keeps SOC aliases raw`() {
        val source = MediaTekMt6375Source
        val access = FixtureAccess(
            device = OemDevice(brand = "Nothing", device = "Tetris"),
            files = mapOf(
                "current_now" to "-92",
                "coulomb_get" to "2",
                "ptim_resist_get" to "0",
                "energy_now" to "5670",
            ),
        )
        assertTrue(source.matches(access.device))
        assertFalse(source.matches(OemDevice(brand = "Nothing", soc = "mt6878")))
        val raw = source.collect(access)
        val values = source.interpret(raw).associateBy { it.metric }
        assertEquals(setOf("ptim_current", "mt6375_coulomb_accumulator"), values.keys)
        assertEquals("-9200", values["ptim_current"]?.value)
        assertEquals("200", values["mt6375_coulomb_accumulator"]?.value)
        assertEquals(
            OemAvailability.NOT_READY,
            raw.first { it.path.endsWith("/ptim_resist_get") }.availability,
        )
        assertFalse(
            access.requested.any {
                it.substringAfterLast('/') in setOf(
                    "bat_vol_get",
                    "battery_current_get",
                    "average_current_get",
                    "ptim_battery_voltage_get",
                )
            },
        )
    }

    @Test
    fun `MT6878 SWPM reads passive bandwidth and model but never extended shared counters`() {
        val source = MediaTekMt6878SwpmSource
        val access = FixtureAccess(
            files = mapOf(
                "dram_bw" to "DRAM BW(0) R/W=0/5\nDRAM BW(1) R/W=21/0\n",
                "core_static" to
                    "echo <val> > /proc/swpm/core_static_replace\ndefault: 83, replaced 120 (valid:0~999)\n",
            ),
        )
        val raw = source.collect(access)
        assertEquals(listOf("/proc/swpm/dram_bw", "/proc/swpm/core_static"), access.requested)
        assertEquals(OemAvailability.SUCCESS, raw.first().availability)
        val model = source.interpret(raw).single()
        assertEquals("120", model.value)
        assertEquals(OemUnit.MA, model.unit)
        assertEquals(OemKind.MODEL, model.kind)
    }

    @Test
    fun `MT6895 SWPM validates readiness and rail schema before interpreting estimates`() {
        val source = MediaTekMt6895SwpmSource
        val access = FixtureAccess(
            device = OemDevice(brand = "Redmi", device = "rubens"),
            files = mapOf(
                "enable" to "SWPM status = 0x1",
                "dump_power" to "VPROC3/VPROC2/VPROC1/VGPU/VCORE/VDRAM = 0/1/2/3/4/5 uA",
            ),
        )
        assertTrue(source.matches(access.device))
        assertFalse(source.matches(OemDevice(brand = "Redmi", device = "duchamp")))
        val readings = source.interpret(source.collect(access))
        assertEquals("0", readings.first().value)
        assertTrue(readings.all { it.kind == OemKind.ESTIMATE && it.unit == OemUnit.UA })
        val unused = FixtureAccess(files = mapOf("enable" to "SWPM status = 0x0"))
        assertTrue(source.collect(unused).all { it.availability == OemAvailability.NOT_READY })
        assertEquals(listOf("/proc/swpm/enable"), unused.requested)
        val incompatible = FixtureAccess(
            files = mapOf(
                "enable" to "SWPM status = 0x1",
                "dump_power" to "VGPU/VCORE = 0/0 uA",
            ),
        )
        assertEquals(OemAvailability.MALFORMED, source.collect(incompatible).last().availability)
    }

    @Test
    fun `Xiaomi accepts the verbose fixture shape and keeps unknown capacity raw`() {
        // Synthetic epoch timestamp and added ignored field around the upstream xiaomi_sample format.
        val log =
            "1700000000.845 7019 7019 V DeviceStatisticsService: chargerType=2 batteryLevel=95 totalBatteryCapacity=4007300 unrelated=hidden"
        val access = FixtureAccess(log = OemRaw("logcat", log), nowMillis = 1700000001000)
        val source = XiaomiBatteryLogSource
        val raw = source.collect(access)
        assertEquals(listOf("DeviceStatisticsService"), access.requestedTags)
        assertEquals(3, raw.size)
        assertTrue(raw.all { it.sourceTimestampMillis == 1700000000845L })
        assertEquals(
            setOf("log_charger_type", "log_state_of_charge"),
            source.interpret(raw).map { it.metric }.toSet(),
        )
        assertTrue(
            source.collect(
                FixtureAccess(
                    log = OemRaw("logcat", log),
                    nowMillis = 1700000400000,
                ),
            ).all {
                it.availability == OemAvailability.STALE
            },
        )
        val noYear = "06-19 11:03:12.845" + log.substringAfter("1700000000.845")
        val undated = source.collect(FixtureAccess(log = OemRaw("logcat", noYear)))
        assertTrue(undated.all { it.availability == OemAvailability.STALE && it.sourceTimestampMillis == null })
        assertTrue(source.interpret(undated).isEmpty())
    }

    @Test
    fun `Motorola battery uevent preserves signed values and rejects unrelated log and fields`() {
        // Reduced synthetic uevent based on the upstream moto_sample. DEVPATH itself contains a comma.
        val log = """
            1700000000.500 10 12 D UnrelatedTag: do not copy this record
            1700000000.845 10 12 D BatteryService: uevent={POWER_SUPPLY_TYPE=Battery, POWER_SUPPLY_NAME=battery, DEVPATH=/qcom,pmic_glink/, POWER_SUPPLY_CHARGE_COUNTER=0, POWER_SUPPLY_CURRENT_NOW=-40283, POWER_SUPPLY_TEMP=280, POWER_SUPPLY_POWER_NOW=25747397, POWER_SUPPLY_TIME_TO_FULL_NOW=-1}
            1700000000.999 10 12 D BatteryService: uevent={POWER_SUPPLY_TYPE=USB, POWER_SUPPLY_NAME=usb, POWER_SUPPLY_CURRENT_NOW=123}
        """.trimIndent()
        val source = MotorolaBatteryLogSource
        val raw =
            source.collect(FixtureAccess(log = OemRaw("logcat", log), nowMillis = 1700000001000))
        assertTrue(raw.none { it.path.contains("DEVPATH") || it.value == "123" })
        assertTrue(raw.all { it.sourceTimestampMillis == 1700000000845L })
        val values = source.interpret(raw).associate { it.metric to it.value }
        assertEquals(
            mapOf(
                "log_remaining_charge" to "0",
                "log_battery_current" to "-40283",
                "log_battery_temperature" to "28.0",
            ),
            values,
        )
    }

    @Test
    fun `OPlus charging log validates seconds against its clock and preserves native current as raw`() {
        val log = """
            1700000000.845 10 12 D charge_time: type=cdp/dcp,soc=47,ui_soc=48,current=-969,ttf=5079(01:24:39),ui_ttf=5079(01:24:04),newDebug=hidden
            1700000000.999 10 12 D charge_time: force write 5079s(01:24:39) to ttf, rc=12
        """.trimIndent()
        val source = OplusChargeTimeLogSource
        val raw =
            source.collect(FixtureAccess(log = OemRaw("logcat", log), nowMillis = 1700000001000))
        assertTrue(raw.any { it.path.endsWith("/ current") && it.value == "-969" })
        val values = source.interpret(raw).associateBy { it.metric }
        assertEquals("5079", values["log_ttf"]?.value)
        assertEquals(OemUnit.SECONDS, values["log_ttf"]?.unit)
        assertTrue("log_ui_ttf" !in values && "log_current" !in values)
        val denied = source.collect(
            FixtureAccess(
                log = OemRaw(
                    "logcat",
                    "transport returned an unrelated line",
                    OemAvailability.FAILED,
                ),
            ),
        )
        assertEquals(OemAvailability.FAILED, denied.single().availability)
        assertEquals(null, denied.single().value)
    }

    private class FixtureAccess(
        override val device: OemDevice = OemDevice(),
        private val files: Map<String, String> = emptyMap(),
        private val dt: Map<String, String> = emptyMap(),
        private val dump: Map<String, String> = emptyMap(),
        private val extras: Map<String, String> = emptyMap(),
        private val log: OemRaw = OemRaw("logcat"),
        override val nowMillis: Long = 1700000001000,
    ) : OemReadAccess {
        val requested = mutableListOf<String>()
        val requestedTags = mutableListOf<String>()

        override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> = paths.map { path ->
            requested += path
            files[path.substringAfterLast('/')]?.let { OemRaw(path, it) } ?: OemRaw(
                path,
                availability = OemAvailability.MISSING,
            )
        }

        override fun entries(path: String) =
            if (path == "/sys/firmware/devicetree/base/battery") dt.keys.toList() else emptyList()

        override fun binary(path: String) = OemRaw(path, dt[path.substringAfterLast('/')])

        override fun log(tags: List<String>): OemRaw {
            requestedTags += tags
            return log
        }

        override fun batteryDump(keys: Set<String>) =
            dump.filterKeys { it in keys }.map { OemRaw("dumpsys battery / ${it.key}", it.value) }

        override fun batteryExtras(keys: Set<String>) = extras.filterKeys { it in keys }
            .map { OemRaw("ACTION_BATTERY_CHANGED / ${it.key}", it.value) }
    }
}
