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
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

private const val POWER_SUPPLY = "/sys/class/power_supply"
private const val BMS = "$POWER_SUPPLY/bms"
private const val BMS_DEVICE = "$BMS/device"
private const val BMS_DRIVER = "$BMS_DEVICE/uevent"
private const val MODEL_NAME = "$BMS/model_name"
private const val CHARGER_DRIVER = "/sys/bus/platform/drivers/charger"
private const val XM_POWER = "/sys/class/xm_power"

private fun OemDevice.isXiaomi() = isBrand("Xiaomi", "Redmi", "POCO")

private fun OemReadAccess.fields(directory: String, names: List<String>) = files(names.map { "$directory/$it" })

private val OemRaw.field get() = path.substringAfterLast('/')

private val OemRaw.successValue
    get() = value?.takeIf { availability == OemAvailability.SUCCESS }?.trim()

private fun OemRaw.identifier() = copy(sensitivity = OemSensitivity.IDENTIFIER)

private fun OemRaw.numeric(
    metric: String = field,
    unit: OemUnit,
    minimum: Long = 0,
    maximum: Long = Int.MAX_VALUE.toLong(),
    kind: OemKind = OemKind.MEASUREMENT,
    scope: OemScope = OemScope.BATTERY,
    channel: String? = null,
    note: String? = null,
    batteryStatistic: OemBatteryStatistic? = null,
): OemMeasurement? = successValue?.toLongOrNull()?.takeIf { it in minimum..maximum }?.let {
    OemMeasurement(
        metric,
        path,
        it.toString(),
        unit,
        kind,
        scope,
        channel,
        note,
        batteryStatistic = batteryStatistic,
    )
}

private fun OemRaw.state(scope: OemScope, metric: String = field, channel: String? = null): OemMeasurement? =
    successValue?.takeIf { it.isNotBlank() && it.length <= 96 && it.none(Char::isISOControl) }
        ?.let {
            OemMeasurement(metric, path, it, OemUnit.NONE, OemKind.STATE, scope, channel)
        }

// Use the parent device uevent. The power_supply uevent itself invokes property getters.
private fun OemReadAccess.driverIdentity(path: String, expected: Set<String>): OemRaw? =
    files(listOf(path), multiline = true).singleOrNull()?.let { raw ->
        val driver = raw.successValue?.lineSequence()?.firstOrNull { it.startsWith("DRIVER=") }
            ?.removePrefix("DRIVER=")
        driver?.takeIf { it in expected }?.let { raw.copy(value = "DRIVER=$it") }
    }

// The Xiaomi wrappers pass these firmware values through, generally without units.
internal object XiaomiQcomBatterySource : OemDataSource {
    override val id = "xiaomi.qcom_battery"
    override val schema = "venus-houji-dada-1"
    private const val DIRECTORY = "/sys/class/qcom-battery"
    private val fields = listOf(
        "soh",
        "resistance",
        "resistance_id",
        "fg_rm",
        "qbg_vbat",
        "qbg_temp",
        "vph_pwr",
        "soc_decimal",
        "soc_decimal_rate",
        "chip_ok",
        "authentic",
        "slave_batt_present",
        "master_smb1396_online",
        "master_smb1396_iin",
        "slave_smb1396_online",
        "slave_smb1396_iin",
        "smb_iin_diff",
        "connector_temp",
        "real_type",
        "usb_real_type",
        "adapter_id",
        "adapter_svid",
        "pdo2",
        "fastchg_mode",
        "apdo_max",
        "typec_mode",
        "cc_orientation",
        "rx_vout",
        "rx_vrect",
        "rx_iout",
        "rx_cep",
        "rx_cr",
        "tx_adapter",
        "op_mode",
        "wls_die_temp",
        "reverse_chg_state",
        "fg_vendor",
        "fg1_qmax",
        "fg1_rm",
        "fg1_fcc",
        "fg1_soh",
        "fg1_rsoc",
        "fg1_ai",
        "fg1_fcc_soh",
        "fg1_cycle",
        "fg1_fastcharge",
        "fg1_current_max",
        "fg1_vol_max",
        "fg1_tsim",
        "fg1_tambient",
        "fg1_tremq",
        "fg1_tfullq",
        "fg1_temp_max",
        "fg1_time_ot",
        "fg1_time_ht",
        "fg1_seal_state",
        "fg1_df_check",
        "bq2597x_chip_ok",
        "bq2597x_bus_current",
        "bq2597x_bus_voltage",
        "bq2597x_battery_present",
        "bq2597x_battery_voltage",
        "bq2597x_slave_chip_ok",
        "bq2597x_slave_bus_current",
        "bq2597x_slave_battery_present",
        "bq2597x_bus_delta",
        "quick_charge_type",
        "power_max",
        "rx_ss",
        "wls_car_adapter",
        "wls_fc_flag",
        "battmoni_isc",
        "battmoni_soa",
        "over_peak_flag",
        "current_deviation",
        "power_deviation",
        "average_current",
        "average_temp",
        "get_learn_power",
        "get_learn_power_dev",
        "get_learn_power_b",
        "get_learn_power_dev_b",
        "get_learn_time_dev",
        "remaining_time",
        "maxtemp_occurtime",
        "runtime",
        "maxtemptime",
        "moisture_detection_status",
        "wireless_type",
        "battery_parallel_cell_count",
    )
    private val parallelCount =
        Regex("Parallel battery cell count \\(available/total\\): ([0-9]+)/([0-9]+)")

