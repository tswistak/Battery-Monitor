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
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** sec_battery_sysfs.c and max77705_fuelgauge.c in the reviewed Samsung d2s tree. */
internal object SamsungBatterySource : OemDataSource {
    override val id = "samsung.sec_battery"
    override val schema = "sec-battery-cisd-1"

    private const val BASE = "/sys/class/power_supply/battery"
    private val temperatures = mapOf(
        "usb_temp" to OemScope.INPUT_PORT,
        "chg_temp" to OemScope.CHARGER,
        "slave_chg_temp" to OemScope.CHARGER,
        "batt_wpc_temp" to OemScope.CHARGER,
    )
    private val rawOnly = setOf(
        "fg_fullcapnom",
        "cisd_data",
        "cisd_data_json",
        "cisd_wc_data_json",
        "cisd_power_data_json",
    )
    private val fields = rawOnly + setOf(
        "fg_asoc",
        "fg_cycle",
        "battery_cycle",
        "cisd_wire_count",
        "cisd_wc_data",
        "cisd_power_data",
        "batt_current_ua_now",
        "hv_charger_status",
        "hv_wc_charger_status",
        "wc_status",
    )
    private val whitespace = Regex("\\s+")
    private val padClass = Regex("0x[0-9a-fA-F]{2}")

    override fun matches(device: OemDevice) = device.isBrand("samsung") && !SamsungSc27xxSource.matches(device)

    override fun collect(access: OemReadAccess): List<OemRaw> =
        access.files((fields + configuredThermistors(access)).map { "$BASE/$it" }).map { reading ->
            val field = reading.path.substringAfterLast('/')
            val parsed = reading.value?.trim()
            when {
                reading.availability != OemAvailability.SUCCESS || parsed == null || field in rawOnly -> reading

                field == "cisd_wc_data" || field == "cisd_power_data" -> {
                    if (bucketCounts(
                            field,
                            parsed,
                        ) == null
                    ) reading.copy(availability = OemAvailability.MALFORMED)
                    else reading
                }

                parsed.toLongOrNull() == null -> reading.copy(availability = OemAvailability.MALFORMED)

                field in temperatures && parsed.toLong() in setOf(0L, 300L) -> reading.copy(
                    availability = OemAvailability.NOT_READY,
                )

                field == "fg_asoc" && parsed.toLong() <= 0L -> reading.copy(availability = OemAvailability.NOT_READY)

                field == "batt_current_ua_now" && parsed.toLong() == -1L -> reading.copy(
                    availability = OemAvailability.NOT_READY,
                )

                else -> reading
            }
        }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> =
        raw.successfulReadings().flatMap { (path, value) ->
            val field = path.substringAfterLast('/')
            val numeric = value.toLongOrNull()
            val temperatureScope = temperatures[field]
            when {
                temperatureScope != null && numeric != null && numeric in -1000L..2000L && numeric !in setOf(
                    0L,
                    300L,
                ) -> listOf(
                    OemMeasurement(
                        field,
                        path,
                        (numeric / 10.0).toString(),
                        OemUnit.CELSIUS,
                        scope = temperatureScope,
                    ),
                )

                field == "cisd_wc_data" || field == "cisd_power_data" -> bucketCounts(
                    field,
                    value,
                ).orEmpty().map { (bucket, count) ->
                    val metric =
                        if (field == "cisd_wc_data") "wireless_pad_class_count" else "charger_power_bucket_count"
                    OemMeasurement(
                        metric,
                        path,
                        count.toString(),
                        OemUnit.COUNT,
                        OemKind.COUNTER,
                        OemScope.CHARGER,
                        bucket,
                    )
                }

                field == "fg_asoc" && numeric != null && numeric in 1L..200L -> listOf(
                    OemMeasurement(
                        "samsung_gauge_asoc",
                        path,
                        value,
                        OemUnit.PERCENT,
                        OemKind.ESTIMATE,
                        note = "Fuel-gauge aging indicator",
                    ),
                )

                field in setOf(
                    "fg_cycle",
                    "battery_cycle",
                    "cisd_wire_count",
                ) && numeric != null && numeric >= 0L -> listOf(
                    OemMeasurement("samsung_$field", path, value, OemUnit.COUNT, OemKind.COUNTER),
                )

                field == "batt_current_ua_now" && numeric != null && numeric != -1L -> listOf(
                    OemMeasurement("samsung_gauge_current", path, value, OemUnit.UA),
                )

                field in setOf(
                    "hv_charger_status",
                    "hv_wc_charger_status",
                    "wc_status",
                ) && numeric != null && numeric >= 0L -> listOf(
                    OemMeasurement(
                        field,
                        path,
                        value,
                        OemUnit.NONE,
                        OemKind.STATE,
                        OemScope.CHARGER,
                        note = "Samsung charger class code",
                    ),
                )

                else -> emptyList()
            }
        }

