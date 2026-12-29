/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.diagnostics

import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.advancedstats.FULL_BATTERY_PERCENT
import codes.swistak.batterymonitor.advancedstats.FrameworkChargingPolicy
import codes.swistak.batterymonitor.advancedstats.MAX_BATTERY_CAPACITY_UAH
import codes.swistak.batterymonitor.advancedstats.capacityHealthPercent
import codes.swistak.batterymonitor.advancedstats.oem.isChargingDiagnostic
import codes.swistak.batterymonitor.advancedstats.sameCapacitySupply
import codes.swistak.batterymonitor.diagnostics.DiagnosticsDurationFormatter
import codes.swistak.batterymonitor.monitoring.AndroidBatteryStatus
import codes.swistak.batterymonitor.monitoring.AndroidChargingProfile
import codes.swistak.batterymonitor.monitoring.BatteryCurrent
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageValidator
import codes.swistak.batterymonitor.monitoring.oldestMeasurementTime
import codes.swistak.batterymonitor.monitoring.projectPrivilegedBatteryReading
import java.util.Locale

internal data class DiagnosticOemDetails(
    val provider: String,
    val schema: String,
    val status: String,
    val sensitivity: String,
    val kind: String? = null,
    val scope: String? = null,
    val channel: String? = null,
    val note: String? = null,
    val uid: Int? = null,
    val sourceTimestampMillis: Long? = null,
    val sourceClock: String? = null,
    val durationMillis: Long? = null,
    val counterEpochMillis: Long? = null,
    val normalizedValue: String? = null,
)

internal data class DiagnosticRow(
    val label: Int,
    val rawKey: String,
    val value: String?,
    val rawValue: String?,
    val unit: String,
    val source: String,
    val observedAtMillis: Long,
    val accessMethod: String,
    val valueLabel: Int = 0,
    val observedElapsedMillis: Long? = null,
    val checkedAtMillis: Long = 0,
    val checkedElapsedMillis: Long? = null,
    val checkFailed: Boolean = false,
    val retained: Boolean = false,
    val checkUnsupported: Boolean = false,
    val titleOverride: String? = null,
    val oem: DiagnosticOemDetails? = null,
    val intervalMillis: Long? = null,
    val unconfirmedKey: Boolean = false,
    val validationMessage: Int = 0,
)

internal enum class DiagnosticSection { BATTERY, CHARGING, COMPONENTS, RAW, PREDICTOR }

internal enum class DiagnosticsTab(val savedId: Int, val label: Int) {
    BATTERY(1, R.string.nav_battery_group),
    CHARGING(2, R.string.diag_section_charging),
    COMPONENTS(
        4,
        R.string.history_components,
    ),
    OVERVIEW(0, R.string.diag_overview),
    RAW(3, R.string.diag_raw),
    ;

    val needsPredictor: Boolean get() = this == OVERVIEW || this == RAW
    val needsPowerProfile: Boolean get() = this == BATTERY || this == COMPONENTS || this == RAW

    companion object {
        val DEFAULT = BATTERY

        fun fromSavedId(id: Int): DiagnosticsTab = entries.firstOrNull { it.savedId == id } ?: DEFAULT
    }
}

internal data class DiagnosticGroup(
    val title: Int,
    val rows: List<DiagnosticRow>,
    val section: DiagnosticSection = DiagnosticSection.BATTERY,
)

internal val DiagnosticRow.isRaw: Boolean get() = label == 0 && titleOverride == null

internal fun diagnosticRowTitle(row: DiagnosticRow, label: (Int) -> String): String {
    val title = row.titleOverride ?: if (row.label == 0) row.rawKey else label(row.label)
    return row.oem?.channel?.let { "$title ($it)" } ?: title
}