    override fun matches(device: OemDevice) = device.isXiaomi()

    override fun collect(access: OemReadAccess) = access.fields(DIRECTORY, fields).map {
        if (it.field == "adapter_id") it.identifier() else it
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.flatMap { reading ->
        when (reading.field) {
            "real_type", "usb_real_type", "typec_mode" -> listOfNotNull(reading.state(OemScope.INPUT_PORT))

            "wireless_type" -> listOfNotNull(reading.state(OemScope.CHARGER))

            "moisture_detection_status" -> listOfNotNull(
                reading.numeric(
                    unit = OemUnit.NONE,
                    maximum = 1,
                    kind = OemKind.STATE,
                    scope = OemScope.INPUT_PORT,
                ),
            )

            "battery_parallel_cell_count" -> {
                val match = reading.successValue?.let(parallelCount::matchEntire)
                val available = match?.groupValues?.get(1)?.toIntOrNull()
                val total = match?.groupValues?.get(2)?.toIntOrNull()
                if (available == null || total == null || available > total) emptyList() else listOf(
                    OemMeasurement(
                        "parallel_cells_available",
                        reading.path,
                        available.toString(),
                        OemUnit.COUNT,
                        OemKind.METADATA,
                        OemScope.PACK,
                    ),
                    OemMeasurement(
                        "parallel_cells_total",
                        reading.path,
                        total.toString(),
                        OemUnit.COUNT,
                        OemKind.METADATA,
                        OemScope.PACK,
                    ),
                )
            }

            else -> emptyList()
        }
    }
}

internal object XiaomiChargePumpSource : OemDataSource {
    override val id = "xiaomi.bq2597x"
    override val schema = "ti-bq2597x-adc-1"
    private val instances = listOf("master", "slave", "standalone")
    private val fields = listOf(
        "ti_battery_present",
        "ti_vbus_present",
        "ti_battery_voltage",
        "ti_battery_current",
        "ti_battery_temperature",
        "ti_bus_voltage",
        "ti_bus_current",
        "ti_bus_temperature",
        "ti_die_temperature",
        "ti_reg_status",
    )

    override fun matches(device: OemDevice) = device.isXiaomi()

    override fun collect(access: OemReadAccess): List<OemRaw> = instances.flatMap { instance ->
        val directory = "$POWER_SUPPLY/bq2597x-$instance"
        val model = access.files(listOf("$directory/model_name")).singleOrNull()
            ?: return@flatMap emptyList()
        if (model.successValue != "bq2597x-$instance") return@flatMap listOf(model)
        // The alarm/fault sysfs getters touch latched interrupt flags. Sample only ADC and ordinary status.
        listOf(model) + access.fields(directory, fields)
    }

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull { reading ->
        val channel = reading.path.substringBeforeLast('/').substringAfterLast("bq2597x-")
        when (reading.field) {
            "ti_battery_present", "ti_vbus_present" -> reading.numeric(
                unit = OemUnit.NONE,
                maximum = 1,
                kind = OemKind.STATE,
                scope = OemScope.CHARGER,
                channel = channel,
                note = "The driver can retain the previous register value on error.",
            )

            "ti_reg_status" -> reading.numeric(
                unit = OemUnit.NONE,
                maximum = 3,
                kind = OemKind.STATE,
                scope = OemScope.CHARGER,
                channel = channel,
            )

            else -> null
        }
    }
}

internal object XiaomiLegacyGaugeSource : OemDataSource {
    private fun OemRaw.dischargeCapability() = numeric(
        "qg_power_limit",
        OemUnit.MICROWATTS,
        maximum = Int.MAX_VALUE - 1L,
        kind = OemKind.ESTIMATE,
        note = "Estimated discharge capability at the minimum system voltage.",
    )

