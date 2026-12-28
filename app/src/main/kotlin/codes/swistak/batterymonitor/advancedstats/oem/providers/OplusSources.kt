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
import java.nio.ByteBuffer

private const val OPLUS = "/sys/class/oplus_chg"
private const val BATTERY = "$OPLUS/battery"
private const val COMMON = "$OPLUS/common"
private const val USB = "$OPLUS/usb"
private const val WIRELESS = "$OPLUS/wireless"
private const val BCC = "$BATTERY/bcc_parms"
private const val AGING = "$BATTERY/aging_ffc_data"

private fun OemDevice.isOplus() = isBrand("OnePlus", "OPPO", "realme", "OPlus")

internal object OplusConfigfsSource : OemDataSource {
    override val id = "oplus.configfs"
    override val schema = "configfs-with-bcc18-bcc19-1"
    private val batteryFields = listOf(
        "battery_cc",
        "battery_fcc",
        "battery_rm",
        "battery_soh",
        "design_capacity",
        "soh_report",
        "cc_report",
        "chip_soc",
        "bcc_parms",
        "charge_technology",
        "voocchg_ing",
        "ppschg_ing",
        "sub_current",
        "charge_term_current",
        "input_current_settled",
        "battery_notify_code",
        "authenticate",
        "battery_ui_cc",
        "battery_ui_soh",
        "battery_used_flag",
        "historic_soh_date",
        "gauge_vbat",
        "vbat_uv",
        "aging_ffc_data",
        "gauge_car_c",
        "batt_bal_data",
        "dual_cells_batt_health",
        "bdd_voltdiff_trend",
        "eis_current",
        "slow_chg_en",
        "ppschg_power",
    )
    private val usbFields = listOf(
        "fast_chg_type",
        "usb_status",
        "usbtemp_volt_l",
        "usbtemp_volt_r",
        "typec_cc_orientation",
        "reverse_chg_type",
        "power_role",
    )
    private val commonFields = listOf(
        "deep_dischg_counts",
        "device_power",
        "adapter_power",
        "ui_power",
        "cpa_power",
        "protocol_type",
        "slow_chg_en",
    )
    private val positiveValues =
        setOf("battery_soh", "battery_ui_soh", "soh_report", "battery_fcc", "design_capacity")

    override fun matches(device: OemDevice) = device.isOplus()