internal fun normalizedDiagnosticGroups(
    snapshot: AdvancedBatterySnapshot,
    multiplier: Int,
    fahrenheit: Boolean = false,
    locale: Locale = Locale.getDefault(),
): List<DiagnosticGroup> {
    val android = snapshot.accessMethod == "Android"
    val access = diagnosticAccessName(snapshot)
    fun row(
        label: Int,
        key: String,
        raw: Any?,
        unit: String = "",
        value: String? = raw?.toString(),
        source: String? = null,
    ): DiagnosticRow {
        val selectedSource = if (raw == null) "" else source ?: snapshot.fieldSources[key]
            ?: if (android) "BatteryManager / $key" else "dumpsys battery / $key"
        val time =
            snapshot.sourceReadTimes[selectedSource]?.takeIf { raw != null && it.wallMillis > 0 }
        val check = if (raw == null) snapshot.checks[key] else snapshot.checks[selectedSource]
        return DiagnosticRow(
            label,
            key,
            value,
            raw?.toString(),
            unit,
            selectedSource,
            time?.wallMillis ?: 0,
            access,
            observedElapsedMillis = time?.elapsedMillis,
            checkedAtMillis = check?.time?.wallMillis ?: time?.wallMillis ?: 0,
            checkedElapsedMillis = check?.time?.elapsedMillis ?: time?.elapsedMillis,
            checkFailed = check?.failed == true,
            checkUnsupported = check?.unsupported == true,
            retained = raw != null && (check?.failed == true || check?.retained == true),
        )
    }

    fun charge(raw: Long?) = raw?.let { String.format(locale, "%.1f\u00A0mAh", it / 1000.0) }

    fun current(raw: Long?) = raw?.let {
        BatteryCurrent.formatMilliAmps(
            BatteryCurrent.scaleMicroAmps(it, multiplier),
            locale,
        ) + "\u00A0mA"
    }

    val health = snapshot.serviceLabels.indexOf("health").takeIf { it >= 0 }
        ?.let { snapshot.serviceValues.getOrNull(it)?.toIntOrNull() }
    val service = snapshot.serviceLabels.zip(snapshot.serviceValues).toMap()
    val serviceSource = if (android) "ACTION_BATTERY_CHANGED" else "dumpsys battery"
    val temperatureReading =
        service["temperature"]?.trim()?.toIntOrNull()?.let { it to "$serviceSource / temperature" }
            ?: snapshot.thermalBatteryTemperature()
    val temperature = temperatureReading?.first
    val batteryReading = projectPrivilegedBatteryReading(snapshot)
    val plugged = batteryReading.plugged
    val pluggedField = if (service["plugged"]?.trim()?.toIntOrNull() == plugged) "plugged"
    else when (plugged) {
        1 -> "AC powered"
        2 -> "USB powered"
        4 -> "Wireless powered"
        else -> "AC powered"
    }
    val pluggedSource =
        if (pluggedField !in service && "dumpsys power / mPlugType" in snapshot.metadataLabels) {
            "dumpsys power / mPlugType"
        } else "$serviceSource / $pluggedField"
    val serviceRows = rawRows(
        snapshot.serviceLabels,
        snapshot.serviceValues,
        serviceSource,
        snapshot,
        access,
    )
    val wiredBroadcast = android && service["plugged"]?.trim() in setOf("1", "2")
    val fastCharging = fastChargingReading(serviceRows, wiredBroadcast)

    fun voltageReading(raw: String?, source: String, sysfs: Boolean = false): DiagnosticRow? {
        val millivolts = if (sysfs) BatteryVoltageValidator.normalizeSysfsVoltage(raw)
        else raw?.trim()?.toIntOrNull()?.takeIf(BatteryVoltageValidator::isValidBroadcastMillivolts)
        if (millivolts == null) return null
        val unit = if (sysfs && (
                raw?.trim()?.toLongOrNull()
                    ?: 0
                ) > BatteryVoltageValidator.MAX_PLAUSIBLE_MILLIVOLTS
        ) "µV" else "mV"
        return row(
            R.string.current_voltage,
            "voltage",
            raw,
            unit,
            String.format(locale, "%.3f\u00A0V", millivolts / 1000.0),
            source,
        )
    }

    val sysfs = snapshot.sysfsLabels.zip(snapshot.sysfsValues).toMap()
    val technologyKeys =
        AdvancedBatteryStatsCollector.batterySupplyNames(sysfs).map { "$it/technology" }.toSet()
    val technology =
        latestDiagnosticReading(
            (
                serviceRows.filter { it.rawKey == "technology" } + rawRows(
                    snapshot.sysfsLabels,
                    snapshot.sysfsValues,
                    "/sys/class/power_supply",
                    snapshot,
                    access,
                ).filter { it.rawKey in technologyKeys }
                ).mapNotNull { reading ->
                reading.rawValue?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    reading.copy(
                        label = R.string.diag_battery_technology,
                        rawKey = "technology",
                        value = it,
                    )
                }
            },
        ) ?: row(R.string.diag_battery_technology, "technology", null)
    val voltage = voltageReading(service["voltage"], "$serviceSource / voltage")
        ?: AdvancedBatteryStatsCollector.batterySupplyNames(sysfs).firstNotNullOfOrNull { supply ->
            voltageReading(
                sysfs["$supply/voltage_now"],
                "/sys/class/power_supply/$supply/voltage_now",
                sysfs = true,
            )
        } ?: row(R.string.current_voltage, "voltage", null, "mV")
    val power = BatteryCurrent.powerWatts(
        diagnosticVoltageMillivolts(voltage),
        snapshot.currentNowUa?.let { BatteryCurrent.scaleMicroAmps(it, multiplier) },
    )
    val currentNow = row(
        R.string.diag_field_current_now,
        "current_now",
        snapshot.currentNowUa,
        "µA × $multiplier",
        current(snapshot.currentNowUa),
    )
    val powerTime = oldestMeasurementTime(voltage.measurementTime(), currentNow.measurementTime())
    val healthTime = oldestMeasurementTime(
        snapshot.fieldSources["charge_full"]?.let(snapshot.sourceReadTimes::get),
        snapshot.fieldSources["charge_full_design"]?.let(snapshot.sourceReadTimes::get),
    )
    val chargeTime = row(
        R.string.diag_field_charge_time_remaining,
        "charge_time_remaining",
        snapshot.chargeTimeRemainingMs,
        "ms",
        snapshot.chargeTimeRemainingMs?.takeIf { it >= 0 }?.toString(),
    ).let { reading ->
        if (snapshot.chargeTimeRemainingMs != 0L) return@let reading
        val status = batteryReading.status?.takeUnless { it == BatteryInfo.STATUS_UNKNOWN }
            ?: snapshot.batteryManagerStatus()
        if (batteryReading.percent == 100 && status == BatteryInfo.STATUS_FULLY_CHARGED) {
            return@let reading
        }
        reading.withoutUsableChargeEstimate()
    }
    val groups = listOf(
        DiagnosticGroup(
            R.string.diag_section_counters,
            listOf(
                row(
                    R.string.diag_field_charge_counter,
                    "charge_counter",
                    snapshot.chargeCounterUah,
                    "µAh",
                    charge(snapshot.chargeCounterUah),
                ),
                currentNow,
                row(
                    R.string.diag_field_current_average,
                    "current_average",
                    snapshot.currentAverageUa,
                    "µA × $multiplier",
                    current(snapshot.currentAverageUa),
                ),
                row(
                    R.string.diag_field_energy_counter,
                    "energy_counter",
                    snapshot.energyCounterNwh,
                    "nWh",
                    snapshot.energyCounterNwh?.let {
                        String.format(
                            locale,
                            "%.1f\u00A0mWh",
                            it / 1_000_000.0,
                        )
                    },
                ),
                row(R.string.diag_field_cycle_count, "cycle_count", snapshot.cycleCount),
                voltage,
                row(
                    R.string.current_temperature,
                    "temperature",
                    temperature,
                    "0.1°C",
                    temperature?.let {
                        String.format(
                            locale,
                            if (fahrenheit) "%.1f°F" else "%.1f°C",
                            if (fahrenheit) it * 0.18 + 32 else it / 10.0,
                        )
                    },
                    temperatureReading?.second,
                ),
                row(
                    R.string.battery_power,
                    "battery_power",
                    power,
                    "W",
                    power?.let { String.format(locale, "%.2f\u00A0W", it) },
                    "${voltage.source} × ${snapshot.fieldSources["current_now"] ?: if (android) "BatteryManager / current_now" else "dumpsys battery / current_now"}",
                ).copy(
                    observedAtMillis = powerTime?.wallMillis ?: 0,
                    observedElapsedMillis = powerTime?.elapsedMillis,
                ),
            ),
        ),
        DiagnosticGroup(
            R.string.diag_section_capacity,
            listOfNotNull(
                technology,
                row(
                    R.string.current_android_health,
                    "health",
                    health,
                    "Android status",
                    health?.let {
                        codes.swistak.batterymonitor.common.DisplayStrings.healths.getOrNull(
                            it,
                        )
                    },
                    if (android) "ACTION_BATTERY_CHANGED / health" else "dumpsys battery / health",
                ),
                row(
                    R.string.diag_field_reported_capacity,
                    "capacity",
                    snapshot.reportedCapacityPercent,
                    "%",
                    snapshot.reportedCapacityPercent?.let { "$it%" },
                ),
                snapshot.checks["discharge_time_remaining"]?.let {
                    val source = AdvancedBatterySnapshot.DISCHARGE_PREDICTION
                    row(
                        R.string.diag_field_discharge_time_remaining,
                        "discharge_time_remaining",
                        snapshot.metadataValues.getOrNull(snapshot.metadataLabels.indexOf(source)),
                        "ms",
                        source = source,
                    )
                },
                row(
                    R.string.diag_field_state_of_health,
                    "state_of_health",
                    snapshot.stateOfHealthPercent,
                    "%",
                    snapshot.stateOfHealthPercent?.let { "$it%" },
                ),
                row(
                    R.string.diag_field_full_charge_capacity,
                    "charge_full",
                    snapshot.reportedFullChargeUah,
                    "µAh",
                    charge(snapshot.reportedFullChargeUah),
                ),
                row(
                    R.string.diag_field_design_capacity,
                    "charge_full_design",
                    snapshot.designChargeUah,
                    "µAh",
                    charge(snapshot.designChargeUah),
                ),
                row(
                    R.string.diag_field_estimated_health,
                    "estimated_health",
                    capacityHealth(snapshot),
                    "%",
                    capacityHealth(snapshot)?.let {
                        String.format(
                            locale,
                            "%.1f%%",
                            it,
                        )
                    },
                    "${snapshot.fieldSources["charge_full"]} / ${snapshot.fieldSources["charge_full_design"]}",
                ).copy(
                    observedAtMillis = healthTime?.wallMillis ?: 0,
                    observedElapsedMillis = healthTime?.elapsedMillis,
                ),
            ),
        ),
        DiagnosticGroup(
            R.string.diag_section_charging,
            listOf(
                row(
                    R.string.diag_charging_source,
                    "plugged",
                    plugged,
                    value = null,
                    source = pluggedSource,
                ).copy(
                    valueLabel = when (plugged) {
                        0 -> R.string.diag_charging_source_disconnected
                        1 -> R.string.diag_mains_supply
                        2 -> R.string.diag_usb_supply
                        4 -> R.string.diag_wireless_supply
                        else -> 0
                    },
                ),
                fastCharging ?: row(R.string.diag_fast_charging, "fast_charging", null),
                chargeTime,
                // Keep zeros as observations so a newer unavailable limit supersedes an old positive one.
                row(
                    R.string.diag_android_max_charging_current,
                    "max_charging_current",
                    snapshot.maxChargingCurrentUa,
                    "µA",
                    snapshot.maxChargingCurrentUa?.takeIf { it > 0 }?.let {
                        BatteryCurrent.formatMilliAmps(
                            BatteryCurrent.scaleMicroAmps(it, 1),
                            locale,
                        ) + "\u00A0mA"
                    },
                ),
                row(
                    R.string.diag_android_max_charging_voltage,
                    "max_charging_voltage",
                    snapshot.maxChargingVoltageUv,
                    "µV",
                    snapshot.maxChargingVoltageUv?.takeIf { it > 0 }?.let {
                        String.format(
                            locale,
                            "%.2f\u00A0V",
                            it / 1_000_000.0,
                        )
                    },
                ),
                row(
                    R.string.diag_field_charging_policy,
                    "charging_policy",
                    snapshot.chargingPolicy,
                    value = null,
                ).copy(valueLabel = chargingPolicyLabel(snapshot)),
                row(
                    R.string.diag_field_charging_state,
                    "charging_state",
                    snapshot.chargingState,
                    value = null,
                ).copy(valueLabel = chargingStateLabel(snapshot)),
                row(
                    R.string.diag_field_capacity_level,
                    "capacity_level",
                    snapshot.capacityLevel,
                    value = null,
                ).copy(valueLabel = capacityLevelLabel(snapshot.capacityLevel)),
            ),
            section = DiagnosticSection.CHARGING,
        ),
    )
    return groups.map { group ->
        group.copy(
            rows = group.rows.map { reading ->
                val inputs = when (reading.rawKey) {
                    "fast_charging" -> return@map reading.withChargingContext(
                        group,
                        listOf(snapshot),
                    )

                    "battery_power" -> setOf("voltage", "current_now")

                    "estimated_health" -> setOf("charge_full", "charge_full_design")

                    else -> return@map reading
                }
                reading.withInputChecks(group.rows.filter { it.rawKey in inputs })
            },
        )
    }
}