    override val id = "xiaomi.qpnp_gauge"
    override val schema = "qpnp-fg-qg-1"
    private const val FG = "DRIVER=qcom,qpnp-fg"
    private const val QG = "DRIVER=qcom,qpnp-qg"
    private val shared = listOf(
        "charge_full",
        "charge_full_design",
        "charge_counter",
        "voltage_ocv",
        "resistance",
        "resistance_id",
        "cycle_count",
        "battery_type",
        "soc_reporting_ready",
    )

    override fun matches(device: OemDevice) = device.isXiaomi()

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val driver = access.driverIdentity(BMS_DRIVER, setOf("qcom,qpnp-fg", "qcom,qpnp-qg"))
            ?: return emptyList()
        val extras = when (driver.value) {
            FG -> listOf("charge_now", "esr_count", "cycle_count_id", "capacity_raw")

            else -> listOf(
                "cycle_counts",
                "power_now",
                "time_to_full_avg",
                "time_to_empty_avg",
                "resistance_now",
                "esr_actual",
                "esr_nominal",
                "soh",
                "cc_soc",
                "batt_profile_version",
            )
        }
        val fields = access.fields(BMS, shared + extras)
        val ready = fields.firstOrNull { it.field == "soc_reporting_ready" }?.successValue
        return listOf(driver) + fields.map {
            if (it.availability == OemAvailability.SUCCESS &&
                (
                    it.successValue == "-22" || (
                        ready == "0" && it.field in setOf(
                            "charge_full",
                            "charge_counter",
                            "voltage_ocv",
                            "soh",
                        )
                        )
                    )
            ) it.copy(availability = OemAvailability.NOT_READY) else it
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> {
        val driver = raw.firstOrNull { it.path == BMS_DRIVER }?.successValue
        if (driver != FG && driver != QG) return emptyList()
        val design =
            raw.firstOrNull { it.path == "$BMS/charge_full_design" }?.successValue?.toLongOrNull()
        val ready = raw.firstOrNull { it.path == "$BMS/soc_reporting_ready" }?.successValue == "1"
        return raw.mapNotNull { reading ->
            when (reading.field) {
                "charge_full" -> if (design != null && design > 0 && reading.successValue?.toLongOrNull() != design) {
                    reading.numeric(
                        "full_charge",
                        OemUnit.UAh,
                        minimum = 1,
                        note = "Separately reported from nominal capacity.",
                        batteryStatistic = if (ready) OemBatteryStatistic.FULL_CHARGE else null,
                    )
                } else null

                "charge_full_design" -> reading.numeric(
                    "design_charge",
                    OemUnit.UAh,
                    minimum = 1,
                    kind = OemKind.METADATA,
                    batteryStatistic = if (ready) OemBatteryStatistic.DESIGN_CHARGE else null,
                )

                "charge_counter" -> reading.numeric("remaining_charge", OemUnit.UAh)

                "charge_now" -> reading.numeric(
                    "charge_learning_state",
                    OemUnit.UAh,
                    scope = OemScope.PACK,
                )

                "voltage_ocv" -> reading.numeric("open_circuit_voltage", OemUnit.UV, minimum = 1)

                "cycle_count" -> reading.numeric(
                    if (driver == FG) "selected_cycle_bucket_count" else "cycle_count",
                    OemUnit.COUNT,
                    kind = OemKind.COUNTER,
                )

                "esr_count" -> reading.numeric(unit = OemUnit.COUNT, kind = OemKind.COUNTER)

                "resistance" -> if (driver == QG) reading.numeric(
                    unit = OemUnit.MICRO_OHM,
                    minimum = 1,
                ) else null

                "power_now" -> if (driver == QG && ready) reading.dischargeCapability() else null

                "resistance_id" -> if (driver == QG) reading.numeric(
                    unit = OemUnit.OHM,
                    minimum = 1,
                ) else null

                "esr_actual", "esr_nominal" -> reading.numeric(
                    unit = OemUnit.MICRO_OHM,
                    minimum = 1,
                )

                "soh" -> reading.numeric("gauge_soh", OemUnit.PERCENT, minimum = 1, maximum = 100)

                "time_to_full_avg", "time_to_empty_avg" -> reading.numeric(
                    unit = OemUnit.SECONDS,
                    kind = OemKind.ESTIMATE,
                )

                else -> null
            }
        }
    }
}

internal object XiaomiMtkGaugeSource : OemDataSource {
    override val id = "xiaomi.mtk_gauge"
    override val schema = "bq28z610-ti-nvt-1"
    private val knownModels = setOf("bq28z610", "bq27z561", "nfg1000a", "nfg1000b")
    private val gaugeFields = listOf(
        "voltage_now",
        "current_now",
        "temp",
        "charge_full",
        "charge_full_design",
        "cycle_count",
        "fcc",
        "rm",
        "rsoc",
        "capacity_raw",
        "soc_decimal",
        "soc_decimal_rate",
        "soh",
        "av_current",
        "temp_max",
        "time_ot",
        "i2c_error_count",
        "bms_slave_connect_error",
        "cell_supplier",
        "isc_alert_level",
        "soa_alert_level",
        "chip_ok",
        "charge_done",
        "shutdown_voltage",
    )