    // The reviewed ADC helper dereferences its configured table. The sysfs attribute itself is unconditional.
    private fun configuredThermistors(access: OemReadAccess): List<String> {
        val roots = listOf("$BASE/device/of_node", "/sys/firmware/devicetree/base/battery")
        val bindings = roots.map { path -> path to access.entries(path).toSet() }
        return temperatures.keys.filter { field ->
            val prefix = when (field) {
                "slave_chg_temp" -> "slave_chg"
                "batt_wpc_temp" -> "wpc"
                else -> field.removeSuffix("_temp")
            }
            val thermalSource = "battery,${prefix.removeSuffix("_chg")}_thermal_source"
            bindings.any { (path, names) ->
                thermalSource in names && "battery,${prefix}_temp_table_adc" in names &&
                    "battery,${prefix}_temp_table_data" in names &&
                    access.binary(
                        "$path/$thermalSource",
                    ).let {
                        it.availability == OemAvailability.SUCCESS && it.value == "00000002"
                    }
            }
        }
    }

    private fun bucketCounts(field: String, value: String): Map<String, Long>? {
        val tokens = value.split(whitespace)
        val expected = tokens.first().toIntOrNull() ?: return null
        if (expected !in 0..128 || tokens.size != expected + 1) return null
        val counts = linkedMapOf<String, Long>()
        for (pair in tokens.drop(1)) {
            val key = pair.substringBefore(':')
            val count =
                pair.substringAfter(':', "").toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val validKey = if (field == "cisd_wc_data") padClass.matches(key) else key.toIntOrNull()
                ?.let { it >= 0 } == true
            if (!validKey || counts.put(key.lowercase(), count) != null) return null
        }
        return counts
    }
}

/** DischargeLevelData.setCycle defines the divisor. Preserve each framework array index. */
internal object SamsungFrameworkSource : OemDataSource {
    override val id = "samsung.battery_service"
    override val schema = "saved-battery-pack-array-1"
    override val frameworkDump = true

    private val fields = setOf(
        "mSavedBatteryAsoc",
        "mSavedBatteryUsage",
        "mSavedBatteryBsoh",
        "mSavedBatteryFirstUseDate",
        "battery FirstUseDate",
        "LLB MAN",
        "LLB CAL",
    )

    override fun matches(device: OemDevice) = device.isBrand("samsung")