internal fun rawDiagnosticGroups(snapshot: AdvancedBatterySnapshot): List<DiagnosticGroup> {
    val access = diagnosticAccessName(snapshot)
    val batteryManagerPrefix = "BatteryManager / "
    val missingProperties = snapshot.checks.mapNotNull { (source, check) ->
        source.takeIf {
            it.startsWith(batteryManagerPrefix) && (check.failed || check.unsupported)
        }?.removePrefix(batteryManagerPrefix)?.takeUnless { it in snapshot.metadataLabels }
    }
    return listOf(
        DiagnosticGroup(
            R.string.diag_section_service,
            rawRows(
                snapshot.serviceLabels,
                snapshot.serviceValues,
                if (snapshot.accessMethod == "Android") "ACTION_BATTERY_CHANGED" else "dumpsys battery",
                snapshot,
                access,
            ),
            section = DiagnosticSection.RAW,
        ),
        DiagnosticGroup(
            R.string.diag_section_sysfs,
            rawRows(
                snapshot.sysfsLabels,
                snapshot.sysfsValues,
                "/sys/class/power_supply",
                snapshot,
                access,
            ).withCapacityChecks(),
            section = DiagnosticSection.RAW,
        ),
        DiagnosticGroup(
            R.string.diag_section_metadata,
            rawRows(
                snapshot.metadataLabels,
                snapshot.metadataValues,
                "BatteryManager",
                snapshot,
                access,
                missingProperties,
            ),
            section = DiagnosticSection.RAW,
        ),
    )
}

internal fun mergedRawDiagnosticGroups(
    snapshots: List<AdvancedBatterySnapshot>,
    includeOem: Boolean = true,
): List<DiagnosticGroup> {
    val standard =
        snapshots.flatMap(::rawDiagnosticGroups).groupBy { it.title }.values.map { groups ->
            val rows = groups.flatMap { it.rows }.groupBy { it.rawKey }.values.map { readings ->
                if (readings.first().source.startsWith("BatteryManager / ")) {
                    mergeBatteryManagerReadings(readings).withLatestSourceCheck(snapshots)
                } else {
                    (latestDiagnosticReading(readings) ?: readings.first()).withLatestSourceCheck(
                        snapshots,
                    )
                }
            }
            groups.first().copy(rows = rows.filter { it.rawValue != null })
        }
    return if (includeOem) standard + rawOemDiagnosticGroups(snapshots) else standard
}

internal fun diagnosticAccessName(snapshot: AdvancedBatterySnapshot): String =
    diagnosticAccessName(snapshot.accessMethod ?: "Android")

private fun diagnosticAccessName(access: String): String = when (access) {
    AdvancedBatterySnapshot.ACCESS_ADB -> "ADB"
    AdvancedBatterySnapshot.ACCESS_SHIZUKU -> "Shizuku"
    AdvancedBatterySnapshot.ACCESS_ROOT -> "Root"
    else -> access
}

internal fun diagnosticSourceName(access: String): String =
    access.split(" · ").map { if (it == "App UID") "Android" else diagnosticAccessName(it) }
        .distinct().joinToString(" · ")

private fun diagnosticVoltageMillivolts(row: DiagnosticRow): Int? {
    val raw = row.rawValue?.trim()?.toLongOrNull() ?: return null
    val millivolts = when (row.unit) {
        "µV" -> raw / 1000
        "mV" -> raw
        else -> return null
    }
    if (millivolts !in
        BatteryVoltageValidator.MIN_PLAUSIBLE_MILLIVOLTS
            .toLong()..BatteryVoltageValidator.MAX_PLAUSIBLE_MILLIVOLTS.toLong()
    ) return null
    return millivolts.toInt()
}

private fun DiagnosticRow.measurementTime(): BatteryMeasurementTime? =
    observedAtMillis.takeIf { it > 0 }?.let { BatteryMeasurementTime(it, observedElapsedMillis) }