    override fun collect(access: OemReadAccess): List<OemRaw> = access.files(
        batteryFields.map {
            "$BATTERY/$it"
        } + usbFields.map { "$USB/$it" } + commonFields.map { "$COMMON/$it" } +
            listOf(
                "$WIRELESS/real_type",
                "$WIRELESS/status_keep",
            ),
    ).map { raw ->
        val field = raw.path.substringAfterLast('/')
        when {
            raw.availability != OemAvailability.SUCCESS -> raw

            raw.path == BCC && intTuple(
                raw.value.orEmpty(),
            ) == null -> raw.copy(availability = OemAvailability.MALFORMED)

            raw.path == BCC && parseBcc(
                raw.value.orEmpty(),
            ) == null -> raw.copy(availability = OemAvailability.UNSUPPORTED)

            raw.path == AGING && cellCount(
                raw.value.orEmpty(),
            ) == null -> raw.copy(availability = OemAvailability.MALFORMED)

            field in positiveValues && raw.value?.trim()?.toIntOrNull() == 0 -> raw.copy(
                availability = OemAvailability.NOT_READY,
            )

            else -> raw
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.flatMap { reading ->
        if (reading.availability != OemAvailability.SUCCESS) return@flatMap emptyList()
        val value = reading.value?.trim() ?: return@flatMap emptyList()
        val path = reading.path
        val field = path.substringAfterLast('/')
        val number = value.toIntOrNull()
        fun numeric(
            metric: String = field,
            unit: OemUnit,
            range: IntRange = 0..Int.MAX_VALUE,
            kind: OemKind = OemKind.MEASUREMENT,
            scope: OemScope = OemScope.BATTERY,
            note: String? = null,
            batteryStatistic: OemBatteryStatistic? = null,
        ) = listOfNotNull(
            number?.takeIf { it in range }?.let {
                OemMeasurement(
                    metric,
                    path,
                    it.toString(),
                    unit,
                    kind,
                    scope,
                    note = note,
                    batteryStatistic = batteryStatistic,
                )
            },
        )

        when (path) {
            BCC -> parseBcc(value)?.let { columns ->
                buildList {
                    val cells = if (columns.getOrNull(18) == 1) listOf(6) else listOf(6, 11)
                    cells.forEachIndexed { index, column ->
                        if (columns[column] in 1500..5500) add(
                            OemMeasurement(
                                "cell_voltage",
                                path,
                                columns[column].toString(),
                                OemUnit.MV,
                                scope = OemScope.CELL,
                                channel = index.toString(),
                            ),
                        )
                    }
                    if (columns[6] in 1500..5500) add(
                        OemMeasurement(
                            "bcc_gauge_current",
                            path,
                            columns[8].toString(),
                            OemUnit.MA,
                            scope = OemScope.PACK,
                            note = "Gauge sign. Legacy tuples report average current. " +
                                "The driver may retain a sample during fast charging.",
                        ),
                    )
                }
            }.orEmpty()

            AGING -> listOfNotNull(
                cellCount(value)?.let {
                    OemMeasurement("cell_count", path, it.toString(), OemUnit.COUNT, OemKind.METADATA)
                },
            )

            "$BATTERY/battery_cc" -> numeric("cycle_count", OemUnit.COUNT, kind = OemKind.COUNTER)

            "$BATTERY/battery_ui_cc", "$BATTERY/cc_report" -> numeric(
                unit = OemUnit.COUNT,
                kind = OemKind.COUNTER,
                note = "OEM-reported counter.",
            )

            "$BATTERY/battery_fcc" -> numeric(
                "reported_full_charge",
                OemUnit.MAh,
                1..Int.MAX_VALUE,
                note = "May include OEM compensation and clamping.",
            )

            "$BATTERY/battery_rm" -> numeric("remaining_charge", OemUnit.MAh)

            "$BATTERY/design_capacity" -> numeric(
                "design_charge",
                OemUnit.MAh,
                1..Int.MAX_VALUE,
                OemKind.METADATA,
                batteryStatistic = OemBatteryStatistic.DESIGN_CHARGE,
            )

            "$BATTERY/battery_soh", "$BATTERY/battery_ui_soh", "$BATTERY/soh_report" -> numeric(
                unit = OemUnit.PERCENT,
                range = 1..100,
                note = "OEM-reported health may include compensation.",
            )

            "$BATTERY/chip_soc" -> numeric("state_of_charge", OemUnit.PERCENT, 0..100)

            "$BATTERY/historic_soh_date" -> listOfNotNull(
                value.takeIf {
                    it.isNotBlank() && it !in setOf(
                        "0",
                        "unknown",
                        "unsupport",
                    )
                }?.let {
                    OemMeasurement(field, path, it, OemUnit.NONE, OemKind.METADATA)
                },
            )

            "$BATTERY/charge_technology" -> numeric(
                unit = OemUnit.NONE,
                kind = OemKind.METADATA,
                scope = OemScope.CHARGER,
                note = "Reviewed OnePlus drivers report the VOOC project ID here. The session protocol is separate.",
            )

            "$BATTERY/voocchg_ing", "$BATTERY/ppschg_ing", "$BATTERY/battery_notify_code",
            "$BATTERY/slow_chg_en", "$COMMON/slow_chg_en", "$COMMON/protocol_type",
            -> numeric(
                unit = OemUnit.NONE,
                kind = OemKind.STATE,
                scope = OemScope.CHARGER,
            )

            "$BATTERY/authenticate", "$BATTERY/battery_used_flag" -> numeric(
                unit = OemUnit.NONE,
                range = 0..1,
                kind = OemKind.STATE,
            )

            "$BATTERY/eis_current" -> if (number == 1 || number == -1) numeric(
                "eis_charging_state",
                OemUnit.NONE,
                -1..1,
                OemKind.STATE,
                OemScope.CHARGER,
            ) else emptyList()

            "$BATTERY/vbat_uv" -> numeric(
                "undervoltage_threshold",
                OemUnit.UNKNOWN,
                1..Int.MAX_VALUE,
                OemKind.LIMIT,
            )

            "$COMMON/deep_dischg_counts" -> numeric(
                "deep_discharge_count",
                OemUnit.COUNT,
                kind = OemKind.COUNTER,
            )

            "$COMMON/device_power" -> numeric(
                "device_charge_power_limit",
                OemUnit.MILLIWATTS,
                kind = OemKind.LIMIT,
                scope = OemScope.CHARGER,
            )

            "$COMMON/adapter_power", "$COMMON/ui_power", "$COMMON/cpa_power" -> numeric(
                unit = OemUnit.UNKNOWN,
                kind = OemKind.LIMIT,
                scope = OemScope.CHARGER,
            )

            "$USB/fast_chg_type", "$USB/usb_status", "$USB/typec_cc_orientation",
            "$USB/reverse_chg_type", "$USB/power_role",
            -> numeric(
                unit = OemUnit.NONE,
                kind = OemKind.STATE,
                scope = OemScope.INPUT_PORT,
            )

            "$WIRELESS/real_type" -> numeric(
                "wireless_charging_type",
                OemUnit.NONE,
                kind = OemKind.STATE,
                scope = OemScope.CHARGER,
            )

            "$WIRELESS/status_keep" -> numeric(
                "wireless_status_keep",
                OemUnit.NONE,
                kind = OemKind.STATE,
                scope = OemScope.CHARGER,
            )

            else -> emptyList()
        }
    }

    private fun intTuple(value: String): List<Int>? = value.split(',').map { it.trim().toIntOrNull() ?: return null }

    // The legacy layout reserves columns 12–13. The v2 layout adds the topology discriminator.
    private fun parseBcc(value: String): List<Int>? = intTuple(value)?.takeIf {
        val knownLayout = when (it.size) {
            18 -> it[12] == 0 && it[13] == 0
            19 -> it[18] in 0..2
            else -> false
        }
        knownLayout && it[15] in 0..1 && it[17] in 0..1
    }

    private fun cellCount(value: String): Int? = intTuple(value)?.takeIf {
        it.size >= 5 && (it.size - 5) % 2 == 0 && it[0] >= 0 && it[1] in 1..2 && it[2] == 0
    }?.get(1)
}

internal object OplusLifecycleSource : OemDataSource {
    override val id = "oplus.gauge_metadata"
    override val schema = "configfs-lifecycle-1"
    override val static = true
    private val identifiers = setOf("battery_sn", "batt_ic_sn")
    private val fields = listOf(
        "battery_type",
        "battery_chem_id",
        "battery_manu_date",
        "battery_first_usage_date",
        "gauge_type",
    )

    override fun matches(device: OemDevice) = device.isOplus()

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val requested = if (OnePlusQpnpSource.skipIdentifiers(access)) fields else fields + identifiers
        return access.files(requested.map { "$BATTERY/$it" }).map {
            if (it.path.substringAfterLast('/') in identifiers) it.copy(sensitivity = OemSensitivity.IDENTIFIER) else it
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.mapNotNull { reading ->
        if (reading.availability != OemAvailability.SUCCESS || reading.sensitivity == OemSensitivity.IDENTIFIER) {
            return@mapNotNull null
        }
        val field = reading.path.substringAfterLast('/')
        if (field !in fields) return@mapNotNull null
        val value = reading.value?.trim()?.takeIf {
            it.isNotBlank() && it.lowercase() !in setOf("unknown", "unsupport", "unsupported")
        } ?: return@mapNotNull null
        if (field != "gauge_type" && value == "0") return@mapNotNull null
        OemMeasurement(field, reading.path, value, OemUnit.NONE, OemKind.METADATA)
    }
}

internal object OplusBatteryLogSource : OemDataSource {
    override val id = "oplus.battery_log"
    override val schema = "named-monitor-csv-1"
    private const val HEAD = "$BATTERY/battery_log_head"
    private const val CONTENT = "$BATTERY/battery_log_content"
    private val required = setOf("batt_soc", "vbat_mv", "ibat_ma")
    private val headerToken = Regex("[A-Za-z0-9_()./ -]{1,72}")
    private val identifierToken =
        Regex("(?:^|[_ ()/-])(?:sn|serial|barcode)(?:$|[_ ()/-])", RegexOption.IGNORE_CASE)

    override fun matches(device: OemDevice) = device.isOplus()

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val header =
            access.files(listOf(HEAD), multiline = true).singleOrNull() ?: return emptyList()
        val head = header.value
        if (head == null || header.availability != OemAvailability.SUCCESS) return listOf(header)
        val names = parseHeader(head)
            ?: return listOf(header.copy(availability = OemAvailability.UNSUPPORTED))
        val record =
            access.files(listOf(CONTENT), multiline = true).singleOrNull() ?: return listOf(header)
        val content = record.value
        if (content == null || record.availability != OemAvailability.SUCCESS) {
            return listOf(
                header,
                record.copy(sensitivity = if (content == null) record.sensitivity else OemSensitivity.IDENTIFIER),
            )
        }
        val confirmation = access.files(listOf(HEAD), multiline = true).singleOrNull()
        val availability = when {
            confirmation?.availability != OemAvailability.SUCCESS -> OemAvailability.FAILED
            confirmation.value?.trim() != head.trim() -> OemAvailability.MALFORMED
            parse(head, content) == null -> OemAvailability.MALFORMED
            else -> OemAvailability.SUCCESS
        }
        val sensitivity =
            if (availability != OemAvailability.SUCCESS || names.any(identifierToken::containsMatchIn)) {
                OemSensitivity.IDENTIFIER
            } else OemSensitivity.RAW
        return listOf(header, record.copy(availability = availability, sensitivity = sensitivity))
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> {
        val header =
            raw.firstOrNull { it.path == HEAD && it.availability == OemAvailability.SUCCESS }?.value
                ?: return emptyList()
        val content =
            raw.firstOrNull { it.path == CONTENT && it.availability == OemAvailability.SUCCESS }?.value
                ?: return emptyList()
        val fields = parse(header, content) ?: return emptyList()
        return buildList {
            fun number(
                field: String,
                metric: String,
                unit: OemUnit,
                range: IntRange = 0..Int.MAX_VALUE,
                kind: OemKind = OemKind.MEASUREMENT,
                scope: OemScope = OemScope.BATTERY,
            ) {
                val value = fields[field]?.toIntOrNull()?.takeIf { it in range } ?: return
                add(
                    OemMeasurement(
                        metric,
                        CONTENT,
                        value.toString(),
                        unit,
                        kind,
                        scope,
                        note = "Battery log field: $field",
                    ),
                )
            }
            number("vbat_mv", "gauge_voltage", OemUnit.MV, 1..Int.MAX_VALUE)
            number("vbat_min_mv", "minimum_gauge_voltage", OemUnit.MV, 1..Int.MAX_VALUE)
            number("ibat_ma", "gauge_current", OemUnit.MA, -100_000..100_000)
            number("batt_soc", "state_of_charge", OemUnit.PERCENT, 0..100)
            number("ui_soc", "ui_state_of_charge", OemUnit.PERCENT, 0..100)
            number("smooth_soc", "smoothed_state_of_charge", OemUnit.PERCENT, 0..100)
            number("batt_soh", "gauge_soh", OemUnit.PERCENT, 1..100)
            number("batt_rm", "remaining_charge", OemUnit.MAh)
            number("batt_fcc", "reported_full_charge", OemUnit.MAh, 1..Int.MAX_VALUE)
            number(
                "wired_online",
                "wired_online",
                OemUnit.NONE,
                0..1,
                OemKind.STATE,
                OemScope.INPUT_PORT,
            )
            number(
                "charge_type",
                "charging_type",
                OemUnit.NONE,
                kind = OemKind.STATE,
                scope = OemScope.CHARGER,
            )
            number(
                "notify_code",
                "notify_code",
                OemUnit.NONE,
                kind = OemKind.STATE,
                scope = OemScope.CHARGER,
            )
            number(
                "wired_ibus_ma",
                "input_current",
                OemUnit.MA,
                -100_000..100_000,
                scope = OemScope.INPUT_PORT,
            )
            number("wired_vbus_mv", "input_voltage", OemUnit.MV, scope = OemScope.INPUT_PORT)
            number(
                "fv_mv",
                "float_voltage_limit",
                OemUnit.MV,
                kind = OemKind.LIMIT,
                scope = OemScope.CHARGER,
            )
            number(
                "fcc_ma",
                "fast_charge_current_limit",
                OemUnit.MA,
                kind = OemKind.LIMIT,
                scope = OemScope.CHARGER,
            )
            number(
                "wired_icl_ma",
                "input_current_limit",
                OemUnit.MA,
                kind = OemKind.LIMIT,
                scope = OemScope.INPUT_PORT,
            )
        }
    }

    private fun parse(head: String, content: String): Map<String, String>? {
        // Vendor getters concatenate module columns, beginning with an empty column on monitor-only builds.
        if (content.trim().lineSequence().count() != 1) return null
        val names = parseHeader(head) ?: return null
        val values = content.trim().split(',').map(String::trim)
        if (names.size != values.size || (
                names.first().isEmpty() && values.first()
                    .isNotEmpty()
                )
        ) return null
        return names.zip(values).filter { (name, _) -> name.isNotEmpty() }.toMap()
    }

    private fun parseHeader(head: String): List<String>? {
        if (head.trim().lineSequence().count() != 1) return null
        val names = head.trim().split(',').map(String::trim)
        val columns = if (names.first().isEmpty()) names.drop(1) else names
        if (columns.size > 256 || columns.any { !headerToken.matches(it) }) return null
        if (columns.distinct().size != columns.size || !columns.containsAll(required)) return null
        return names
    }
}

internal object OplusTermCoefficientSource : OemDataSource {
    override val id = "oplus.term_coeff"
    override val schema = "be32-triplets-1"
    override val static = true
    private const val GAUGE = "/proc/device-tree/soc/oplus,mms_gauge"
    private const val FIELD = "deep_spec,term_coeff"
    private val batteryType = Regex("[A-Za-z0-9_.,+-]{1,64}")

    override fun matches(device: OemDevice) = device.isOplus()

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val variant = access.files(listOf("$BATTERY/battery_type")).singleOrNull()?.value?.trim()
            ?.takeIf { it != "." && it != ".." && batteryType.matches(it) }
        val candidates = buildList {
            if (variant != null) add(access.binary("$GAUGE/$variant/$FIELD"))
            if (none { it.availability == OemAvailability.SUCCESS }) add(access.binary("$GAUGE/$FIELD"))
        }
        return candidates.map { raw ->
            if (raw.availability == OemAvailability.SUCCESS && decode(raw.value.orEmpty()) == null) {
                raw.copy(availability = OemAvailability.MALFORMED)
            } else raw
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.flatMap { reading ->
        if (reading.availability != OemAvailability.SUCCESS) return@flatMap emptyList()
        val coefficients = decode(reading.value.orEmpty()) ?: return@flatMap emptyList()
        coefficients.mapIndexed { index, value ->
            val field =
                listOf("threshold", "full_charge_coefficient", "health_coefficient")[index % 3]
            OemMeasurement(
                field,
                reading.path,
                value.toString(),
                kind = OemKind.MODEL,
                channel = (index / 3).toString(),
                sensitivity = OemSensitivity.RAW,
            )
        }
    }

    private fun decode(hex: String): List<Int>? {
        val normalized = hex.filterNot(Char::isWhitespace)
        if (normalized.isEmpty() || normalized.length > 3072 || normalized.length % 24 != 0) return null
        val bytes =
            normalized.chunked(2).map { (it.toIntOrNull(16) ?: return null).toByte() }.toByteArray()
        val buffer = ByteBuffer.wrap(bytes)
        return List(bytes.size / Int.SIZE_BYTES) { buffer.int }
    }
}
