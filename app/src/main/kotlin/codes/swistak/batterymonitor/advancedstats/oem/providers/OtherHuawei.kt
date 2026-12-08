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

private const val COUL = "/sys/class/hw_power/coul/coul_data"
private const val GAUGE_HEADER = "$COUL/gaugelog_head"
private const val GAUGE_ROW = "$COUL/gaugelog"
private const val SOH = "/sys/class/hw_power/soh/soh_data"
private const val POWER_SUPPLY = "/sys/class/power_supply"
private const val DPM = "/sys/kernel/debug/dpm_hwmon/dpm_debug"
private val whitespace = Regex("""\s+""")
private val gaugeContract =
    setOf("ss_VOL", "ss_CUR", "ss_ufSOC", "ss_SOC", "ss_RM", "ss_FCC", "Qmax")
private val bciFields = listOf(
    "present",
    "cycle_count",
    "charge_full",
    "charge_full_design",
    "charge_now",
    "capacity_fcc",
    "capacity_rm",
    "limit_fcc",
    "bat_qmax",
    "brand",
    "capacity_dec",
    "fcp_status",
    "scp_status",
)

internal object OtherHuaweiKirin980Source : OemDataSource {
    override val id = "huawei_kirin980_bci"
    const val GAUGE_IDENTITY_PATH = GAUGE_HEADER

    fun currentMicroAmps(milliAmps: Long): Long? =
        milliAmps.takeIf { it in (Int.MIN_VALUE.toLong() + 1)..Int.MAX_VALUE }?.times(1_000)

    override fun matches(device: OemDevice) = device.isBrand("huawei", "honor") && (
        device.matchesHardware(
            "kirin980",
            "hi3680",
            "hisi_kirin980",
            "kirin980-hikey",
        ) || listOf(device.model, device.device, device.product).any {
            it.equals("EVR", ignoreCase = true) || it.startsWith(
                "EVR-",
                ignoreCase = true,
            )
        }
        )