private fun AdvancedBatterySnapshot.batteryManagerStatus(): Int? =
    metadataValues.getOrNull(metadataLabels.indexOf("BATTERY_PROPERTY_STATUS"))?.trim()
        ?.toIntOrNull()

private fun BatteryMeasurementTime.isAfter(earlier: BatteryMeasurementTime): Boolean {
    val elapsed = elapsedMillis?.takeIf { it >= 0 }
    val earlierElapsed = earlier.elapsedMillis?.takeIf { it >= 0 }
    return if (elapsed != null && earlierElapsed != null) elapsed > earlierElapsed
    else wallMillis > earlier.wallMillis
}

private fun AdvancedBatterySnapshot.batteryStatusObservations(): List<Pair<Int, BatteryMeasurementTime>> {
    fun observed(status: Int?, source: String): Pair<Int, BatteryMeasurementTime>? =
        status?.takeIf { it in BatteryInfo.STATUS_CHARGING..BatteryInfo.STATUS_FULLY_CHARGED }
            ?.let { value ->
                sourceReadTimes[source]?.takeIf { it.wallMillis > 0 }?.let { value to it }
            }

    val service = if (accessMethod == "Android") "ACTION_BATTERY_CHANGED" else "dumpsys battery"
    val serviceStatus =
        serviceValues.getOrNull(serviceLabels.indexOf("status"))?.trim()?.toIntOrNull()
    val sysfsStatus = fieldSources["charging_state"]?.takeIf {
        it.startsWith("/sys/class/power_supply/") && it.endsWith("/status")
    }?.let { source ->
        val status = when (chargingStateLabel(this)) {
            R.string.status_charging -> BatteryInfo.STATUS_CHARGING
            R.string.status_discharging -> BatteryInfo.STATUS_DISCHARGING
            R.string.status_not_charging -> BatteryInfo.STATUS_NOT_CHARGING
            R.string.status_fully_charged -> BatteryInfo.STATUS_FULLY_CHARGED
            else -> null
        }
        observed(status, source)
    }
    return listOfNotNull(
        observed(serviceStatus, "$service / status"),
        observed(batteryManagerStatus(), "BatteryManager / BATTERY_PROPERTY_STATUS"),
        sysfsStatus,
    )
}

private fun fastChargingReading(rows: List<DiagnosticRow>, wiredBroadcast: Boolean): DiagnosticRow? {
    val time = rows.firstOrNull {
        it.rawKey == "status" && !it.retained && it.rawValue?.trim()?.toIntOrNull() == BatteryInfo.STATUS_CHARGING
    }?.measurementTime() ?: return null

    fun flag(key: String) = rows.firstOrNull { it.rawKey == key && !it.retained && it.measurementTime() == time }
    val samsung = flag("hv_charger")?.takeIf { wiredBroadcast }
    return samsung?.fastChargingAssessment() ?: flag("ChargeFastCharger")?.fastChargingAssessment()
}

private fun DiagnosticRow.fastChargingAssessment(): DiagnosticRow? {
    val result = when {
        rawValue?.trim().equals("true", ignoreCase = true) -> R.string.yes

        rawKey == "ChargeFastCharger" && rawValue?.trim().equals("false", ignoreCase = true) ->
            R.string.diag_fast_charging_unconfirmed

        else -> return null
    }
    return copy(
        label = R.string.diag_fast_charging,
        rawKey = "fast_charging",
        value = null,
        valueLabel = result,
    )
}

private fun DiagnosticRow.withChargingContext(
    group: DiagnosticGroup,
    snapshots: List<AdvancedBatterySnapshot>,
): DiagnosticRow {
    val time = measurementTime() ?: return withoutReading()
    val connection = group.rows.first { it.rawKey == "plugged" }
    val plugged = connection.rawValue?.toIntOrNull() ?: BatteryInfo.PLUGGED_UNKNOWN
    val invalidConnection = !BatteryInfo.isConnected(plugged) ||
        (source.endsWith(" / hv_charger") && plugged == BatteryInfo.PLUGGED_WIRELESS)
    val state = group.rows.first { it.rawKey == "charging_state" }
    val restricted = state.valueLabel in setOf(R.string.diag_charging_too_hot, R.string.diag_charging_too_cold) &&
        state.measurementTime()?.let { !time.isAfter(it) } == true
    val interrupted = snapshots.any { snapshot ->
        snapshot.batteryStatusObservations().any { (status, observed) ->
            status != BatteryInfo.STATUS_CHARGING && !time.isAfter(observed)
        }
    }
    val stale = retained || connection.retained || interrupted
    return if (stale || invalidConnection || restricted) withoutReading() else this
}

private fun DiagnosticRow.withoutUsableChargeEstimate(): DiagnosticRow =
    withoutReading().copy(source = source, checkUnsupported = !checkFailed)

private fun DiagnosticRow.withCurrentChargeState(
    level: DiagnosticRow?,
    snapshots: List<AdvancedBatterySnapshot>,
): DiagnosticRow {
    val estimateTime = measurementTime() ?: return this
    val percent = level?.rawValue?.toIntOrNull()
    val levelTime = level?.measurementTime()
    if (percent != null && percent in 0..99 && levelTime?.isAfter(estimateTime) == true) {
        return withoutUsableChargeEstimate()
    }
    val statuses = snapshots.flatMap { it.batteryStatusObservations() }
    val latestStatus = statuses.filter { (_, time) -> time.elapsedMillis?.let { it >= 0 } == true }
        .maxByOrNull { (_, time) -> checkNotNull(time.elapsedMillis) }
        ?: statuses.maxByOrNull { (_, time) -> time.wallMillis }
    return if (latestStatus != null && latestStatus.first != BatteryInfo.STATUS_FULLY_CHARGED &&
        latestStatus.second.isAfter(
            estimateTime,
        )
    ) withoutUsableChargeEstimate()
    else this
}

internal fun latestObservation(rows: List<DiagnosticRow>): DiagnosticRow? {
    val monotonic =
        rows.filter { it.observedAtMillis > 0 && it.observedElapsedMillis?.let { elapsed -> elapsed >= 0 } == true }
    return if (monotonic.isNotEmpty()) monotonic.maxByOrNull { it.observedElapsedMillis!! }
    else rows.maxByOrNull { it.observedAtMillis }
}

internal fun latestDiagnosticReading(rows: List<DiagnosticRow>): DiagnosticRow? =
    latestObservation(rows)?.withLatestCheck(rows)

private fun mergeBatteryManagerReadings(rows: List<DiagnosticRow>): DiagnosticRow {
    val available =
        rows.groupBy { diagnosticSourceName(it.accessMethod) }.values.mapNotNull { source ->
            if (latestDiagnosticCheck(source)?.checkUnsupported == true) return@mapNotNull null
            latestObservation(source.filter { it.rawValue != null && !it.checkUnsupported })?.withLatestCheck(
                source,
            )
        }
    return latestObservation(available) ?: latestDiagnosticCheck(rows) ?: rows.first()
}