    override fun matches(device: OemDevice) = device.isXiaomi()

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val driver = access.driverIdentity(BMS_DRIVER, setOf("bq28z610")) ?: return emptyList()
        val model = access.files(listOf(MODEL_NAME)).singleOrNull()
        val modelName = model?.successValue
        val bms = access.fields(BMS, gaugeFields)
        if (modelName !in knownModels) return listOfNotNull(driver, model) + bms
        val i2c = buildList {
            addAll(access.fields(BMS_DEVICE, listOf("fcc", "rm", "rsoc", "cell0_voltage")))
            if (modelName == "bq28z610") addAll(access.fields(BMS_DEVICE, listOf("cell1_voltage")))
            val first = access.files(listOf("$BMS_DEVICE/qmax0")).singleOrNull()
            if (first != null) {
                val ready = (first.successValue?.toIntOrNull() ?: 0) > 0
                add(
                    if (!ready && first.availability == OemAvailability.SUCCESS) {
                        first.copy(availability = OemAvailability.NOT_READY)
                    } else first,
                )
                if (ready && modelName == "bq28z610") addAll(access.files(listOf("$BMS_DEVICE/qmax1")))
            }
        }
        return listOfNotNull(driver, model) + (bms + i2c).map {
            if (it.path == "$BMS/soh" &&
                it.successValue == "50"
            ) it.copy(availability = OemAvailability.NOT_READY) else it
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> {
        if (raw.none { it.path == BMS_DRIVER && it.successValue == "DRIVER=bq28z610" }) return emptyList()
        val model = raw.firstOrNull { it.path == MODEL_NAME }?.successValue
        if (model !in knownModels) return emptyList()
        val dual = model == "bq28z610"
        val errorCount =
            raw.firstOrNull { it.path == "$BMS/i2c_error_count" }?.successValue?.toIntOrNull()
        val cacheNote = "The gauge can substitute or retain a value after a bus error."
        return raw.mapNotNull { reading ->
            if ((errorCount ?: 0) > 0 && reading.field !in setOf(
                    "i2c_error_count",
                    "chip_ok",
                )
            ) return@mapNotNull null
            when (reading.path) {
                "$BMS/voltage_now" -> reading.numeric(
                    if (dual) "gauge_pack_voltage_estimate" else "gauge_voltage",
                    OemUnit.UV,
                    minimum = 1,
                    scope = OemScope.PACK,
                    kind = if (dual) OemKind.ESTIMATE else OemKind.MEASUREMENT,
                    note = if (dual) "Driver reports twice the maximum cell voltage." else cacheNote,
                )

                "$BMS/current_now" -> reading.numeric(
                    "gauge_current",
                    OemUnit.UA,
                    minimum = -100_000_000,
                    maximum = 100_000_000,
                    note = cacheNote,
                )

                "$BMS/temp" -> reading.successValue?.toIntOrNull()?.takeIf { it in -1000..1500 }
                    ?.let {
                        OemMeasurement(
                            "gauge_temperature",
                            reading.path,
                            (it / 10.0).toString(),
                            OemUnit.CELSIUS,
                            note = cacheNote,
                        )
                    }

                "$BMS/charge_full", "$BMS/charge_full_design" -> reading.numeric(
                    if (reading.field ==
                        "charge_full"
                    ) "gauge_reported_full_charge" else "gauge_reported_design_charge",
                    OemUnit.UAh,
                    minimum = 1,
                    scope = OemScope.PACK,
                    kind = if (reading.field == "charge_full") OemKind.MEASUREMENT else OemKind.METADATA,
                    note = if (dual) "Driver doubles the gauge value. $cacheNote" else cacheNote,
                )

                "$BMS/fcc", "$BMS_DEVICE/fcc" -> reading.numeric(
                    "unscaled_gauge_full_charge",
                    OemUnit.MAh,
                    minimum = 1,
                    scope = OemScope.PACK,
                    note = cacheNote,
                )

                "$BMS/rm", "$BMS_DEVICE/rm" -> reading.numeric(
                    "gauge_remaining_charge",
                    OemUnit.MAh,
                    scope = OemScope.PACK,
                    note = cacheNote,
                )

                "$BMS/rsoc", "$BMS_DEVICE/rsoc" -> reading.numeric(
                    "gauge_state_of_charge",
                    OemUnit.PERCENT,
                    maximum = 100,
                    note = cacheNote,
                )

                "$BMS/soh" -> reading.numeric(
                    "gauge_soh",
                    OemUnit.PERCENT,
                    minimum = 1,
                    maximum = 100,
                    note = cacheNote,
                )?.takeUnless { it.value == "50" }

                "$BMS/cycle_count", "$BMS/i2c_error_count" -> reading.numeric(
                    unit = OemUnit.COUNT,
                    kind = OemKind.COUNTER,
                    note = cacheNote,
                )

                "$BMS_DEVICE/cell0_voltage", "$BMS_DEVICE/cell1_voltage" -> reading.numeric(
                    "cell_voltage",
                    OemUnit.MV,
                    minimum = 1500,
                    maximum = 5500,
                    scope = OemScope.CELL,
                    channel = if (reading.field == "cell0_voltage") "0" else "1",
                    note = cacheNote,
                )?.takeIf { dual || reading.field == "cell0_voltage" }

                "$BMS/chip_ok", "$BMS/charge_done", "$BMS/isc_alert_level", "$BMS/soa_alert_level" -> reading.numeric(
                    unit = OemUnit.NONE,
                    kind = OemKind.STATE,
                )

                else -> null
            }
        }
    }
}

internal object XiaomiMtkChargerSource : OemDataSource {
    override val id = "xiaomi.mtk_charger"
    override val schema = "mediatek-charger-usb-1"
    private const val USB = "$POWER_SUPPLY/usb"
    private val platformDevice = Regex("[A-Za-z0-9_][A-Za-z0-9_.:@-]{0,79}")
    private val usbFields = listOf(
        "pmic_ibat",
        "pmic_vbus",
        "input_current_now",
        "cp_ibus_delta",
        "connector_temp",
        "quick_charge_type",
        "pd_type",
        "apdo_max",
        "power_max",
        "typec_mode",
        "typec_cc_orientation",
        "ffc_enable",
        "charge_full",
        "jeita_chg_index",
        "adapter_id",
        "typec_burn",
        "warm_term",
    )
    private val platformFields = listOf(
        "ADC_Charger_Voltage",
        "ADC_Charging_Current",
        "chr_type",
        "pd_type",
        "Pump_Express",
        "Thermal_throttle",
        "BatteryNotify",
    )