    override fun collect(access: OemReadAccess): List<OemRaw> = access.batteryDump(fields).map { reading ->
        val value = reading.value
        if (reading.availability != OemAvailability.SUCCESS || value == null) reading
        else if (reading.path.substringAfterLast(" / ") in llbMetrics) {
            if (firstUseDate(value.trim()) == null) reading.copy(availability = OemAvailability.MALFORMED)
            else reading
        } else if (packValues(value) == null) reading.copy(availability = OemAvailability.MALFORMED)
        else reading
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> =
        raw.successfulReadings().flatMap { (path, rawValue) ->
            val field = path.substringAfterLast(" / ")
            val llbMetric = llbMetrics[field]
            if (llbMetric != null) return@flatMap llbDate(path, rawValue, llbMetric)
            val entries = packValues(rawValue) ?: return@flatMap emptyList()
            entries.mapIndexedNotNull { index, value ->
                val channel = packChannel(rawValue, entries.size, index)

                fun pack(metric: String, formatted: String, unit: OemUnit, kind: OemKind) =
                    OemMeasurement(metric, path, formatted, unit, kind, OemScope.PACK, channel)

                when (field) {
                    "mSavedBatteryAsoc", "mSavedBatteryBsoh" -> value.toBigDecimalOrNull()
                        ?.takeIf { it.signum() > 0 && it <= 100.toBigDecimal() }?.let {
                            val metric =
                                if (field == "mSavedBatteryAsoc") "samsung_saved_asoc" else "samsung_saved_bsoh"
                            pack(metric, value, OemUnit.PERCENT, OemKind.ESTIMATE)
                        }

                    "mSavedBatteryUsage" -> value.toLongOrNull()?.takeIf { it >= 0L }?.let {
                        val cycles =
                            it.toBigDecimal().movePointLeft(2).stripTrailingZeros().toPlainString()
                        pack("equivalent_discharge_cycles", cycles, OemUnit.COUNT, OemKind.ESTIMATE)
                    }

                    "mSavedBatteryFirstUseDate", "battery FirstUseDate" -> firstUseDate(value)?.let {
                        pack("first_use_date", it, OemUnit.NONE, OemKind.METADATA)
                    }

                    else -> null
                }
            }
        }

    private fun packChannel(raw: String, size: Int, index: Int): String? =
        if (size > 1 || raw.startsWith('[')) index.toString() else null

    private val llbMetrics = mapOf("LLB MAN" to "samsung_llb_man", "LLB CAL" to "samsung_llb_cal")

    private fun llbDate(path: String, raw: String, metric: String) = listOfNotNull(
        firstUseDate(raw)?.let {
            OemMeasurement(metric, path, it, OemUnit.NONE, OemKind.METADATA)
        },
    )

    private fun packValues(raw: String): List<String>? = when {
        raw.startsWith('[') && raw.endsWith(']') -> raw.substring(1, raw.lastIndex).split(',')
            .map(String::trim).takeIf { it.size <= 16 && it.any(String::isNotEmpty) }

        raw.none { it in "[]," } -> listOf(raw)

        else -> null
    }

    private fun firstUseDate(raw: String): String? {
        if (raw.length != 8 || raw.any { it !in '0'..'9' }) return null
        return runCatching { LocalDate.parse(raw, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull()
            ?.takeIf { it.year >= 1970 }?.toString()
    }
}

/** Samsung gta8wifi uses SC27xx properties with vendor semantics under standard names. */
internal object SamsungSc27xxSource : OemDataSource {
    override val id = "samsung.sc27xx_fgu"
    override val schema = "gta8wifi-sc27xx-1"

    private const val BASE = "/sys/class/power_supply/sc27xx-fgu"
    private val fields = listOf(
        "energy_full_design",
        "energy_now",
        "voltage_ocv",
        "voltage_avg",
        "current_avg",
        "voltage_boot",
    )

    override fun matches(device: OemDevice) = device.isBrand("samsung") && device.matchesHardware("gta8wifi", "SM-X200")

    override fun collect(access: OemReadAccess): List<OemRaw> =
        access.files(fields.map { "$BASE/$it" }).map { reading ->
            val number = reading.value?.trim()?.toIntOrNull()
            when {
                reading.availability != OemAvailability.SUCCESS -> reading

                number == null -> reading.copy(availability = OemAvailability.MALFORMED)

                number == 0 && reading.path.substringAfterLast('/') in setOf(
                    "energy_full_design",
                    "voltage_boot",
                ) -> reading.copy(availability = OemAvailability.NOT_READY)

                else -> reading
            }
        }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> =
        raw.successfulReadings().mapNotNull { (path, value) ->
            val number = value.toIntOrNull() ?: return@mapNotNull null
            when (path.substringAfterLast('/')) {
                "energy_full_design" -> if (number > 0) OemMeasurement(
                    "design_charge",
                    path,
                    value,
                    OemUnit.UAh,
                    batteryStatistic = OemBatteryStatistic.DESIGN_CHARGE,
                ) else null

                "energy_now" -> OemMeasurement(
                    "sc27xx_coulomb_accumulator",
                    path,
                    value,
                    OemUnit.UAh,
                    OemKind.COUNTER,
                )

                "voltage_ocv" -> if (number > 0) OemMeasurement(
                    "open_circuit_voltage",
                    path,
                    value,
                    OemUnit.UV,
                    OemKind.ESTIMATE,
                ) else null

                "voltage_avg" -> if (number > 0) OemMeasurement(
                    "average_battery_voltage",
                    path,
                    value,
                    OemUnit.UV,
                ) else null

                "current_avg" -> OemMeasurement("sc27xx_average_current", path, value, OemUnit.UA)

                "voltage_boot" -> if (number > 0) OemMeasurement(
                    "boot_open_circuit_voltage",
                    path,
                    value,
                    OemUnit.UV,
                    OemKind.ESTIMATE,
                ) else null

                else -> null
            }
        }
}

private fun List<OemRaw>.successfulReadings(): List<Pair<String, String>> = mapNotNull { reading ->
    reading.value?.trim()?.takeIf { reading.availability == OemAvailability.SUCCESS }
        ?.let { reading.path to it }
}