private fun latestDiagnosticCheck(rows: List<DiagnosticRow>): DiagnosticRow? {
    val attempted = rows.filter { it.checkedAtMillis > 0 }
    val monotonic = attempted.filter { it.checkedElapsedMillis?.let { time -> time >= 0 } == true }
    return if (monotonic.isNotEmpty()) monotonic.maxByOrNull { it.checkedElapsedMillis!! }
    else attempted.maxByOrNull { it.checkedAtMillis }
}

private fun DiagnosticRow.hasReading(): Boolean = rawValue != null || valueLabel != 0

private fun DiagnosticRow.sameAccess(other: String): Boolean =
    diagnosticSourceName(accessMethod) == diagnosticSourceName(other)

private fun DiagnosticRow.withCheck(checked: DiagnosticRow, retained: Boolean): DiagnosticRow = copy(
    checkedAtMillis = checked.checkedAtMillis,
    checkedElapsedMillis = checked.checkedElapsedMillis,
    checkFailed = checked.checkFailed,
    checkUnsupported = checked.checkUnsupported,
    retained = retained,
)

private fun DiagnosticRow.withLatestCheck(rows: List<DiagnosticRow>): DiagnosticRow {
    val relevant = if (hasReading()) {
        rows.filter { it.source == source && sameAccess(it.accessMethod) }
    } else rows
    val checked = latestDiagnosticCheck(relevant) ?: return this
    return withCheck(
        checked,
        hasReading() && !checked.checkUnsupported && (checked.checkFailed || checked.retained),
    )
}

private fun DiagnosticRow.withLatestSourceCheck(snapshots: List<AdvancedBatterySnapshot>): DiagnosticRow {
    if (!hasReading() || source.isEmpty()) return this
    val canonicalSource = source.replace("/sys/class/power_supply / ", "/sys/class/power_supply/")
        .substringBefore(" 2>")
    val checks = snapshots.mapNotNull { snapshot ->
        if (!sameAccess(diagnosticAccessName(snapshot))) return@mapNotNull null
        val check = snapshot.checks[canonicalSource]
            ?: snapshot.checks[canonicalSource.substringBefore(" / ")]?.takeIf { it.failed }
            ?: return@mapNotNull null
        copy(
            checkedAtMillis = check.time.wallMillis,
            checkedElapsedMillis = check.time.elapsedMillis,
            checkFailed = check.failed,
            checkUnsupported = check.unsupported,
            retained = check.retained,
        )
    }
    return withLatestCheck(listOf(this) + checks)
}

private fun DiagnosticRow.withInputChecks(inputs: List<DiagnosticRow>): DiagnosticRow {
    val problems = inputs.filter { it.checkFailed || it.checkUnsupported }
    val checked = latestDiagnosticCheck(problems.ifEmpty { inputs }) ?: return this
    return withCheck(checked, hasReading() && inputs.any { it.retained })
}

private fun DiagnosticRow.withoutReading(): DiagnosticRow = copy(
    value = null,
    rawValue = null,
    valueLabel = 0,
    source = "",
    observedAtMillis = 0,
    observedElapsedMillis = null,
    retained = false,
)

private fun DiagnosticRow.withoutCheck(): DiagnosticRow = copy(
    checkedAtMillis = 0,
    checkedElapsedMillis = null,
    checkFailed = false,
    checkUnsupported = false,
    retained = false,
)

internal fun mergedDiagnosticGroups(
    snapshots: List<AdvancedBatterySnapshot>,
    multiplier: Int,
    fahrenheit: Boolean = false,
    locale: Locale = Locale.getDefault(),
): List<DiagnosticGroup> {
    val groups = snapshots.map { snapshot ->
        normalizedDiagnosticGroups(
            snapshot,
            multiplier,
            fahrenheit,
            locale,
        ).associateBy { it.title }
    }
    val chargeCounterApi = snapshots.filter {
        it.accessMethod in listOf(
            "Android",
            "App UID",
        ) && "BATTERY_PROPERTY_CHARGE_COUNTER" in it.metadataLabels
    }.maxByOrNull { it.capturedAtMillis }?.let {
        it.metadataValues.getOrNull(it.metadataLabels.indexOf("BATTERY_PROPERTY_CHARGE_COUNTER"))
            ?.trim()?.toLongOrNull()
    }

    fun unavailableChargeDefault(row: DiagnosticRow): Boolean = chargeCounterApi in listOf(
        Int.MIN_VALUE.toLong(),
        Long.MIN_VALUE,
    ) && row.rawKey == "charge_counter" && row.rawValue == "0" && row.source in listOf(
        "ACTION_BATTERY_CHANGED / charge_counter",
        "dumpsys battery / Charge counter",
    )

    val merged = groups.flatMap { it.values }.distinctBy { it.title }.map { group ->
        group.copy(
            rows = group.rows.map { row ->
                val readings =
                    groups.mapNotNull {
                        it[group.title]?.rows?.firstOrNull { candidate -> candidate.rawKey == row.rawKey }
                    }

                val checked = readings.map candidate@{ candidate ->
                    if (!candidate.hasReading()) return@candidate candidate
                    val sourceCheck = candidate.withLatestSourceCheck(snapshots)
                    val reading = sourceCheck.withLatestCheck(readings + sourceCheck)
                    if (reading.checkUnsupported || unavailableChargeDefault(reading)) {
                        reading.withoutReading()
                    } else reading
                }
                latestObservation(checked.filter { it.hasReading() }) ?: latestDiagnosticCheck(checked)
                    ?: checked.firstOrNull() ?: row
            },
        )
    }
    return merged.map { group ->
        group.copy(
            rows = group.rows.map rowProjection@{ row ->
                if (row.rawKey ==
                    "fast_charging"
                ) return@rowProjection row.withChargingContext(group, snapshots)
                if (row.rawKey == "battery_power") {
                    val voltage = group.rows.first { it.rawKey == "voltage" }
                    val current = group.rows.first { it.rawKey == "current_now" }
                    val power = BatteryCurrent.powerWatts(
                        diagnosticVoltageMillivolts(voltage),
                        current.rawValue?.toLongOrNull()
                            ?.let { BatteryCurrent.scaleMicroAmps(it, multiplier) },
                    )
                    val time =
                        oldestMeasurementTime(voltage.measurementTime(), current.measurementTime())
                    return@rowProjection row.copy(
                        value = power?.let { String.format(locale, "%.2f\u00A0W", it) },
                        rawValue = power?.toString(),
                        source = if (power == null) "" else "${voltage.source} × ${current.source}",
                        accessMethod = listOf(voltage.accessMethod, current.accessMethod).distinct()
                            .joinToString(" · "),
                        observedAtMillis = time?.wallMillis ?: 0,
                        observedElapsedMillis = time?.elapsedMillis,
                    ).withInputChecks(listOf(voltage, current))
                }
                if (row.rawKey == "charge_time_remaining" && row.rawValue == "0") {
                    val level = merged.asSequence().flatMap { it.rows.asSequence() }
                        .firstOrNull { it.rawKey == "capacity" }
                    return@rowProjection row.withCurrentChargeState(level, snapshots)
                }
                if (row.rawKey != "estimated_health") return@rowProjection row
                val inputs = listOf("charge_full", "charge_full_design")
                // A derived reading must describe the measurements actually displayed together.
                val health = groups.mapNotNull { it[group.title] }.firstOrNull { candidate ->
                    inputs.all { key ->
                        candidate.rows.first { it.rawKey == key }
                            .withoutCheck() == group.rows.first { it.rawKey == key }.withoutCheck()
                    }
                }?.rows?.first { it.rawKey == row.rawKey }
                (
                    health ?: row.withoutReading()
                        .withoutCheck()
                    ).withInputChecks(group.rows.filter { it.rawKey in inputs })
            },
        )
    }
}