    override fun matches(device: OemDevice) = device.isXiaomi()

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val devices = access.entries(CHARGER_DRIVER).asSequence().filter {
            platformDevice.matches(it) && it !in setOf(
                "bind",
                "unbind",
                "uevent",
                "module",
                "new_id",
                "remove_id",
            )
        }.take(8).map { "$CHARGER_DRIVER/$it" }.filter { platform ->
            val uevent = access.files(listOf("$platform/uevent"), multiline = true)
                .singleOrNull()?.successValue
            uevent?.lineSequence()?.any {
                it == "OF_COMPATIBLE_0=mediatek,charger" || it == "OF_COMPATIBLE_0=mediatek,charger_gl"
            } == true
        }.toList()
        if (devices.isEmpty()) return emptyList()
        return devices.flatMap { access.fields(it, platformFields) } + access.fields(USB, usbFields)
            .map {
                if (it.field == "adapter_id") it.identifier() else it
            }
    }

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull { reading ->
        if (reading.path.startsWith("$USB/")) {
            when (reading.field) {
                "pmic_vbus" -> reading.numeric(
                    "pmic_input_voltage",
                    OemUnit.MV,
                    scope = OemScope.INPUT_PORT,
                )

                "charge_full" -> reading.numeric(
                    "charger_full_state",
                    OemUnit.NONE,
                    maximum = 1,
                    kind = OemKind.STATE,
                    scope = OemScope.CHARGER,
                )

                "quick_charge_type", "pd_type", "typec_mode", "typec_cc_orientation", "typec_burn" -> reading.state(
                    OemScope.INPUT_PORT,
                )

                "ffc_enable", "jeita_chg_index", "warm_term" -> reading.state(OemScope.CHARGER)

                else -> null
            }
        } else {
            val channel = reading.path.substringBeforeLast('/').substringAfterLast('/')
            when (reading.field) {
                "ADC_Charger_Voltage" -> reading.numeric(
                    "charger_adc_input_voltage",
                    OemUnit.MV,
                    scope = OemScope.INPUT_PORT,
                    channel = channel,
                )

                "ADC_Charging_Current" -> reading.numeric(
                    "charger_adc_battery_current",
                    OemUnit.MA,
                    minimum = -100_000,
                    maximum = 100_000,
                    scope = OemScope.CHARGER,
                    channel = channel,
                )

                "chr_type", "pd_type", "Pump_Express", "Thermal_throttle", "BatteryNotify" -> reading.state(
                    OemScope.CHARGER,
                    channel = channel,
                )

                else -> null
            }
        }
    }
}

internal object XiaomiXmPowerSource : OemDataSource {
    override val id = "xiaomi.xm_power"
    override val schema = "micharge-v2-init-1"
    private val master = listOf(
        "ui_soh",
        "soh",
        "rsoc",
        "rel_soh",
        "eis_soh",
        "rel_soh_cyclecount",
        "eis_soh_cyclecount",
        "cyclecount",
        "qmax",
        "qmax_cyclecount",
        "design_capacity",
        "rm",
        "cell_qmax",
        "cell_qmax_cc",
        "cell_qmax_dod1",
        "cell_qmax_dod2",
        "soh_learn1",
        "soh_learn2",
        "soh_learn3",
        "soh_learn1_cc",
        "soh_learn2_cc",
        "soh_learn3_cc",
        "v_siloss",
        "isc",
        "batt_sh",
        "batt_use_environment",
        "average_current",
        "average_temperature",
        "vbatt",
        "remaining_time",
        "max_life_vol",
        "min_life_vol",
        "max_life_temp",
        "min_life_temp",
        "over_vol_duration",
        "run_time",
        "chip_ok",
    )
    private val slave = listOf(
        "ui_soh",
        "soh",
        "rsoc",
        "cyclecount",
        "design_capacity",
        "rm",
        "average_current",
        "vbatt",
        "remaining_time",
    )
    private val charger = listOf("quick_charge_type", "power_max", "real_type")
    private val pd = listOf(
        "verified",
        "current_state",
        "data_role",
        "is_pd_adapter",
        "adapter_id",
        "adapter_svid",
    )
    private val strategy = listOf(
        "fast_charge",
        "soc_decimal",
        "soc_decimal_rate",
        "battery_num",
        "authentic",
        "slave_authentic",
    )
    private val wireless =
        listOf("rx_iout", "rx_vout", "rx_vrect", "rx_ss", "tx_adapter", "reverse_pen_soc")

