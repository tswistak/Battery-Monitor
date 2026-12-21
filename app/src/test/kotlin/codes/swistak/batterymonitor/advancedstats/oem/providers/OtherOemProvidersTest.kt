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
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OtherOemProvidersTest {
    @Test
    fun asusSchemasDistinguishRoundedZenfoneSocFromRogFirmwareUnits() {
        val zen = OemDevice(manufacturer = "asus", device = "ASUS_AI2202")
        val rog = OemDevice(brand = "asus", model = "ASUS_AI2205")
        assertTrue(OtherAsusZenfone9Source.matches(zen))
        assertFalse(OtherAsusRog7Source.matches(zen))
        assertTrue(OtherAsusRog7Source.matches(rog))
        assertFalse(OtherAsusZenfone9Source.matches(OemDevice(manufacturer = "asus")))

        val soc = OemRaw("/sys/class/asuslib/asus_get_FG_SoC", "83")
        assertEquals("83", OtherAsusZenfone9Source.interpret(listOf(soc)).single().value)
        assertTrue(OtherAsusRog7Source.interpret(listOf(soc)).isEmpty())
    }

    @Test
    fun asusCycleParserRequiresOneTaggedMultilineCounterAndNeverReadsSafetyNode() {
        val path = "/proc/Batt_Cycle_Count/cycle_count"
        val syntheticReport = "---show cycle count value---\ncycle count:0\n"
        val access = FakeOtherAccess(mapOf(path to syntheticReport))
        val raw = OtherAsusZenfone9Source.collect(access)
        assertTrue(path in access.multilinePaths)
        assertFalse(access.requested.any { it.endsWith("/batt_safety") })
        assertEquals("0", OtherAsusZenfone9Source.interpret(raw).single().value)
        assertNull(parseAsusCycles("11"))
        assertNull(parseAsusCycles("cycle count:1\ncycle count:2"))
    }

    @Test
    fun rogCellsStaySeparateAndDoNotAcquireAGuessedUnit() {
        val cell = "/sys/class/asuslib/asus_get_cell_voltage"
        val values = OtherAsusRog7Source.interpret(
            listOf(
                OemRaw(
                    cell,
                    "cell1 voltage=4018, cell2 voltage=4030",
                ),
            ),
        )
        assertEquals(listOf("4018", "4030"), values.map { it.value })
        assertEquals(listOf("1", "2"), values.map { it.channel })
        assertTrue(
            values.all {
                it.scope == OemScope.CELL && it.unit == OemUnit.UNKNOWN && it.sensitivity == OemSensitivity.RAW
            },
        )
        val access = FakeOtherAccess(mapOf(cell to "cell1 voltage=4018"))
        assertEquals(
            OemAvailability.MALFORMED,
            OtherAsusRog7Source.collect(access).single { it.path == cell }.availability,
        )
    }

    @Test
    fun huaweiGaugeUsesItsHeaderAndRetainsSignedCurrentAndPerSourceScale() {
        // Synthetic row with the reviewed Kirin980 gauge column names in a different order.
        val root = "/sys/class/hw_power/coul/coul_data"
        val header = "ss_CUR Qmax ss_RM ss_VOL ss_SOC ss_ufSOC ss_FCC Temp extra"
        val data = "-350 4020 0 3990 58 57 3980 -10 44"
        assertNull(parseHuaweiGauge(header, data.substringBeforeLast(' ')))
        assertNull(parseHuaweiGauge(header.replace("extra", "ss_CUR"), data))
        assertNull(parseHuaweiGauge(header, data.replace("-350", "invalid")))
        val raw = listOf(
            OemRaw("$root/gaugelog_head", header),
            OemRaw("$root/gaugelog", data),
            OemRaw("/sys/class/power_supply/Battery/present", "1"),
            OemRaw("/sys/class/power_supply/Battery/charge_full", "3980"),
            OemRaw("/sys/class/power_supply/Battery/charge_now", "0"),
        )
        val values = OtherHuaweiKirin980Source.interpret(raw).associateBy { it.metric }
        assertEquals("-350000", values.getValue("current_now").value)
        assertEquals(OemUnit.UA, values.getValue("current_now").unit)
        assertEquals("-10", values.getValue("temperature").value)
        assertEquals(OemUnit.MAh, values.getValue("charge_full").unit)
        assertEquals("0", values.getValue("charge_remaining").value)
        assertEquals(0L, OtherHuaweiKirin980Source.currentMicroAmps(0))
        assertNull(OtherHuaweiKirin980Source.currentMicroAmps(Int.MIN_VALUE.toLong()))
    }

    @Test
    fun huaweiSoHIsBinaryOnlyAndNoUnreviewedGaugeGettersAreRequested() {
        val header = OtherHuaweiKirin980Source.GAUGE_IDENTITY_PATH
        val access =
            FakeOtherAccess(mapOf(header to "ss_VOL ss_CUR ss_ufSOC ss_SOC ss_RM ss_FCC Qmax"))
        OtherHuaweiKirin980Source.collect(access)
        assertEquals(
            setOf(
                "/sys/class/hw_power/soh/soh_data/acr_raw",
                "/sys/class/hw_power/soh/soh_data/dcr_raw",
            ),
            access.binaryPaths,
        )
        assertFalse(access.requested.any { it.endsWith("cali_adc") || it.endsWith("future_avg_curr") })
        val incompatible = FakeOtherAccess(
            mapOf(
                header to "voltage raw_current",
                "/sys/class/power_supply/Battery/charge_full" to "3980",
            ),
        )
        val raw = OtherHuaweiKirin980Source.collect(incompatible)
        assertEquals(access.binaryPaths, incompatible.binaryPaths)
        assertEquals(OemAvailability.MALFORMED, raw.single { it.path == header }.availability)
        assertEquals(
            "3980",
            raw.single { it.path == "/sys/class/power_supply/Battery/charge_full" }.value,
        )
        assertTrue(OtherHuaweiKirin980Source.interpret(raw).isEmpty())
    }

    @Test
    fun huaweiDpmKeepsIndependentUnsignedCountersWithoutInventingEnergyUnits() {
        val path = "/sys/kernel/debug/dpm_hwmon/dpm_debug"
        val raw = listOf(
            OemRaw(
                path,
                "g_dpm_report_enabled : 1\nDSS : 50\nGPU : 18446744073709551615\nNPU : 0\n",
            ),
        )
        val values = OtherHuaweiDpmSource.interpret(raw)
        assertEquals(listOf("DSS", "GPU"), values.map { it.channel })
        assertEquals("18446744073709551615", values.last().value)
        assertTrue(
            values.all {
                it.kind == OemKind.COUNTER && it.scope == OemScope.COMPONENT &&
                    it.unit == OemUnit.UNKNOWN
            },
        )
        assertTrue(
            OtherHuaweiDpmSource.interpret(raw.map { it.copy(value = it.value?.replace("enabled : 1", "enabled : 0")) })
                .isEmpty(),
        )
    }

    @Test
    fun lgDefaultZerosNeedBmsCorroborationAndChargingCompletedIsActiveLow() {
        val lg = "/sys/devices/platform/lge-unified-nodes"
        val bms = "/sys/class/power_supply/bms"
        val inputs = mapOf(
            "$lg/battery_age" to "0",
            "$lg/battery_cycle" to "0",
            "$lg/charging_completed" to "0",
        )
        val unready = OtherLgSm8150Source.collect(FakeOtherAccess(inputs))
        assertEquals(
            OemAvailability.NOT_READY,
            unready.single { it.path.endsWith("battery_cycle") }.availability,
        )
        assertEquals("1", OtherLgSm8150Source.interpret(unready).single().value)

        val bmsValues = mapOf(
            "$lg/battery_age" to "90",
            "$bms/charge_full" to "3600000",
            "$bms/charge_full_design" to "4000000",
            "$bms/cycle_count" to "0",
        )
        val values = OtherLgSm8150Source.interpret(
            OtherLgSm8150Source.collect(FakeOtherAccess(inputs + bmsValues)),
        ).associateBy { it.metric }
        assertEquals("90", values.getValue("capacity_retention").value)
        assertEquals("0", values.getValue("cycle_count").value)
    }

    @Test
    fun lgCappedAgeRequiresPlausibleGaugeValues() {
        fun reportedAge(full: String) = OtherLgSm8150Source.interpret(
            listOf(
                OemRaw("/sys/devices/platform/lge-unified-nodes/battery_age", "100"),
                OemRaw("/sys/class/power_supply/bms/charge_full", full),
                OemRaw("/sys/class/power_supply/bms/charge_full_design", "3292000"),
            ),
        )
        assertTrue(reportedAge("18772000").isEmpty())
        assertEquals("100", reportedAge("3300000").single().value)
    }

    @Test
    fun lgThermalVotesKeepReleasedSeparateFromAnActiveZeroLimit() {
        val lg = "/sys/devices/platform/lge-unified-nodes"
        val values = OtherLgSm8150Source.interpret(
            listOf(
                OemRaw("$lg/thermald_iusb", "2147483640"),
                OemRaw("$lg/thermald_idc", "0"),
            ),
        ).associateBy { it.channel }
        assertEquals(OemKind.STATE, values.getValue("usb").kind)
        assertEquals("released", values.getValue("usb").value)
        assertEquals(OemKind.LIMIT, values.getValue("wireless").kind)
        assertEquals(OemUnit.MA, values.getValue("wireless").unit)
        assertEquals("0", values.getValue("wireless").value)
    }

    @Test
    fun sonyToneGaugeUsesHundredthsOfAPercentAndCoulombCounterCanBeSigned() {
        val bms = "/sys/class/power_supply/bms"
        val readiness = OemRaw("$bms/soc_reporting_ready", "1")
        val data = listOf(
            readiness,
            OemRaw("$bms/capacity_raw", "8436"),
            OemRaw("$bms/charge_now_raw", "-280"),
        )
        val values = OtherSonyToneSource.interpret(data).associateBy { it.metric }
        assertEquals("84.36", values.getValue("gauge_raw_soc").value)
        assertEquals("-280", values.getValue("gauge_coulomb_counter").value)
        assertTrue(
            OtherSonyToneSource.interpret(listOf(readiness.copy(value = "0")) + data.drop(1))
                .isEmpty(),
        )
    }

    @Test
    fun nubiaIdentifiesAdapterClassAndDoesNotInterpretAnUnverifiedSoh() {
        val qcom = "/sys/class/qcom-battery"
        val data = listOf(OemRaw("$qcom/soh", "100"), OemRaw("$qcom/charger_vdm", "nubia_165w"))
        val adapter = OtherNubiaNx679sSource.interpret(data).single()
        assertEquals(OemKind.METADATA, adapter.kind)
        assertEquals(OemScope.CHARGER, adapter.scope)
        assertEquals(OemUnit.NONE, adapter.unit)
        assertFalse(OtherNubiaNx679sSource.matches(OemDevice(brand = "nubia")))
    }

    @Test
    fun fairphoneMainlineCounterIsRemainingChargeAndBackupNeverBecomesLiveSonyStatistics() {
        val current = OemRaw("/sys/class/power_supply/qcom-battmgr-bat/charge_counter", "2434614")
        assertEquals(
            "charge_remaining",
            OtherFairphone5Source.interpret(listOf(current)).single().metric,
        )
        val backup = OemRaw("/mnt/vendor/persist/battery/battery_charge_full", "4000000")
        assertNull(OtherSonyHealthSource.interpret(listOf(backup)).single().batteryStatistic)
    }
}

private class FakeOtherAccess(private val values: Map<String, String>) : OemReadAccess {
    override val device = OemDevice()
    val requested = mutableSetOf<String>()
    val multilinePaths = mutableSetOf<String>()
    val binaryPaths = mutableSetOf<String>()

    override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> {
        requested.addAll(paths)
        if (multiline) multilinePaths.addAll(paths)
        return paths.map { path -> OemRaw(path, values[path]) }
    }

    override fun entries(path: String) = emptyList<String>()
    override fun binary(path: String): OemRaw {
        binaryPaths.add(path)
        return OemRaw(path, "02000000")
    }
}
