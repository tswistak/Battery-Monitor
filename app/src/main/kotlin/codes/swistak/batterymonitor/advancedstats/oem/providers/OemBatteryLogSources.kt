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
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

/** Log shapes documented by the upstream PlusPlusBattery fixtures. Values are independently classified here. */
internal object MotorolaBatteryLogSource : OemDataSource by BatteryLogSource(
    id = "motorola.battery_service_log",
    schema = "battery-service-uevent-1",
    tag = "BatteryService",
    brands = listOf("motorola", "moto"),
    parse = ::motorolaFields,
    interpretField = ::motorolaMeasurement,
)

internal object XiaomiBatteryLogSource : OemDataSource by BatteryLogSource(
    id = "xiaomi.device_statistics_log",
    schema = "device-statistics-verbose-1",
    tag = "DeviceStatisticsService",
    brands = listOf("xiaomi", "redmi", "poco"),
    parse = { message ->
        val fields = keyValueFields(message, xiaomiKeys)
        fields.takeIf { it.size >= 2 }?.let {
            LogFields(it, it["chargerType"]?.toIntOrNull() != null && isPercent(it["batteryLevel"]))
        }
    },
    interpretField = ::xiaomiMeasurement,
)

internal object OplusChargeTimeLogSource : OemDataSource by BatteryLogSource(
    id = "oplus.charge_time_log",
    schema = "charge-time-key-value-1",
    tag = "charge_time",
    brands = listOf("oplus", "oneplus", "oppo", "realme"),
    parse = { message ->
        val fields = keyValueFields(message, oplusKeys)
        fields.takeIf { "type" in it && ("soc" in it || "ui_soc" in it) }?.let {
            LogFields(it, isPercent(it["soc"]) && isPercent(it["ui_soc"]))
        }
    },
    interpretField = ::oplusMeasurement,
)

private data class LogFields(val values: Map<String, String>, val schemaMatches: Boolean)