    override fun matches(device: OemDevice) = device.isXiaomi()

    override fun collect(access: OemReadAccess): List<OemRaw> = access.files(
        master.map { "$XM_POWER/fg_master/$it" } + slave.map { "$XM_POWER/fg_slave/$it" } +
            charger.map { "$XM_POWER/charger/charger_common/$it" } +
            pd.map { "$XM_POWER/typec/strategy_pd_auth/$it" } +
            strategy.map { "$XM_POWER/fuelgauge/strategy_fg/$it" } +
            wireless.map { "$XM_POWER/wireless_master/$it" },
    )
        .map {
            if (it.field == "adapter_id") it.identifier() else it
        }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = emptyList()
}

internal object XiaomiXmPowerMetadataSource : OemDataSource {
    override val id = "xiaomi.xm_power_metadata"
    override val schema = "micharge-v2-init-1"
    override val static = true
    private val master = listOf(
        "batt_sn",
        "manufacturing_date",
        "first_usage_date",
        "vendor",
        "pack_vendor",
        "fw_ver",
        "eeprom_version",
    )

    override fun matches(device: OemDevice) = device.isXiaomi()

    override fun collect(access: OemReadAccess) =
        access.files(master.map { "$XM_POWER/fg_master/$it" } + "$XM_POWER/fg_slave/batt_sn").map {
            if (it.field == "batt_sn") it.identifier() else it
        }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = emptyList()
}
