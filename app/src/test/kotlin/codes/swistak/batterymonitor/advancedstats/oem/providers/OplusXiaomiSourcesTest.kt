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
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OplusXiaomiSourcesTest {
    private val battery = "/sys/class/oplus_chg/battery"
    private val bms = "/sys/class/power_supply/bms"
    private val xiaomi = OemDevice(brand = "Redmi")

    @Test
    fun `OPlus tuple layouts preserve signed current and select cells by documented topology`() {
        // Synthetic tuples following the legacy BQ28Z610 and modern smart-charger column definitions.
        val legacy = "100,100,800,4000,4000,350,3800,290,-1450,20,10,3760,0,0,10,1,1,0"
        val modernSingle = "100,100,800,4000,4000,350,3800,290,0,20,10,3800,12,10,10,1,1,0,1"
        val source = OplusConfigfsSource
        val old = source.interpret(listOf(OemRaw("$battery/bcc_parms", legacy)))
        assertEquals(
            listOf("3800", "3760"),
            old.filter { it.metric == "cell_voltage" }.map { it.value },
        )
        assertEquals(OemUnit.MA, old.single { it.metric == "bcc_gauge_current" }.unit)
        assertEquals("-1450", old.single { it.metric == "bcc_gauge_current" }.value)

        val modern = source.interpret(listOf(OemRaw("$battery/bcc_parms", modernSingle)))
        assertEquals(listOf("3800"), modern.filter { it.metric == "cell_voltage" }.map { it.value })
        assertEquals("0", modern.single { it.metric == "bcc_gauge_current" }.value)
        val incompatible = Fixture(mapOf("$battery/bcc_parms" to "$modernSingle,7"))
        assertEquals(
            OemAvailability.UNSUPPORTED,
            source.collect(incompatible).single { it.path.endsWith("bcc_parms") }.availability,
        )
        val malformed = Fixture(mapOf("$battery/bcc_parms" to legacy.replace("3800", "error")))
        assertEquals(
            OemAvailability.MALFORMED,
            source.collect(malformed).single { it.path.endsWith("bcc_parms") }.availability,
        )
    }

    @Test
    fun `OPlus distinguishes capabilities and states and excludes stubbed wireless getters`() {
        val fields = mapOf(
            "$battery/vbat_uv" to "3400",
            "$battery/eis_current" to "-1",
            "$battery/battery_soh" to "0",
            "$battery/battery_sn" to "8341856462",
            "/sys/class/oplus_chg/common/device_power" to "100000",
            "/sys/class/oplus_chg/wireless/real_type" to "0",
        )
        val access = Fixture(fields)
        val raw = OplusConfigfsSource.collect(access) + OplusLifecycleSource.collect(access)
        val metrics = OplusConfigfsSource.interpret(raw).associateBy { it.metric }
        assertEquals(OemKind.LIMIT, metrics.getValue("undervoltage_threshold").kind)
        assertEquals(OemUnit.UNKNOWN, metrics.getValue("undervoltage_threshold").unit)
        assertEquals(OemKind.STATE, metrics.getValue("eis_charging_state").kind)
        assertEquals(OemUnit.MILLIWATTS, metrics.getValue("device_charge_power_limit").unit)
        assertEquals(OemKind.LIMIT, metrics.getValue("device_charge_power_limit").kind)
        assertEquals("0", metrics.getValue("wireless_charging_type").value)
        assertEquals(
            OemSensitivity.IDENTIFIER,
            raw.single { it.path.endsWith("battery_sn") }.sensitivity,
        )
        assertEquals(
            OemAvailability.NOT_READY,
            raw.single { it.path.endsWith("battery_soh") }.availability,
        )
        assertFalse(access.requested.any { it.endsWith("cp_voltage_now") || it.endsWith("tx_current_now") })
    }

    @Test
    fun `OPlus CSV follows names and keeps partial rows local without assigning Qmax units`() {
        val fields = mapOf(
            "$battery/battery_log_head" to ",batt_fcc,vbat_mv,batt_qmax,ibat_ma,fcc_ma,batt_soc,wired_ibus_ma,extra\n",
            "$battery/battery_log_content" to ",4900,3840,49000,-800,3500,0,invalid,3\n",
        )
        val access = Fixture(fields)
        val source = OplusBatteryLogSource
        val raw = source.collect(access)
        val metrics = source.interpret(raw).associateBy { it.metric }
        assertEquals(2, access.requested.count { it.endsWith("battery_log_head") })
        assertEquals("4900", metrics.getValue("reported_full_charge").value)
        assertEquals("3500", metrics.getValue("fast_charge_current_limit").value)
        assertEquals(OemKind.LIMIT, metrics.getValue("fast_charge_current_limit").kind)
        assertEquals(OemUnit.MAh, metrics.getValue("reported_full_charge").unit)
        assertEquals("0", metrics.getValue("state_of_charge").value)
        assertEquals("-800", metrics.getValue("gauge_current").value)
        assertFalse(metrics.containsKey("input_current"))
        assertFalse(metrics.keys.any { it.contains("qmax") })

        val duplicate = Fixture(
            fields + (
                "$battery/battery_log_head" to fields.getValue("$battery/battery_log_head")
                    .replace("extra", "fcc_ma")
                ),
        )
        val badRaw = source.collect(duplicate)
        assertEquals(OemAvailability.UNSUPPORTED, badRaw.single().availability)
        assertFalse(duplicate.requested.any { it.endsWith("battery_log_content") })
        assertTrue(source.interpret(badRaw).isEmpty())
    }

    @Test
    fun `OPlus term model is big endian and a vendor-provided path segment cannot escape the tree`() {
        val coefficients = "/proc/device-tree/soc/oplus,mms_gauge/deep_spec,term_coeff"
        val source = OplusTermCoefficientSource
        val access = Fixture(
            mapOf(
                "$battery/battery_type" to "../escape",
                coefficients to "00000e74 ffffffff 00000003",
            ),
        )
        val raw = source.collect(access)
        assertFalse(access.requested.any { it.contains("escape") })
        assertEquals(listOf("3700", "-1", "3"), source.interpret(raw).map { it.value })
        assertTrue(source.interpret(raw).all { it.kind == OemKind.MODEL && it.unit == OemUnit.UNKNOWN })
        val partial = source.collect(Fixture(mapOf(coefficients to "00000e74 ffffffff")))
        assertEquals(OemAvailability.MALFORMED, partial.single().availability)
    }

    @Test
    fun `Xiaomi legacy gauge requires actual driver and keeps default full charge and uninitialized health raw`() {
        val values = mapOf(
            "$bms/device/uevent" to "DRIVER=qcom,qpnp-qg\nMODALIAS=example\n",
            "$bms/charge_full" to "5000000",
            "$bms/charge_full_design" to "5000000",
            "$bms/resistance" to "100000",
            "$bms/resistance_id" to "42000",
            "$bms/soh" to "-22",
            "$bms/soc_reporting_ready" to "1",
        )
        val source = XiaomiLegacyGaugeSource
        val raw = source.collect(Fixture(values))
        val readings = source.interpret(raw).associateBy { it.metric }
        assertFalse(readings.containsKey("full_charge"))
        assertEquals(OemUnit.MICRO_OHM, readings.getValue("resistance").unit)
        assertEquals(OemUnit.OHM, readings.getValue("resistance_id").unit)
        assertEquals(OemAvailability.NOT_READY, raw.single { it.path.endsWith("soh") }.availability)
        assertEquals(
            OemBatteryStatistic.DESIGN_CHARGE,
            readings.getValue("design_charge").batteryStatistic,
        )
        assertEquals("DRIVER=qcom,qpnp-qg", raw.single { it.path.endsWith("uevent") }.value)

        val learned = source.collect(Fixture(values + ("$bms/charge_full" to "4200000")))
        assertEquals(
            OemBatteryStatistic.FULL_CHARGE,
            source.interpret(learned).single { it.metric == "full_charge" }.batteryStatistic,
        )
        val incompatible = Fixture(values + ("$bms/device/uevent" to "DRIVER=bq28z610"))
        assertTrue(source.collect(incompatible).isEmpty())
        assertEquals(listOf("$bms/device/uevent"), incompatible.requested)
    }

    @Test
    fun `Xiaomi MTK gauge reports vendor pack proxy and does not apply the kernel scale twice`() {
        val values = mapOf(
            "$bms/device/uevent" to "DRIVER=bq28z610",
            "$bms/model_name" to "bq28z610",
            "$bms/voltage_now" to "7900000",
            "$bms/current_now" to "-287000",
            "$bms/temp" to "-20",
            "$bms/charge_full" to "5400000",
            "$bms/fcc" to "2700",
            "$bms/device/cell0_voltage" to "3950",
            "$bms/device/cell1_voltage" to "3880",
            "$bms/device/qmax0" to "2800",
            "$bms/device/qmax1" to "2860",
            "$bms/soh" to "50",
            "$bms/i2c_error_count" to "0",
        )
        val access = Fixture(values)
        val source = XiaomiMtkGaugeSource
        val raw = source.collect(access)
        val measurements = source.interpret(raw)
        assertEquals(
            "5400000",
            measurements.single { it.metric == "gauge_reported_full_charge" }.value,
        )
        assertEquals(
            "2700",
            measurements.single { it.metric == "unscaled_gauge_full_charge" }.value,
        )
        assertEquals(
            OemKind.ESTIMATE,
            measurements.single { it.metric == "gauge_pack_voltage_estimate" }.kind,
        )
        assertEquals("-287000", measurements.single { it.metric == "gauge_current" }.value)
        assertEquals("-2.0", measurements.single { it.metric == "gauge_temperature" }.value)
        assertEquals(
            listOf("3950", "3880"),
            measurements.filter { it.metric == "cell_voltage" }.map { it.value },
        )
        assertTrue(access.requested.indexOf("$bms/device/qmax0") < access.requested.indexOf("$bms/device/qmax1"))
        assertEquals(
            OemAvailability.NOT_READY,
            raw.single { it.path.endsWith("/soh") }.availability,
        )
        assertFalse(
            access.requested.any {
                it in setOf(
                    "$bms/charge_counter",
                    "$bms/capacity",
                    "$bms/resistance",
                    "$bms/resistance_id",
                )
            },
        )

        val singleCell = Fixture(values + ("$bms/model_name" to "nfg1000a"))
        val singleMeasurements = source.interpret(source.collect(singleCell))
        assertEquals(1, singleMeasurements.count { it.metric == "cell_voltage" })
        assertFalse(singleCell.requested.contains("$bms/device/qmax1"))
        val failedQmax = Fixture(values + ("$bms/device/qmax0" to "0"))
        source.collect(failedQmax)
        assertFalse(failedQmax.requested.contains("$bms/device/qmax1"))
    }

    @Test
    fun `Xiaomi launcher roles route register ADC without polling clear-on-read interrupt flags`() {
        val master = "/sys/class/power_supply/bq2597x-master"
        val access = Fixture(
            mapOf(
                "$master/model_name" to "bq2597x-master",
                "$master/ti_vbus_present" to "0",
                "$master/ti_bus_current" to "-72",
            ),
        )
        val source = XiaomiChargePumpSource
        val raw = source.collect(access)
        assertEquals("-72", raw.single { it.path == "$master/ti_bus_current" }.value)
        val reading = source.interpret(raw).single()
        assertEquals("master", reading.channel)
        assertEquals("0", reading.value)
        assertFalse(access.requested.any { it.endsWith("ti_fault_status") || it.endsWith("ti_alarm_status") })
    }

    @Test
    fun `Xiaomi MTK charger finds a bound platform instance and prevents USB charge state becoming charge capacity`() {
        val root = "/sys/bus/platform/drivers/charger"
        val device = "$root/mtk-charger.4"
        val usb = "/sys/class/power_supply/usb"
        val values = mapOf(
            "$device/uevent" to "DRIVER=charger\nOF_COMPATIBLE_0=mediatek,charger_gl\n",
            "$device/ADC_Charger_Voltage" to "9020",
            "$device/ADC_Charging_Current" to "-100",
            "$usb/charge_full" to "1",
        )
        val access = Fixture(values, mapOf(root to listOf("bind", "mtk-charger.4", "../bad")))
        val source = XiaomiMtkChargerSource
        val metrics = source.interpret(source.collect(access)).associateBy { it.metric }
        assertEquals(OemUnit.MV, metrics.getValue("charger_adc_input_voltage").unit)
        assertEquals("-100", metrics.getValue("charger_adc_battery_current").value)
        assertEquals(OemKind.STATE, metrics.getValue("charger_full_state").kind)
        assertEquals("$usb/charge_full", metrics.getValue("charger_full_state").path)
        assertFalse(access.requested.any { it.contains("bad") || it.endsWith("input_current") })
    }

    @Test
    fun `Xiaomi qcom topology preserves zero available cells and xm power masks numeric serials`() {
        val field = "/sys/class/qcom-battery/battery_parallel_cell_count"
        val formatted = OemRaw(field, "Parallel battery cell count (available/total): 0/2")
        val invalid = OemRaw(field, "Parallel battery cell count (available/total): 4/2")
        val source = XiaomiQcomBatterySource
        assertEquals(listOf("0", "2"), source.interpret(listOf(formatted)).map { it.value })
        assertTrue(source.interpret(listOf(invalid)).isEmpty())
        assertTrue(source.matches(xiaomi))
        assertFalse(source.matches(OemDevice(manufacturer = "Google", hardware = "qcom")))
        val serial = "/sys/class/xm_power/fg_master/batt_sn"
        val wireless = "/sys/class/xm_power/wireless_master/rx_iout"
        val access = Fixture(mapOf(serial to "123456789", wireless to "25"))
        val raw = XiaomiXmPowerSource.collect(access) + XiaomiXmPowerMetadataSource.collect(access)
        assertEquals(OemSensitivity.IDENTIFIER, raw.single { it.path == serial }.sensitivity)
        assertEquals("25", raw.single { it.path == wireless }.value)
        assertTrue(XiaomiXmPowerSource.interpret(raw).isEmpty())
        assertFalse(
            access.requested.any {
                it.contains("start_learning") || it.contains("shipmode") || it.contains(
                    "request_vdm_cmd",
                )
            },
        )
    }

    private class Fixture(
        private val data: Map<String, String>,
        private val directories: Map<String, List<String>> = emptyMap(),
    ) : OemReadAccess {
        override val device = OemDevice()
        val requested = mutableListOf<String>()

        override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> = paths.map { path ->
            requested += path
            data[path]?.let { OemRaw(path, if (multiline) it else it.substringBefore('\n')) }
                ?: OemRaw(path, availability = OemAvailability.MISSING)
        }

        override fun entries(path: String): List<String> = directories[path].orEmpty()

        override fun binary(path: String) = files(listOf(path)).single()
    }
}