internal fun deviceDiagnosticGroups(
    snapshots: List<AdvancedBatterySnapshot>,
    charging: Boolean,
    locale: Locale = Locale.getDefault(),
): List<DiagnosticGroup> {
    val groups = snapshots.flatMap { snapshot ->
        val access = diagnosticAccessName(snapshot)
        val fields = snapshot.sysfsLabels.zip(snapshot.sysfsValues).toMap()
        val batterySupplies = AdvancedBatteryStatsCollector.batterySupplyNames(
            fields,
        )
        val sysfs = rawRows(
            snapshot.sysfsLabels,
            snapshot.sysfsValues,
            "/sys/class/power_supply",
            snapshot,
            access,
        ).groupBy { it.rawKey.substringBefore('/') }.mapNotNull { (node, rows) ->
            val battery = node in batterySupplies
            if (!charging && !battery) return@mapNotNull null
            val title = if (battery) {
                if (node == "bms") R.string.diag_fuel_gauge else R.string.nav_battery_group
            } else when (fields["$node/type"]?.trim()?.lowercase(Locale.ROOT)) {
                "mains" -> R.string.diag_mains_supply

                "wireless" -> R.string.diag_wireless_supply

                "usb", "usb_dcp", "usb_cdp", "usb_aca", "usb_c", "usb_pd", "usb_pd_drp",
                "usb_hvdcp", "usb_hvdcp_3", "usb_float",
                -> R.string.diag_usb_supply

                else -> return@mapNotNull null
            }
            val readings = rows.mapNotNull { row ->
                val key = row.rawKey.substringAfter('/')
                val text = row.rawValue?.trim().orEmpty()
                fun number(label: Int, unit: String, divisor: Double): DiagnosticRow? {
                    val value = text.toLongOrNull()?.takeIf { it >= 0 } ?: return null
                    val missingLimit = value == 0L && key in setOf("current_max", "voltage_max")
                    return row.copy(
                        label = label,
                        unit = unit,
                        value = if (missingLimit) null else if (unit == "µV") String.format(
                            locale,
                            "%.3f\u00A0V",
                            value / divisor,
                        )
                        else BatteryCurrent.formatMilliAmps(value / divisor, locale) + "\u00A0mA",
                    )
                }

                fun enumeration(label: Int, valueLabel: Int): DiagnosticRow? = if (valueLabel == 0) null else row.copy(
                    label = label,
                    value = null,
                    valueLabel = valueLabel,
                )
                // Vendor charge_now and charge_now_raw can describe a charger or a learning accumulator.
                // Keep fields with unverified semantics and units in Raw.
                if (!charging) when (key) {
                    "time_to_empty_now" -> gaugeSeconds(text)?.let {
                        row.copy(label = R.string.diag_oem_field_time_to_empty, unit = "s", value = it.toString())
                    }

                    "health" -> enumeration(R.string.diag_supply_health, supplyHealthLabel(text))

                    "voltage_ocv" -> number(R.string.diag_open_circuit_voltage, "µV", 1_000_000.0)

                    "voltage_min_design" -> number(
                        R.string.diag_min_design_voltage,
                        "µV",
                        1_000_000.0,
                    )

                    "voltage_max_design" -> number(
                        R.string.diag_max_design_voltage,
                        "µV",
                        1_000_000.0,
                    )

                    else -> null
                } else when {
                    key == "charge_type" -> enumeration(
                        R.string.diag_charge_type,
                        chargeTypeLabel(text),
                    )

                    key in setOf("charging_enabled", "battery_charging_enabled") -> enumeration(
                        if (key ==
                            "charging_enabled"
                        ) R.string.diag_charging_input_enabled else R.string.diag_battery_charging_enabled,
                        when (text) {
                            "1" -> R.string.yes
                            "0" -> R.string.diag_no
                            else -> 0
                        },
                    )

                    key == "input_current_limit" -> number(
                        R.string.diag_input_current_limit,
                        "µA",
                        1000.0,
                    )

                    key == "input_current_max" -> number(
                        R.string.diag_settled_input_current,
                        "µA",
                        1000.0,
                    )

                    key == "input_voltage_limit" -> number(
                        R.string.diag_input_voltage_limit,
                        "µV",
                        1_000_000.0,
                    )

                    battery -> null

                    key == "health" -> enumeration(
                        R.string.diag_supply_health,
                        supplyHealthLabel(text),
                    )

                    key == "online" -> enumeration(
                        R.string.diag_power_supply_state,
                        when (text) {
                            "0" -> R.string.diag_supply_offline
                            "1" -> R.string.diag_supply_fixed
                            "2" -> R.string.diag_supply_programmable
                            else -> 0
                        },
                    )

                    key == "current_now" -> number(R.string.diag_input_current, "µA", 1000.0)

                    key == "current_max" -> number(
                        R.string.diag_field_max_charging_current,
                        "µA",
                        1000.0,
                    )

                    key == "voltage_now" -> number(
                        R.string.diag_input_voltage,
                        "µV",
                        1_000_000.0,
                    )?.takeIf { text.toLong() > 0 }

                    key == "voltage_max" -> number(
                        R.string.diag_field_max_charging_voltage,
                        "µV",
                        1_000_000.0,
                    )

                    else -> null
                }
            }
            DiagnosticGroup(
                title,
                readings,
                if (charging) DiagnosticSection.CHARGING else DiagnosticSection.BATTERY,
            ).takeIf { readings.isNotEmpty() }
        }
        sysfs
    }
    return groups.groupBy { it.title }.values.map { readings ->
        readings.first().copy(
            rows = readings.flatMap { it.rows }
                .groupBy { it.rawKey }.values.map { candidates ->
                    checkNotNull(latestDiagnosticReading(candidates)).withLatestSourceCheck(snapshots)
                },
        )
    }
}

internal fun formattedDiagnosticValue(row: DiagnosticRow, label: (Int) -> String): String? =
    formattedDiagnosticValue(row, label, Locale.getDefault())

internal fun formattedDiagnosticValue(row: DiagnosticRow, label: (Int) -> String, locale: Locale): String? {
    if (row.valueLabel != 0) return label(row.valueLabel)
    if (row.label in setOf(R.string.diag_oem_field_time_to_empty, R.string.diag_oem_field_time_to_empty_avg) &&
        row.unit == "s"
    ) {
        val seconds = gaugeSeconds(row.oem?.normalizedValue ?: row.rawValue) ?: return null
        return DiagnosticsDurationFormatter.format(locale, seconds * MILLIS_PER_GAUGE_SECOND, label)
    }
    if (row.oem == null && (
            row.label == R.string.diag_field_charge_time_remaining ||
                row.label == R.string.diag_field_discharge_time_remaining
            )
    ) {
        val milliseconds = row.rawValue?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return DiagnosticsDurationFormatter.format(locale, milliseconds, label)
    }
    return row.value
}

