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

private const val BATTERY = "/sys/class/power_supply/battery"
private const val GAUGE = "/sys/class/power_supply/maxfg"

internal fun OemDevice.hasPixelBattery() = isBrand("Google") && (
    model.startsWith("Pixel", ignoreCase = true) || matchesHardware(
        "gs101",
        "gs201",
        "zuma",
        "zumapro",
        "lga",
        "malibu",
    )
    )

/** google_battery and the MAX17x0x / MAX77779 supplies. */
internal object PixelBatterySource : OemDataSource {
    override val id = "pixel.google_battery"
    override val schema = "google-battery-1"

    private val batteryFields = listOf(
        "health_index",
        "health_capacity_index",
        "health_impedance_index",
        "health_status",
        "health_index_stats",
        "health_get_cal_state",
        "health_indi_cap",
        "health_safety_margin",
        "resistance",
        "resistance_avg",
        "cycle_counts",
        "charge_full_estimate",
        "charge_stats",
        "charge_details",
        "charge_deadline",
        "charge_stage",
        "charge_limit",
        "ttf_stats",
        "ttf_details",
        "swelling_data",
        "power_metrics_current",
        "power_metrics_power",
        "power_metrics_interval",
        "power_metrics_polling_rate",
    )

    // The audited MAX drivers drop I2C failures for several electrical properties. Their
    // status and present getters can start learning or model reload, so avoid both as probes.
    private val gaugeFields = listOf("act_impedance", "charge_counter", "cycle_count")
    private val resistances = setOf("resistance", "resistance_avg", "act_impedance")
    private val stageNames = setOf("Inactive", "Disabled", "Enabled", "Active", "Done")
    private val swellingRow = Regex("""(-?\d+)/(\d+)\s+(\d+)\s+(\d+)""")
    private val metricsFields = setOf("power_metrics_current", "power_metrics_power")
    private val sessionSummary = Regex(
        """A:\s*([A-Za-z0-9_+./ -]{1,48}),\s*\d+,\d+,\d+""",
    )

    override fun matches(device: OemDevice) = device.hasPixelBattery()

    override fun collect(access: OemReadAccess): List<OemRaw> = access.files(
        batteryFields.map { "$BATTERY/$it" } + gaugeFields.map { "$GAUGE/$it" } +
            if (access.device.matchesHardware("oriole", "raven", "bluejay")) {
                listOf("$GAUGE/time_to_empty_avg")
            } else emptyList(),
        multiline = true,
    ).map(::classify)

    private const val MAX_TTE_SECONDS = 184_314L

    private fun timeAvailability(seconds: Long?) = when (seconds) {
        null -> OemAvailability.MALFORMED
        in 1L..MAX_TTE_SECONDS -> OemAvailability.SUCCESS
        else -> OemAvailability.NOT_READY
    }

    private fun resistanceAvailability(number: Long?) = when {
        number == null -> OemAvailability.MALFORMED
        number <= 0 -> OemAvailability.NOT_READY
        else -> OemAvailability.SUCCESS
    }

    private fun classify(reading: OemRaw): OemRaw {
        val value = reading.value?.trim() ?: return reading
        if (reading.availability != OemAvailability.SUCCESS) return reading
        val metric = reading.path.substringAfterLast('/')
        val number = value.toLongOrNull()
        val availability = when (metric) {
            "time_to_empty_avg" -> timeAvailability(number)
            in metricsFields if value == "Not enough data." -> OemAvailability.NOT_READY
            in metricsFields if number == null -> OemAvailability.MALFORMED
            in resistances -> resistanceAvailability(number)
            "charge_limit" if number == -1L -> OemAvailability.NOT_READY
            "charge_deadline" if number != null && number < 0 -> OemAvailability.NOT_READY
            "charge_stage" if value !in stageNames -> OemAvailability.MALFORMED
            "swelling_data" if !hasSwellingHeader(value) -> OemAvailability.MALFORMED
            else -> OemAvailability.SUCCESS
        }
        return reading.copy(availability = availability)
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.flatMap { reading ->
        if (reading.availability != OemAvailability.SUCCESS) return@flatMap emptyList()
        val value = reading.value?.trim() ?: return@flatMap emptyList()
        if (reading.path == "$BATTERY/swelling_data") return@flatMap swelling(reading.path, value)
        if (reading.path == "$BATTERY/charge_details") {
            return@flatMap sessionSummary.matchEntire(
                value.lineSequence().first().trim(),
            )?.groupValues?.get(1)?.let {
                listOf(
                    OemMeasurement(
                        "session_adapter_type",
                        reading.path,
                        it,
                        OemUnit.NONE,
                        OemKind.METADATA,
                        OemScope.CHARGER,
                        note = "Adapter type from the current kernel charging-session record.",
                    ),
                )
            }.orEmpty()
        }
        listOfNotNull(scalar(reading.path, value))
    }

    private fun scalar(path: String, value: String): OemMeasurement? {
        val field = path.substringAfterLast('/')
        val number = value.toLongOrNull()
        return when {
            path == "$GAUGE/time_to_empty_avg" && number in 1L..MAX_TTE_SECONDS -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.SECONDS,
                OemKind.ESTIMATE,
            )

            path == "$BATTERY/charge_stage" && value in stageNames -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.NONE,
                OemKind.STATE,
                OemScope.CHARGER,
            )

            path == "$BATTERY/charge_limit" && number in 0L..100L -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.PERCENT,
                OemKind.LIMIT,
                OemScope.CHARGER,
                note = "Adaptive charging's always-on SOC threshold.",
            )