    override fun collect(access: OemReadAccess): List<OemRaw> = buildList {
        val header = access.files(listOf(GAUGE_HEADER))
        val headerText = header.firstOrNull()?.successValue()
        val headerValid = huaweiGaugeColumns(headerText) != null
        addAll(
            header.map {
                if (it.availability == OemAvailability.SUCCESS &&
                    !headerValid
                ) it.copy(availability = OemAvailability.MALFORMED)
                else it
            },
        )
        val gauge = access.files(
            listOf(
                GAUGE_ROW,
                "$COUL/real_soc",
                "$COUL/rbatt",
                "$COUL/battery_brand_name",
                "$COUL/battery_id_voltage",
                "$COUL/abs_cc",
            ),
        )
        addAll(
            gauge.map {
                if (it.path == GAUGE_ROW && headerValid && it.availability == OemAvailability.SUCCESS &&
                    parseHuaweiGauge(
                        headerText,
                        it.value,
                    ) == null
                ) it.copy(availability = OemAvailability.MALFORMED)
                else it
            },
        )
        val supplyNames = access.entries(POWER_SUPPLY)
        val batteryNames =
            listOf("Battery", "battery").filter { supplyNames.isEmpty() || it in supplyNames }
        addAll(access.files(batteryNames.flatMap { name -> bciFields.map { "$POWER_SUPPLY/$name/$it" } }))
        addAll(access.binaries(listOf("$SOH/acr_raw", "$SOH/dcr_raw")))
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = buildList {
        val values = raw.mapNotNull { item -> item.successValue()?.let { item.path to it } }.toMap()
        val header = values[GAUGE_HEADER]
        if (huaweiGaugeColumns(header) == null) return@buildList
        // The Coul driver reuses zero as the result for an absent battery.
        val present =
            values["$POWER_SUPPLY/Battery/present"] ?: values["$POWER_SUPPLY/battery/present"]
        val batteryAbsent = present == "0"
        val gauge = parseHuaweiGauge(header, values[GAUGE_ROW])
        if (gauge != null && !batteryAbsent) {
            gauge.forEach { (field, value) -> gaugeMeasurement(field, value)?.let(::add) }
        }
        raw.forEach { item ->
            val value = item.successValue() ?: return@forEach
            val measurement = if (item.path.startsWith("$POWER_SUPPLY/")) bciMeasurement(
                item.path,
                value,
                present,
            )
            else when (item.path) {
                "$COUL/real_soc" -> if (!batteryAbsent) huaweiNumber(
                    item.path,
                    value,
                    "gauge_raw_soc",
                    OemUnit.PERCENT,
                    OemKind.ESTIMATE,
                    0L..100,
                ) else null

                "$COUL/rbatt" -> huaweiNumber(
                    item.path,
                    value,
                    "modeled_battery_resistance",
                    OemUnit.MILLI_OHM,
                    OemKind.MODEL,
                    1L..Int.MAX_VALUE,
                )

                "$COUL/battery_id_voltage" -> huaweiNumber(
                    item.path,
                    value,
                    "battery_id_voltage",
                    OemUnit.MV,
                    OemKind.METADATA,
                    1L..Int.MAX_VALUE,
                )

                "$COUL/abs_cc" -> huaweiNumber(
                    item.path,
                    value,
                    "accumulated_charge",
                    OemUnit.MAh,
                    OemKind.COUNTER,
                )

                "$COUL/battery_brand_name" -> OemMeasurement(
                    "battery_brand",
                    item.path,
                    value,
                    OemUnit.NONE,
                    OemKind.METADATA,
                )

                else -> null
            }
            measurement?.let(::add)
        }
    }
}

private fun huaweiGaugeColumns(header: String?): List<String>? {
    if (header.isNullOrBlank()) return null
    val columns = header.trim().split(whitespace)
    return columns.takeIf {
        columns.size == columns.toSet().size && columns.containsAll(
            gaugeContract,
        )
    }
}

internal fun parseHuaweiGauge(header: String?, row: String?): Map<String, String>? {
    if (row.isNullOrBlank()) return null
    val columns = huaweiGaugeColumns(header) ?: return null
    val fields = row.trim().split(whitespace)
    if (columns.size != fields.size) return null
    val values = columns.zip(fields).toMap()
    return values.takeIf { data -> gaugeContract.all { data[it]?.toLongOrNull() != null } }
}

private fun gaugeMeasurement(field: String, value: String): OemMeasurement? = when (field) {
    "ss_VOL" -> huaweiNumber(GAUGE_ROW, value, "voltage", OemUnit.MV, range = 1L..Int.MAX_VALUE)

    "ss_CUR" -> value.toLongOrNull()?.let(OtherHuaweiKirin980Source::currentMicroAmps)?.let {
        OemMeasurement("current_now", GAUGE_ROW, it.toString(), OemUnit.UA)
    }

    "Temp" -> huaweiNumber(GAUGE_ROW, value, "temperature", OemUnit.CELSIUS)

    "ss_ufSOC" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "gauge_unfiltered_soc",
        OemUnit.PERCENT,
        OemKind.ESTIMATE,
        0L..100,
    )

    "ss_SOC" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "gauge_soc",
        OemUnit.PERCENT,
        OemKind.ESTIMATE,
        0L..100,
    )

    "SOC" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "filtered_soc",
        OemUnit.PERCENT,
        OemKind.ESTIMATE,
        0L..100,
    )

    "ss_RM" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "gauge_remaining_charge",
        OemUnit.MAh,
        OemKind.ESTIMATE,
        0L..Int.MAX_VALUE,
    )

    "ss_FCC" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "gauge_full_charge",
        OemUnit.MAh,
        OemKind.ESTIMATE,
        1L..Int.MAX_VALUE,
    )

    "Qmax" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "gauge_qmax",
        OemUnit.MAh,
        OemKind.ESTIMATE,
        1L..Int.MAX_VALUE,
    )

    "ss_UUC" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "gauge_unusable_charge",
        OemUnit.MAh,
        OemKind.ESTIMATE,
        0L..Int.MAX_VALUE,
    )

    "ss_CC" -> huaweiNumber(GAUGE_ROW, value, "gauge_coulomb_counter", OemUnit.MAh, OemKind.COUNTER)

    "ss_dRC" -> huaweiNumber(GAUGE_ROW, value, "gauge_delta_charge", OemUnit.MAh, OemKind.MODEL)

    "ss_OCV" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "open_circuit_voltage",
        OemUnit.UV,
        range = 1L..Int.MAX_VALUE,
    )

    "rbatt" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "modeled_battery_resistance",
        OemUnit.MILLI_OHM,
        OemKind.MODEL,
        1L..Int.MAX_VALUE,
    )

    "fcc" -> huaweiNumber(
        GAUGE_ROW,
        value,
        "gauge_full_charge_limit",
        OemUnit.MAh,
        OemKind.LIMIT,
        1L..Int.MAX_VALUE,
    )

    else -> null
}