private const val MILLIS_PER_GAUGE_SECOND = 1000L

// MAX17042_TTE has 5.625-second ticks, with 0xffff reserved.
private const val MAX_GAUGE_SECONDS = 368_628L
private const val SATURATED_GAUGE_VALUE = 65_535L

// Reject unsupported/saturated counters before converting seconds to milliseconds.
internal fun gaugeSeconds(value: String?): Long? = value?.trim()?.toLongOrNull()?.takeIf {
    it in 1L..MAX_GAUGE_SECONDS && it != SATURATED_GAUGE_VALUE
}

private fun supplyHealthLabel(value: String?): Int = when (value?.trim()?.lowercase(Locale.ROOT)) {
    "unknown" -> R.string.health_unknown
    "good" -> R.string.health_good
    "overheat" -> R.string.health_overheat
    "dead" -> R.string.health_dead
    "over voltage", "overvoltage" -> R.string.health_overvoltage
    "unspecified failure" -> R.string.health_failure
    "cold" -> R.string.health_cold
    else -> 0
}

private fun chargeTypeLabel(value: String): Int = when (value.lowercase(Locale.ROOT)) {
    "unknown" -> R.string.status_unknown
    "none" -> R.string.status_not_charging
    "trickle" -> R.string.diag_charge_trickle
    "fast" -> R.string.diag_charge_fast
    "standard" -> R.string.diag_charge_standard
    "adaptive" -> R.string.charging_diagnostics_condition_adaptive
    "custom" -> R.string.charging_target_mode_custom
    "long life" -> R.string.diag_charge_long_life
    "bypass" -> R.string.diag_charge_bypass
    else -> 0
}

private fun chargingPolicyLabel(snapshot: AdvancedBatterySnapshot): Int {
    val value = snapshot.chargingPolicy?.trim()?.lowercase(Locale.ROOT)
    if (snapshot.fieldSources["charging_policy"] == "dumpsys battery / Charging policy") {
        return when (value) {
            "0" -> R.string.status_unknown

            "1" -> R.string.diag_policy_default

            // HAL versions use different codes for protection modes; do not infer a fixed target.
            "2", "4" -> R.string.diag_charge_long_life

            "3" -> R.string.charging_diagnostics_condition_adaptive

            else -> 0
        }
    }
    return when (FrameworkChargingPolicy.entries.firstOrNull { it.token == value }) {
        FrameworkChargingPolicy.DEFAULT -> R.string.diag_policy_default

        FrameworkChargingPolicy.ADAPTIVE_AON -> R.string.diag_policy_fixed_target

        FrameworkChargingPolicy.ADAPTIVE_AC -> R.string.diag_policy_adaptive_ac

        FrameworkChargingPolicy.ADAPTIVE_LONGLIFE -> R.string.diag_charge_long_life

        FrameworkChargingPolicy.FORCE_FULL_CHARGE ->
            if (snapshot.fieldSources["charging_policy"] == "BatteryManager / BATTERY_PROPERTY_CHARGING_POLICY") {
                R.string.diag_google_force_full
            } else 0

        null -> 0
    }
}

private fun chargingStateLabel(snapshot: AdvancedBatterySnapshot): Int {
    val value = snapshot.chargingState?.trim()?.lowercase(Locale.ROOT)
    if (snapshot.fieldSources["charging_state"] in setOf(
            "ACTION_BATTERY_CHANGED / status",
            "dumpsys battery / status",
        )
    ) {
        return when (value?.toIntOrNull()?.let(AndroidBatteryStatus::fromCode)) {
            AndroidBatteryStatus.UNKNOWN -> R.string.status_unknown
            AndroidBatteryStatus.CHARGING -> R.string.status_charging
            AndroidBatteryStatus.DISCHARGING -> R.string.status_discharging
            AndroidBatteryStatus.NOT_CHARGING -> R.string.status_not_charging
            AndroidBatteryStatus.FULL -> R.string.status_fully_charged
            null -> 0
        }
    }
    if (snapshot.fieldSources["charging_state"] in setOf(
            "dumpsys battery / Charging state",
            "ACTION_BATTERY_CHANGED / android.os.extra.CHARGING_STATUS",
        )
    ) {
        val code = value?.toIntOrNull() ?: return 0
        return when (AndroidChargingProfile.fromCode(code)) {
            AndroidChargingProfile.UNKNOWN -> if (code == AndroidChargingProfile.UNKNOWN.code) {
                R.string.status_unknown
            } else 0

            AndroidChargingProfile.NORMAL -> R.string.normal

            AndroidChargingProfile.TOO_COLD -> R.string.diag_charging_too_cold

            AndroidChargingProfile.TOO_HOT -> R.string.diag_charging_too_hot

            AndroidChargingProfile.LONG_LIFE -> R.string.diag_charge_long_life

            AndroidChargingProfile.ADAPTIVE -> R.string.charging_diagnostics_condition_adaptive
        }
    }
    return when (value) {
        "unknown" -> R.string.status_unknown
        "charging" -> R.string.status_charging
        "discharging" -> R.string.status_discharging
        "not charging" -> R.string.status_not_charging
        "full" -> R.string.status_fully_charged
        else -> 0
    }
}

private fun capacityLevelLabel(value: String?): Int = when (value?.trim()?.lowercase(Locale.ROOT)) {
    "0", "unknown" -> R.string.status_unknown
    "1", "critical" -> R.string.diag_capacity_critical
    "2", "low" -> R.string.diag_capacity_low
    "3", "normal" -> R.string.normal
    "4", "high" -> R.string.diag_capacity_high
    "5", "full" -> R.string.status_fully_charged
    else -> 0
}

internal fun diagnosticGroupSources(group: DiagnosticGroup): String = group.rows.filter {
    (it.value != null || it.valueLabel != 0) && it.label != R.string.battery_power &&
        it.label != R.string.diag_field_estimated_health
}.map { row ->
    val source = when {
        row.oem != null -> row.oem.provider
        row.source.startsWith("cmd battery ") -> "cmd battery"
        row.source.startsWith("/sys/class/power_supply/") -> "/sys/class/power_supply"
        else -> row.source.substringBefore(" / ")
    }
    "$source (${diagnosticSourceName(row.accessMethod)})"
}.distinct().joinToString(" · ")

internal fun capacityHealth(snapshot: AdvancedBatterySnapshot): Double? {
    val sources = snapshot.fieldSources
    if (!sameCapacitySupply(sources["charge_full"], sources["charge_full_design"])) return null
    return capacityHealthPercent(snapshot.reportedFullChargeUah, snapshot.designChargeUah)
}

internal fun inconsistentCapacities(group: DiagnosticGroup): Boolean {
    val full = group.rows.firstOrNull { it.rawKey == "charge_full" }
    val design = group.rows.firstOrNull { it.rawKey == "charge_full_design" }
    return !(full == null || design == null) && full.accessMethod == design.accessMethod &&
        sameCapacitySupply(full.source, design.source) &&
        capacityHealthPercent(full.rawValue?.toLongOrNull(), design.rawValue?.toLongOrNull()) == null
}