private class BatteryLogSource(
    override val id: String,
    override val schema: String,
    private val tag: String,
    private val brands: List<String>,
    private val parse: (String) -> LogFields?,
    private val interpretField: (OemRaw) -> OemMeasurement?,
) : OemDataSource {
    private val path = "logcat / $tag"

    override fun matches(device: OemDevice) = brands.any { device.isBrand(it) }

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val output = access.log(listOf(tag))
        if (output.availability != OemAvailability.SUCCESS || output.value == null) {
            return listOf(output.copy(path = path, value = null))
        }
        val latest = output.value.lineSequence().mapNotNull { line ->
            val entry = logPrefix.matchEntire(line) ?: return@mapNotNull null
            val (epoch, fraction, entryTag, message) = entry.destructured
            if (entryTag != tag) return@mapNotNull null
            val fields = parse(message) ?: return@mapNotNull null
            val timestamp =
                epoch.toLongOrNull()?.let { it * 1000 + fraction.take(3).padEnd(3, '0').toLong() }
            timestamp to fields
        }.lastOrNull() ?: return listOf(
            output.copy(
                path = path,
                value = null,
                availability = OemAvailability.MISSING,
            ),
        )

        val (timestamp, fields) = latest
        val age = timestamp?.let { access.nowMillis - it }
        val state = when {
            !fields.schemaMatches -> OemAvailability.MALFORMED
            age == null || age !in -5_000L..300_000L -> OemAvailability.STALE
            else -> OemAvailability.SUCCESS
        }
        return fields.values.map { (key, value) ->
            output.copy(
                path = "$path / $key",
                value = value,
                availability = state,
                sourceTimestampMillis = timestamp,
            )
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.mapNotNull { item ->
        if (item.availability == OemAvailability.SUCCESS && item.sourceTimestampMillis != null) interpretField(
            item,
        )
        else null
    }
}

// The calendar form can be recognized without inventing its year or time zone. Runtime requests epoch format.
private val logPrefix = Regex(
    """\s*(?:(\d{9,11})\.(\d{3,9})|\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})\s+\d+\s+\d+\s+[VDIWEFA]\s+([\w.-]+)\s*:\s*(.+)""",
)
private val keyValue =
    Regex("""(?:^|[\s,])([A-Za-z][A-Za-z0-9_]*)=([A-Za-z0-9_+./():-]{1,128})(?=$|[\s,])""")
private val xiaomiKeys = setOf("chargerType", "batteryLevel", "totalBatteryCapacity")
private val oplusKeys = setOf(
    "type",
    "reserve_soc",
    "soc",
    "ui_soc",
    "current",
    "avg",
    "not_chg_cnt",
    "stable_cnt",
    "fcc",
    "fcc_ratio",
    "delta",
    "debug",
    "region",
    "ttf",
    "ui_ttf",
)
private val motorolaKeys = setOf(
    "TYPE",
    "NAME",
    "CHARGE_FULL",
    "CHARGE_FULL_DESIGN",
    "CYCLE_COUNT",
    "CHARGE_COUNTER",
    "VOLTAGE_NOW",
    "VOLTAGE_OCV",
    "VOLTAGE_MAX",
    "CURRENT_NOW",
    "TEMP",
    "POWER_NOW",
    "POWER_AVG",
    "TIME_TO_FULL_NOW",
    "TIME_TO_FULL_AVG",
    "TIME_TO_EMPTY_NOW",
    "TIME_TO_EMPTY_AVG",
    "CHARGE_CONTROL_LIMIT",
    "CHARGE_CONTROL_LIMIT_MAX",
    "STATUS",
    "CAPACITY",
)

private fun keyValueFields(message: String, allowed: Set<String>): Map<String, String> =
    keyValue.findAll(message).map { it.groupValues[1] to it.groupValues[2] }
        .filter { it.first in allowed }.groupBy({ it.first }, { it.second })
        .mapNotNull { (key, values) -> values.singleOrNull()?.let { key to it } }.toMap()

private fun isPercent(value: String?): Boolean = value?.toIntOrNull()?.let { it in 0..100 } == true

private val eventEntry = Regex("""\s*,\s*(?=[A-Z][A-Z_\d]*=)""")
private val eventValue = Regex("""[A-Za-z0-9_+./: -]{1,64}""")

private fun motorolaFields(message: String): LogFields? {
    if (!message.startsWith("uevent={") || !message.endsWith('}')) return null
    val values =
        message.removePrefix("uevent={").removeSuffix("}").split(eventEntry).mapNotNull { item ->
            val key = item.substringBefore('=')
            val value = item.substringAfter('=', "")
            if (!key.startsWith("POWER_SUPPLY_") || !eventValue.matches(value)) return@mapNotNull null
            val field = key.removePrefix("POWER_SUPPLY_")
            if (field in motorolaKeys) field to value else null
        }.groupBy({ it.first }, { it.second }).mapNotNull { (key, candidates) ->
            candidates.singleOrNull()?.let { "POWER_SUPPLY_$key" to it }
        }.toMap()
    if (values["POWER_SUPPLY_TYPE"] != "Battery" || values["POWER_SUPPLY_NAME"] != "battery") return null
    if (values.size <= 2) return null
    return LogFields(values, true)
}

private fun motorolaMeasurement(reading: OemRaw): OemMeasurement? {
    val key = reading.path.substringAfterLast("POWER_SUPPLY_")
    val raw = reading.value ?: return null
    val value = raw.toIntOrNull()
    return when (key) {
        "CHARGE_FULL" -> numeric(reading, "log_full_charge", value?.takeIf { it > 0 }, OemUnit.UAh)

        "CHARGE_FULL_DESIGN" -> numeric(
            reading,
            "log_design_charge",
            value?.takeIf { it > 0 },
            OemUnit.UAh,
            OemKind.METADATA,
        )

        "CHARGE_COUNTER" -> numeric(
            reading,
            "log_remaining_charge",
            value?.takeIf { it >= 0 },
            OemUnit.UAh,
        )

        "CYCLE_COUNT" -> numeric(
            reading,
            "log_cycle_count",
            value?.takeIf { it >= 0 },
            OemUnit.COUNT,
            OemKind.COUNTER,
        )

        "VOLTAGE_NOW" -> numeric(
            reading,
            "log_battery_voltage",
            value?.takeIf { it > 0 },
            OemUnit.UV,
        )

        "VOLTAGE_OCV" -> numeric(
            reading,
            "log_open_circuit_voltage",
            value?.takeIf { it > 0 },
            OemUnit.UV,
        )

        "VOLTAGE_MAX" -> numeric(
            reading,
            "log_battery_voltage_limit",
            value?.takeIf { it > 0 },
            OemUnit.UV,
            OemKind.LIMIT,
        )

        "CURRENT_NOW" -> numeric(
            reading,
            "log_battery_current",
            value?.takeIf { it != Int.MIN_VALUE },
            OemUnit.UA,
        )

        "TEMP" -> numeric(
            reading,
            "log_battery_temperature",
            value?.takeIf { it in -1000..2000 }?.div(10.0),
            OemUnit.CELSIUS,
        )

        "CAPACITY" -> numeric(
            reading,
            "log_state_of_charge",
            value?.takeIf { it in 0..100 },
            OemUnit.PERCENT,
        )

        "STATUS" -> if (raw in setOf("Charging", "Discharging", "Not charging", "Full")) {
            OemMeasurement(
                "log_charging_status",
                reading.path,
                raw,
                OemUnit.NONE,
                OemKind.STATE,
                OemScope.CHARGER,
            )
        } else null

        else -> null
    }
}

private fun xiaomiMeasurement(reading: OemRaw): OemMeasurement? {
    val value = reading.value?.toIntOrNull()
    return when (reading.path.substringAfterLast(" / ")) {
        "chargerType" -> numeric(
            reading,
            "log_charger_type",
            value?.takeIf { it >= 0 },
            OemUnit.NONE,
            OemKind.STATE,
            OemScope.CHARGER,
        )

        "batteryLevel" -> numeric(
            reading,
            "log_state_of_charge",
            value?.takeIf { it in 0..100 },
            OemUnit.PERCENT,
        )

        else -> null
    }
}

private val secondsAndClock = Regex("""(\d{1,8})\((\d{2,4}):([0-5]\d):([0-5]\d)\)""")

private fun oplusMeasurement(reading: OemRaw): OemMeasurement? {
    val value = reading.value ?: return null
    return when (val key = reading.path.substringAfterLast(" / ")) {
        "soc", "ui_soc", "reserve_soc" -> numeric(
            reading,
            "log_$key",
            value.toIntOrNull()?.takeIf { it in 0..100 },
            OemUnit.PERCENT,
        )

        "type" -> OemMeasurement(
            "log_charger_type",
            reading.path,
            value,
            OemUnit.NONE,
            OemKind.STATE,
            OemScope.CHARGER,
        )

        "ttf", "ui_ttf" -> {
            val match = secondsAndClock.matchEntire(value) ?: return null
            val (seconds, hours, minutes, remainder) = match.destructured
            val normalized = seconds.toLong()
                .takeIf { it == hours.toLong() * 3600 + minutes.toLong() * 60 + remainder.toLong() }
            numeric(
                reading,
                "log_$key",
                normalized,
                OemUnit.SECONDS,
                OemKind.ESTIMATE,
                OemScope.CHARGER,
            )
        }

        else -> null
    }
}

private fun numeric(
    reading: OemRaw,
    metric: String,
    number: Number?,
    unit: OemUnit,
    kind: OemKind = OemKind.MEASUREMENT,
    scope: OemScope = OemScope.BATTERY,
): OemMeasurement? = number?.let { OemMeasurement(metric, reading.path, it.toString(), unit, kind, scope) }