private fun bciMeasurement(path: String, value: String, present: String?): OemMeasurement? {
    val field = path.substringAfterLast('/')
    if (field == "fcp_status" || field == "scp_status") return huaweiNumber(
        path,
        value,
        field,
        OemUnit.NONE,
        OemKind.STATE,
        0L..1,
        OemScope.CHARGER,
    )
    if (present == "0") return null
    return when (field) {
        "cycle_count" -> huaweiNumber(
            path,
            value,
            field,
            OemUnit.COUNT,
            OemKind.COUNTER,
            0L..Int.MAX_VALUE,
        )?.takeIf { it.value != "0" || present == "1" }
            ?.copy(batteryStatistic = OemBatteryStatistic.CYCLE_COUNT)

        "charge_full" -> huaweiNumber(
            path,
            value,
            field,
            OemUnit.MAh,
            OemKind.ESTIMATE,
            1L..Int.MAX_VALUE,
        )?.copy(batteryStatistic = OemBatteryStatistic.FULL_CHARGE)

        "charge_full_design" -> huaweiNumber(
            path,
            value,
            field,
            OemUnit.MAh,
            OemKind.METADATA,
            1L..Int.MAX_VALUE,
        )?.copy(batteryStatistic = OemBatteryStatistic.DESIGN_CHARGE)

        "charge_now" -> huaweiNumber(
            path,
            value,
            "charge_remaining",
            OemUnit.MAh,
            OemKind.ESTIMATE,
            0L..Int.MAX_VALUE,
        )?.takeIf { it.value != "0" || present == "1" }

        "limit_fcc" -> huaweiNumber(
            path,
            value,
            "gauge_full_charge_limit",
            OemUnit.MAh,
            OemKind.LIMIT,
            1L..Int.MAX_VALUE,
        )

        "bat_qmax" -> huaweiNumber(
            path,
            value,
            "gauge_qmax_candidate",
            OemUnit.MAh,
            OemKind.ESTIMATE,
            1L..Int.MAX_VALUE,
        )?.copy(note = "The driver can substitute nominal capacity before learning Qmax.")

        "brand" -> OemMeasurement("battery_brand", path, value, OemUnit.NONE, OemKind.METADATA)

        else -> null
    }
}

private fun huaweiNumber(
    path: String,
    value: String,
    metric: String,
    unit: OemUnit,
    kind: OemKind = OemKind.MEASUREMENT,
    range: LongRange = Int.MIN_VALUE.toLong()..Int.MAX_VALUE,
    scope: OemScope = OemScope.BATTERY,
): OemMeasurement? = value.toLongOrNull()?.takeIf { it in range }?.let {
    OemMeasurement(metric, path, it.toString(), unit, kind, scope)
}

internal object OtherHuaweiDpmSource : OemDataSource {
    override val id = "huawei_kirin9000_dpm"
    private val counters = setOf("DSS", "VDEC", "VENC", "ISP", "DMSS", "GPU", "NPU")

    override fun matches(device: OemDevice) = device.isBrand("huawei", "honor") && (
        device.matchesHardware(
            "kirin9000",
            "hi3690",
            "baltimore",
        ) || listOf(device.model, device.device, device.product).any {
            it.equals(
                "NOH-AN00",
                true,
            )
        }
        )

    override fun collect(access: OemReadAccess) = access.files(listOf(DPM), multiline = true)

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> {
        val record = raw.firstOrNull { it.path == DPM }?.successValue() ?: return emptyList()
        val fields = record.lineSequence().mapNotNull { line ->
            val parts = line.split(':', limit = 2)
            if (parts.size == 2) parts[0].trim() to parts[1].trim() else null
        }.toList()
        if (fields.count { it.first == "g_dpm_report_enabled" && it.second == "1" } != 1) return emptyList()
        return fields.filter { it.first in counters }.groupBy({ it.first }, { it.second })
            .mapNotNull { (component, values) ->
                // Zero is also returned when a module is not registered, with no validity bit.
                val value = values.singleOrNull()?.toULongOrNull()?.takeIf { it > 0uL }
                    ?: return@mapNotNull null
                OemMeasurement(
                    "dpm_energy_counter",
                    DPM,
                    value.toString(),
                    OemUnit.UNKNOWN,
                    OemKind.COUNTER,
                    OemScope.COMPONENT,
                    component,
                    "Hardware accumulator scale and epoch are unconfirmed.",
                )
            }
    }
}