private val capacityInteger = Regex("[+-]?[0-9]+")
private val capacityRangeUah = 1L..MAX_BATTERY_CAPACITY_UAH

private fun DiagnosticRow.withCapacityCheck(design: Long? = null): DiagnosticRow {
    val text = rawValue?.trim().orEmpty()
    val value = text.toLongOrNull()
    val message = when {
        value == null && !capacityInteger.matches(text) -> R.string.diag_capacity_malformed

        value !in capacityRangeUah -> R.string.diag_capacity_out_of_range

        design in capacityRangeUah && capacityHealthPercent(value, design) == null ->
            R.string.diag_capacity_inconsistent

        else -> 0
    }
    return copy(unit = "µAh", validationMessage = message)
}

private fun List<DiagnosticRow>.withCapacityChecks(): List<DiagnosticRow> {
    val rows = associateBy { it.rawKey }
    val supplies = AdvancedBatteryStatsCollector.batterySupplyNames(rows.mapValues { it.value.rawValue.orEmpty() })
    return map { row ->
        val supply = row.rawKey.substringBefore('/')
        if (supply !in supplies) return@map row
        fun other(key: String) = rows["$supply/$key"]?.takeUnless { it.retained || row.retained }
            ?.rawValue?.trim()?.toLongOrNull()

        when (row.rawKey.substringAfter('/')) {
            "charge_full" -> row.withCapacityCheck(other("charge_full_design"))

            "charge_full_design" -> row.withCapacityCheck()

            "charge_now" -> if (AdvancedBatteryStatsCollector.parseLong(row.rawValue) == 0L &&
                other("capacity") in 1L..FULL_BATTERY_PERCENT.toLong()
            ) {
                row.copy(validationMessage = R.string.diag_charge_now_inconsistent)
            } else row

            else -> row
        }
    }
}

internal fun filterRawGroups(groups: List<DiagnosticGroup>, query: String): List<DiagnosticGroup> {
    val trimmed = query.trim()
    return groups.map { group ->
        group.copy(rows = group.rows.filter { it.rawKey.contains(trimmed, ignoreCase = true) })
    }.filter { it.rows.isNotEmpty() }
}

private fun rawRows(
    keys: List<String>,
    values: List<String>,
    source: String,
    snapshot: AdvancedBatterySnapshot,
    access: String,
    missingKeys: List<String> = emptyList(),
) = (keys.zip(values) + missingKeys.map { it to null }).map { (key, value) ->
    val commandSource =
        key == AdvancedBatterySnapshot.DISCHARGE_PREDICTION ||
            key.startsWith("cmd battery ") || key.startsWith("dumpsys power / ") ||
            key.startsWith("${AdvancedBatterySnapshot.THERMAL_SERVICE} / ")
    val canonicalSource = when {
        commandSource -> key.substringBefore(" 2>")
        source == "/sys/class/power_supply" -> "$source/$key"
        else -> "$source / $key"
    }
    val check = snapshot.checks[canonicalSource]
    val time = snapshot.sourceReadTimes[canonicalSource]?.takeIf {
        value != null && check?.unsupported != true && it.wallMillis > 0
    }
    DiagnosticRow(
        0,
        key,
        value,
        value,
        "",
        if (commandSource) key else "$source / $key",
        time?.wallMillis ?: 0,
        access,
        observedElapsedMillis = time?.elapsedMillis,
        checkedAtMillis = check?.time?.wallMillis ?: time?.wallMillis ?: 0,
        checkedElapsedMillis = check?.time?.elapsedMillis ?: time?.elapsedMillis,
        checkFailed = check?.failed == true,
        checkUnsupported = check?.unsupported == true,
        retained = value != null && check?.unsupported != true && (check?.failed == true || check?.retained == true),
    )
}

private fun DiagnosticRow.includeInReport(section: DiagnosticSection, includeRaw: Boolean): Boolean {
    // Only the approved normalized projection of these vendor fields may leave the device.
    if (includeRaw) return !isRaw || oem == null || !isChargingDiagnostic(oem.provider, source)
    if (isRaw || section == DiagnosticSection.RAW || label == R.string.diag_battery_technology) return false
    if (oem != null && oem.sensitivity != "public") return false
    return section == DiagnosticSection.PREDICTOR || value != null || valueLabel != 0
}

internal fun diagnosticReport(
    groups: List<DiagnosticGroup>,
    label: (Int) -> String,
    includeRaw: Boolean,
    locale: Locale = Locale.getDefault(),
): String = buildString {
    groups.forEach { group ->
        val rows = group.rows.filter { it.includeInReport(group.section, includeRaw) }
        if (rows.isEmpty()) return@forEach
        appendLine(label(group.title))
        if (group.title == R.string.diag_section_capacity && inconsistentCapacities(group)) {
            appendLine(label(R.string.diag_capacity_inconsistent))
        }
        for (row in rows) {
            val checkStatus = when {
                row.oem != null -> row.oem.status
                row.checkFailed -> "failed"
                row.checkUnsupported -> "unavailable"
                else -> null
            }
            val value = formattedDiagnosticValue(row, label, locale) ?: when (checkStatus) {
                "failed" -> "<read failed>"
                "unavailable" -> "<unavailable>"
                else -> "<${checkStatus ?: "unsupported"}>"
            }
            appendLine("${row.rawKey}: $value")
            append(
                "  source=${row.source}; access=${diagnosticSourceName(
                    row.accessMethod,
                )}; observed_at=${row.observedAtMillis}",
            )
            if (includeRaw && (row.oem == null || row.isRaw)) append("; raw=${row.rawValue}")
            append("; unit=${row.unit}")
            if (row.validationMessage != 0) append("; validation=${label(row.validationMessage)}")
            if (row.checkedAtMillis > 0) append("; checked_at=${row.checkedAtMillis}")
            row.intervalMillis?.let { append("; interval_ms=$it") }
            if (row.observedElapsedMillis != null && group.section == DiagnosticSection.COMPONENTS && row.oem == null) {
                append("; source_elapsed_ms=${row.observedElapsedMillis}")
            }
            if (row.unconfirmedKey) append("; key_presence=unconfirmed")
            checkStatus?.let { append("; check=$it") }
            if (row.retained) append("; retained=true")
            row.oem?.let { details ->
                append("; provider=${details.provider}; schema=${details.schema}")
                details.kind?.let { append("; kind=$it") }
                details.scope?.let { append("; scope=$it") }
                details.channel?.let { append("; channel=$it") }
                details.uid?.takeIf { includeRaw || it in setOf(0, 2000) }
                    ?.let { append("; uid=$it") }
                details.normalizedValue?.let { append("; normalized=$it") }
                details.sourceTimestampMillis?.let { append("; source_at=$it") }
                details.sourceClock?.let { append("; source_clock=$it") }
                details.durationMillis?.let { append("; duration_ms=$it") }
                details.counterEpochMillis?.let { append("; epoch=$it") }
                details.note?.let { append("; interpretation=$it") }
            }
            appendLine()
        }
    }
}