            path == "$BATTERY/charge_deadline" && number != null && number >= 0 -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.SECONDS,
                OemKind.ESTIMATE,
                OemScope.CHARGER,
                note = "Time remaining. Zero also denotes an expired or inactive session.",
            )

            path.startsWith(
                "$BATTERY/power_metrics_",
            ) && field !in metricsFields && number != null && number > 0 -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.SECONDS,
                OemKind.METADATA,
                OemScope.CHARGER,
            )

            path == "$BATTERY/health_indi_cap" && number in 0L..100L -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.PERCENT,
                OemKind.LIMIT,
                note = "Configured capacity threshold for the health indicator.",
            )

            path == "$BATTERY/health_get_cal_state" && number != null && number >= 0 -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.NONE,
                OemKind.STATE,
                note = "Google Battery driver recalibration state code.",
            )

            path == "$BATTERY/health_safety_margin" && number != null && number >= 0 -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.SECONDS,
                OemKind.LIMIT,
                OemScope.CHARGER,
                note = "Time buffer for the adaptive charging deadline.",
            )

            path in setOf(
                "$BATTERY/resistance",
                "$BATTERY/resistance_avg",
                "$GAUGE/act_impedance",
            ) && number != null && number > 0 -> OemMeasurement(
                field,
                path,
                value,
                OemUnit.MICRO_OHM,
                note = when (field) {
                    "resistance_avg" -> "Filtered gauge resistance. The driver has applied its scale."
                    "act_impedance" -> "Gauge reference impedance established after activation."
                    else -> "Gauge-reported resistance."
                },
            )

            path.startsWith("$GAUGE/") && number != null -> gaugeMetric(field, path, number)

            else -> null
        }
    }

    private fun gaugeMetric(field: String, path: String, number: Long): OemMeasurement? {
        val unit = when (field) {
            "charge_counter" -> OemUnit.UAh.takeIf { number >= 0 }
            "cycle_count" -> OemUnit.COUNT.takeIf { number >= 0 }
            else -> null
        } ?: return null
        return if (field == "cycle_count") {
            OemMeasurement(
                "gauge_cycle_count",
                path,
                number.toString(),
                unit,
                OemKind.COUNTER,
                batteryStatistic = OemBatteryStatistic.CYCLE_COUNT,
            )
        } else {
            OemMeasurement(
                "gauge_charge_counter",
                path,
                number.toString(),
                unit,
                OemKind.ESTIMATE,
                note = "Gauge-derived remaining charge. The driver can reuse its last value.",
            )
        }
    }

    private fun hasSwellingHeader(value: String) =
        value.lineSequence().first().trim().split(Regex("""\s+""")) == listOf(
            "temp/soc",
            "charge(s)",
            "discharge(s)",
        )

    private fun swelling(path: String, value: String): List<OemMeasurement> {
        if (!hasSwellingHeader(value)) return emptyList()
        return value.lineSequence().drop(1).mapNotNull { swellingRow.matchEntire(it.trim()) }
            .flatMap { row ->
                val (_, temperature, soc, charging, discharging) = row.groupValues
                val channel = "$temperature °C / $soc%"
                listOf(
                    "charging_exposure" to charging,
                    "discharging_exposure" to discharging,
                ).mapNotNull { (metric, seconds) ->
                    seconds.toLongOrNull()?.let {
                        OemMeasurement(
                            metric,
                            path,
                            it.toString(),
                            OemUnit.SECONDS,
                            OemKind.COUNTER,
                            channel = channel,
                            note = "Time at the driver's temperature/SOC exposure threshold.",
                        )
                    }
                }
            }.distinctBy { it.metric to it.channel }.toList()
    }
}

internal object PixelBatteryLifecycleSource : OemDataSource {
    override val id = "pixel.google_battery_dates"
    override val schema = "google-battery-1"
    override val static = true
    private const val DEFAULT_FIRST_USAGE = 1606780800L

    override fun matches(device: OemDevice) = device.hasPixelBattery()

    override fun collect(access: OemReadAccess) = access.files(
        listOf("$BATTERY/manufacturing_date", "$BATTERY/first_usage_date"),
    ).map { reading ->
        if (reading.availability != OemAvailability.SUCCESS) return@map reading
        val value = reading.value?.trim()?.toLongOrNull()
        val field = reading.path.substringAfterLast('/')
        val availability = when {
            value == null -> OemAvailability.MALFORMED
            field == "first_usage_date" && value == DEFAULT_FIRST_USAGE -> OemAvailability.NOT_READY
            value <= 0 -> OemAvailability.NOT_READY
            !validDate(field, value) -> OemAvailability.MALFORMED
            else -> OemAvailability.SUCCESS
        }
        reading.copy(availability = availability)
    }

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull { reading ->
        if (reading.availability != OemAvailability.SUCCESS) return@mapNotNull null
        val seconds = reading.value?.trim()?.toLongOrNull() ?: return@mapNotNull null
        val field = reading.path.substringAfterLast('/')
        if (!validDate(field, seconds)) return@mapNotNull null
        OemMeasurement(
            field,
            reading.path,
            seconds.toString(),
            OemUnit.UNIX_SECONDS,
            OemKind.METADATA,
        )
    }

    private fun validDate(field: String, seconds: Long) = when (field) {
        "manufacturing_date" -> seconds in 946684800L until 4102444800L
        "first_usage_date" -> seconds > DEFAULT_FIRST_USAGE && seconds <= Int.MAX_VALUE
        else -> false
    }
}
