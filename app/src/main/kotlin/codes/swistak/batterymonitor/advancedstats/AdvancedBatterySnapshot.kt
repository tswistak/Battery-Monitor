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
package codes.swistak.batterymonitor.advancedstats

import android.os.Bundle
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemReading
import codes.swistak.batterymonitor.advancedstats.oem.readOemReadings
import codes.swistak.batterymonitor.advancedstats.oem.writeOemReadings
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import kotlin.math.roundToInt

internal const val MAX_BATTERY_CAPACITY_MAH = 100_000L
internal const val MAX_BATTERY_CAPACITY_UAH = MAX_BATTERY_CAPACITY_MAH * 1000L
internal const val FULL_BATTERY_PERCENT = 100
private const val MAX_ESTIMATED_HEALTH_PERCENT = 110.0

internal fun capacityHealthPercent(fullUah: Long?, designUah: Long?): Double? {
    if (fullUah == null || designUah == null) return null
    return if (fullUah in 1..MAX_BATTERY_CAPACITY_UAH && designUah in 1..MAX_BATTERY_CAPACITY_UAH) {
        (fullUah.toDouble() * FULL_BATTERY_PERCENT / designUah).takeIf { it in 1.0..MAX_ESTIMATED_HEALTH_PERCENT }
    } else null
}

internal fun sameCapacitySupply(fullSource: String?, designSource: String?): Boolean =
    fullSource != null && designSource != null && fullSource != designSource &&
        fullSource.startsWith("/sys/class/power_supply/") &&
        fullSource.substringBeforeLast('/') == designSource.substringBeforeLast('/')

internal data class DiagnosticCheck(
    val time: BatteryMeasurementTime,
    val failed: Boolean = false,
    val retained: Boolean = false,
    val unsupported: Boolean = false,
)

internal class AdvancedBatterySnapshot {
    companion object {
        const val ACCESS_ROOT: String = "root"
        const val ACCESS_SHIZUKU: String = "shizuku"
        const val ACCESS_ADB: String = "adb"
        const val THERMAL_SERVICE = "dumpsys thermalservice"

        const val DISCHARGE_PREDICTION = "PowerManager / getBatteryDischargePrediction"

        private const val KEY_ACCESS_METHOD = "access_method"
        private const val KEY_REMOTE_UID = "remote_uid"
        private const val KEY_SHIZUKU_VERSION = "shizuku_version"
        private const val KEY_CHARGE_COUNTER_UAH = "charge_counter_uah"
        private const val KEY_CURRENT_NOW_UA = "current_now_ua"
        private const val KEY_CURRENT_AVERAGE_UA = "current_average_ua"
        private const val KEY_ENERGY_COUNTER_NWH = "energy_counter_nwh"
        private const val KEY_CYCLE_COUNT = "cycle_count"
        private const val KEY_FULL_CHARGE_UAH = "full_charge_uah"
        private const val KEY_DESIGN_CHARGE_UAH = "design_charge_uah"
        private const val KEY_MAX_CHARGING_CURRENT_UA = "max_charging_current_ua"
        private const val KEY_MAX_CHARGING_VOLTAGE_UV = "max_charging_voltage_uv"
        private const val KEY_CHARGING_POLICY = "charging_policy"
        private const val KEY_CHARGING_STATE = "charging_state"
        private const val KEY_CAPACITY_LEVEL = "capacity_level"
        private const val KEY_REPORTED_CAPACITY_PERCENT = "reported_capacity_percent"
        private const val KEY_STATE_OF_HEALTH_PERCENT = "state_of_health_percent"
        private const val KEY_CHARGE_TIME_REMAINING_MS = "charge_time_remaining_ms"
        private const val KEY_SERVICE_LABELS = "service_labels"
        private const val KEY_SERVICE_VALUES = "service_values"
        private const val KEY_SYSFS_LABELS = "sysfs_labels"
        private const val KEY_SYSFS_VALUES = "sysfs_values"
        private const val KEY_METADATA_LABELS = "metadata_labels"
        private const val KEY_METADATA_VALUES = "metadata_values"

        fun fromBundle(bundle: Bundle): AdvancedBatterySnapshot {
            val snapshot = AdvancedBatterySnapshot()

            snapshot.capturedAtMillis = bundle.getLong("captured_at")
            snapshot.sourceReadTimes.putAll(BatteryMeasurementTime.readMap(bundle.getBundle("source_read_times")))
            bundle.getBundle("diagnostic_checks")?.let { checks ->
                checks.keySet().forEach { key ->
                    checks.getBundle(key)?.let { check ->
                        BatteryMeasurementTime.fromBundle(check)?.let { time ->
                            snapshot.checks[key] = DiagnosticCheck(
                                time,
                                check.getBoolean("failed"),
                                check.getBoolean("retained"),
                                check.getBoolean("unsupported"),
                            )
                        }
                    }
                }
            }
            bundle.getBundle("field_sources")?.let { sources ->
                sources.keySet().forEach { key ->
                    sources.getString(key)?.let { snapshot.fieldSources[key] = it }
                }
            }
            snapshot.accessMethod = bundle.getString(KEY_ACCESS_METHOD)
            snapshot.remoteUid = bundle.getInt(KEY_REMOTE_UID, -1)
            snapshot.shizukuVersion = bundle.getInt(KEY_SHIZUKU_VERSION, -1)
            snapshot.chargeCounterUah = getLong(bundle, KEY_CHARGE_COUNTER_UAH)
            snapshot.currentNowUa = getLong(bundle, KEY_CURRENT_NOW_UA)
            snapshot.currentAverageUa = getLong(bundle, KEY_CURRENT_AVERAGE_UA)
            snapshot.energyCounterNwh = getLong(bundle, KEY_ENERGY_COUNTER_NWH)
            snapshot.cycleCount = getLong(bundle, KEY_CYCLE_COUNT)
            snapshot.fullChargeUah = getLong(bundle, KEY_FULL_CHARGE_UAH)
            snapshot.designChargeUah = getLong(bundle, KEY_DESIGN_CHARGE_UAH)
            snapshot.maxChargingCurrentUa = getLong(bundle, KEY_MAX_CHARGING_CURRENT_UA)
            snapshot.maxChargingVoltageUv = getLong(bundle, KEY_MAX_CHARGING_VOLTAGE_UV)
            snapshot.chargingPolicy = bundle.getString(KEY_CHARGING_POLICY)
            snapshot.chargingState = bundle.getString(KEY_CHARGING_STATE)
            snapshot.capacityLevel = bundle.getString(KEY_CAPACITY_LEVEL)
            snapshot.reportedCapacityPercent =
                if (bundle.containsKey(KEY_REPORTED_CAPACITY_PERCENT)) bundle.getInt(
                    KEY_REPORTED_CAPACITY_PERCENT,
                )
                else null
            snapshot.stateOfHealthPercent =
                if (bundle.containsKey(KEY_STATE_OF_HEALTH_PERCENT)) bundle.getInt(
                    KEY_STATE_OF_HEALTH_PERCENT,
                )
                else null
            snapshot.chargeTimeRemainingMs = getLong(bundle, KEY_CHARGE_TIME_REMAINING_MS)
            val serviceLabels = bundle.getStringArrayList(KEY_SERVICE_LABELS)
            val serviceValues = bundle.getStringArrayList(KEY_SERVICE_VALUES)
            val sysfsLabels = bundle.getStringArrayList(KEY_SYSFS_LABELS)
            val sysfsValues = bundle.getStringArrayList(KEY_SYSFS_VALUES)
            val metadataLabels = bundle.getStringArrayList(KEY_METADATA_LABELS)
            val metadataValues = bundle.getStringArrayList(KEY_METADATA_VALUES)
            if (serviceLabels != null) snapshot.serviceLabels = serviceLabels
            if (serviceValues != null) snapshot.serviceValues = serviceValues
            if (sysfsLabels != null) snapshot.sysfsLabels = sysfsLabels
            if (sysfsValues != null) snapshot.sysfsValues = sysfsValues
            if (metadataLabels != null) snapshot.metadataLabels = metadataLabels
            if (metadataValues != null) snapshot.metadataValues = metadataValues
            snapshot.oemReadings = bundle.readOemReadings()

            return snapshot
        }

        private fun putLong(bundle: Bundle, key: String?, value: Long?) {
            if (value != null) bundle.putLong(key, value)
        }

        private fun getLong(bundle: Bundle, key: String?): Long? {
            return if (bundle.containsKey(key)) bundle.getLong(key) else null
        }
    }

    var capturedAtMillis: Long = 0
    val sourceReadTimes = linkedMapOf<String, BatteryMeasurementTime>()
    val checks = linkedMapOf<String, DiagnosticCheck>()
    var oemReadings: List<OemReading> = emptyList()

    fun recordCheck(
        source: String,
        fields: Collection<String>,
        time: BatteryMeasurementTime,
        failed: Boolean,
        unsupported: Boolean = false,
    ) {
        if (Thread.currentThread().isInterrupted) return
        val check = DiagnosticCheck(time, failed, unsupported = unsupported)
        checks[source] = check
        fields.forEach { checks[it] = check }
    }

    fun retainFailedReadingsFrom(previous: AdvancedBatterySnapshot?): AdvancedBatterySnapshot {
        if (previous == null) return this
        val previousOem = previous.oemReadings.associateBy { it.key }
        val oemFailedAttempts = oemReadings.filter { reading ->
            reading.key in previousOem && reading.latestAvailability in setOf(
                OemAvailability.FAILED,
                OemAvailability.NOT_READY,
            )
        }.associateBy { it.raw.path }

        fun <T> keep(key: String, current: T?, old: T?, assign: (T) -> Unit) {
            val previousSource = previous.fieldSources[key]
            val check = (
                if (previousSource != null) {
                    checks[previousSource] ?: oemFailedAttempts[previousSource]?.attempt?.let {
                        DiagnosticCheck(it, failed = true)
                    }
                } else checks[key]
                ) ?: return
            if (current != null || old == null || !check.failed) return
            assign(old)
            previousSource?.let { source ->
                fieldSources[key] = source
                previous.sourceReadTimes[source]?.let { sourceReadTimes[source] = it }
            }
            checks[key] = check.copy(retained = true)
        }
        keep("charge_counter", chargeCounterUah, previous.chargeCounterUah) {
            chargeCounterUah = it
        }
        keep("current_now", currentNowUa, previous.currentNowUa) { currentNowUa = it }
        keep("current_average", currentAverageUa, previous.currentAverageUa) {
            currentAverageUa = it
        }
        keep("energy_counter", energyCounterNwh, previous.energyCounterNwh) {
            energyCounterNwh = it
        }
        keep("cycle_count", cycleCount, previous.cycleCount) { cycleCount = it }
        keep("charge_full", reportedFullChargeUah, previous.reportedFullChargeUah) { fullChargeUah = it }
        keep("charge_full_design", designChargeUah, previous.designChargeUah) {
            designChargeUah = it
        }
        keep(
            "capacity",
            reportedCapacityPercent,
            previous.reportedCapacityPercent,
        ) { reportedCapacityPercent = it }
        keep(
            "state_of_health",
            stateOfHealthPercent,
            previous.stateOfHealthPercent,
        ) { stateOfHealthPercent = it }
        keep(
            "charge_time_remaining",
            chargeTimeRemainingMs,
            previous.chargeTimeRemainingMs,
        ) { chargeTimeRemainingMs = it }
        keep(
            "max_charging_current",
            maxChargingCurrentUa,
            previous.maxChargingCurrentUa,
        ) { maxChargingCurrentUa = it }
        keep(
            "max_charging_voltage",
            maxChargingVoltageUv,
            previous.maxChargingVoltageUv,
        ) { maxChargingVoltageUv = it }
        keep("charging_policy", chargingPolicy, previous.chargingPolicy) { chargingPolicy = it }
        keep("charging_state", chargingState, previous.chargingState) { chargingState = it }
        keep("capacity_level", capacityLevel, previous.capacityLevel) { capacityLevel = it }
        fun keepRows(
            labels: ArrayList<String>,
            values: ArrayList<String>,
            oldLabels: ArrayList<String>,
            oldValues: ArrayList<String>,
            source: String,
        ) {
            oldLabels.zip(oldValues).forEach { (key, value) ->
                val canonical = when {
                    key == DISCHARGE_PREDICTION -> key
                    key.startsWith("dumpsys power / ") -> key
                    key.startsWith("$THERMAL_SERVICE / ") -> key
                    key.startsWith("cmd battery ") -> key.substringBefore(" 2>")
                    source == "/sys/class/power_supply" -> "$source/$key"
                    else -> "$source / $key"
                }
                val check =
                    checks[canonical] ?: checks[canonical.substringBefore(" / ")] ?: checks[source]
                        ?: return@forEach
                if (key in labels || !check.failed) return@forEach
                if (previous.checks[canonical]?.unsupported == true) return@forEach
                labels.add(key)
                values.add(value)
                previous.sourceReadTimes[canonical]?.let { sourceReadTimes[canonical] = it }
                checks[canonical] = check.copy(retained = true)
            }
        }
        keepRows(
            serviceLabels,
            serviceValues,
            previous.serviceLabels,
            previous.serviceValues,
            if (accessMethod == "Android") "ACTION_BATTERY_CHANGED" else "dumpsys battery",
        )
        keepRows(
            sysfsLabels,
            sysfsValues,
            previous.sysfsLabels,
            previous.sysfsValues,
            "/sys/class/power_supply",
        )
        keepRows(
            metadataLabels,
            metadataValues,
            previous.metadataLabels,
            previous.metadataValues,
            "BatteryManager",
        )
        oemReadings = oemReadings.map { it.retaining(previousOem[it.key]) }
        return this
    }

    val fieldSources = linkedMapOf<String, String>()

    var accessMethod: String? = null
    var remoteUid: Int = -1
    var shizukuVersion: Int = -1
    var chargeCounterUah: Long? = null
    var currentNowUa: Long? = null
    var currentAverageUa: Long? = null
    var energyCounterNwh: Long? = null
    var cycleCount: Long? = null

    // Keep the reported number for Diagnostics and IPC. Validate on access because
    // either field can arrive first or be retained from an earlier failed refresh.
    var reportedFullChargeUah: Long? = null
        private set
    var fullChargeUah: Long?
        get() = reportedFullChargeUah?.takeIf { full ->
            full in 1..MAX_BATTERY_CAPACITY_UAH && (
                designChargeUah == null ||
                    !sameCapacitySupply(fieldSources["charge_full"], fieldSources["charge_full_design"]) ||
                    capacityHealthPercent(full, designChargeUah) != null
                )
        }
        set(value) {
            reportedFullChargeUah = value
        }

    var designChargeUah: Long? = null
    var maxChargingCurrentUa: Long? = null
    var maxChargingVoltageUv: Long? = null
    var chargingPolicy: String? = null
    var chargingState: String? = null
    var capacityLevel: String? = null
    var reportedCapacityPercent: Int? = null
    var stateOfHealthPercent: Int? = null
    var chargeTimeRemainingMs: Long? = null
    var serviceLabels = ArrayList<String>()
    var serviceValues = ArrayList<String>()
    var sysfsLabels = ArrayList<String>()
    var sysfsValues = ArrayList<String>()
    var metadataLabels = ArrayList<String>()
    var metadataValues = ArrayList<String>()

    fun thermalBatteryTemperature(): Pair<Int, String>? {
        val sensors = metadataLabels.mapIndexedNotNull { index, key ->
            if (!key.startsWith("$THERMAL_SERVICE / ") || !key.endsWith(" / temperature")) return@mapIndexedNotNull null
            val degrees =
                metadataValues.getOrNull(index)?.toDoubleOrNull() ?: return@mapIndexedNotNull null
            if (degrees !in -100.0..200.0) return@mapIndexedNotNull null
            (degrees * 10).roundToInt() to key
        }
        return sensors.firstOrNull {
            it.second.equals(
                "$THERMAL_SERVICE / battery / temperature",
                ignoreCase = true,
            )
        } ?: sensors.singleOrNull()
    }

    fun hasStats(): Boolean =
        oemReadings.any { it.raw.value != null || it.measurements.isNotEmpty() } || chargeCounterUah != null ||
            currentNowUa != null ||
            currentAverageUa != null ||
            energyCounterNwh != null ||
            cycleCount != null ||
            fullChargeUah != null ||
            designChargeUah != null ||
            maxChargingCurrentUa != null ||
            maxChargingVoltageUv != null ||
            chargingPolicy != null ||
            chargingState != null ||
            capacityLevel != null ||
            reportedCapacityPercent != null ||
            stateOfHealthPercent != null ||
            chargeTimeRemainingMs != null ||
            serviceLabels.isNotEmpty() ||
            sysfsLabels.isNotEmpty() ||
            metadataLabels.any { label ->
                checks["BatteryManager / $label"]?.unsupported != true
            }

    fun toBundle(): Bundle {
        val bundle = Bundle()
        bundle.putLong("captured_at", capturedAtMillis)
        bundle.putBundle(
            "source_read_times",
            Bundle().apply {
                sourceReadTimes.forEach { (source, time) -> putBundle(source, time.toBundle()) }
            },
        )
        bundle.putBundle(
            "diagnostic_checks",
            Bundle().apply {
                checks.forEach { (source, check) ->
                    putBundle(
                        source,
                        check.time.toBundle().apply {
                            putBoolean("failed", check.failed)
                            putBoolean("retained", check.retained)
                            putBoolean("unsupported", check.unsupported)
                        },
                    )
                }
            },
        )
        bundle.putBundle(
            "field_sources",
            Bundle().apply { fieldSources.forEach { (key, value) -> putString(key, value) } },
        )

        if (accessMethod != null) bundle.putString(KEY_ACCESS_METHOD, accessMethod)
        bundle.putInt(KEY_REMOTE_UID, remoteUid)
        bundle.putInt(KEY_SHIZUKU_VERSION, shizukuVersion)
        putLong(bundle, KEY_CHARGE_COUNTER_UAH, chargeCounterUah)
        putLong(bundle, KEY_CURRENT_NOW_UA, currentNowUa)
        putLong(bundle, KEY_CURRENT_AVERAGE_UA, currentAverageUa)
        putLong(bundle, KEY_ENERGY_COUNTER_NWH, energyCounterNwh)
        putLong(bundle, KEY_CYCLE_COUNT, cycleCount)
        putLong(bundle, KEY_FULL_CHARGE_UAH, reportedFullChargeUah)
        putLong(bundle, KEY_DESIGN_CHARGE_UAH, designChargeUah)
        putLong(bundle, KEY_MAX_CHARGING_CURRENT_UA, maxChargingCurrentUa)
        putLong(bundle, KEY_MAX_CHARGING_VOLTAGE_UV, maxChargingVoltageUv)
        if (chargingPolicy != null) bundle.putString(KEY_CHARGING_POLICY, chargingPolicy)
        if (chargingState != null) bundle.putString(KEY_CHARGING_STATE, chargingState)
        if (capacityLevel != null) bundle.putString(KEY_CAPACITY_LEVEL, capacityLevel)
        if (reportedCapacityPercent != null) bundle.putInt(
            KEY_REPORTED_CAPACITY_PERCENT,
            reportedCapacityPercent!!,
        )
        if (stateOfHealthPercent != null) bundle.putInt(
            KEY_STATE_OF_HEALTH_PERCENT,
            stateOfHealthPercent!!,
        )
        putLong(bundle, KEY_CHARGE_TIME_REMAINING_MS, chargeTimeRemainingMs)
        bundle.putStringArrayList(KEY_SERVICE_LABELS, serviceLabels)
        bundle.putStringArrayList(KEY_SERVICE_VALUES, serviceValues)
        bundle.putStringArrayList(KEY_SYSFS_LABELS, sysfsLabels)
        bundle.putStringArrayList(KEY_SYSFS_VALUES, sysfsValues)
        bundle.putStringArrayList(KEY_METADATA_LABELS, metadataLabels)
        bundle.putStringArrayList(KEY_METADATA_VALUES, metadataValues)
        oemReadings.writeOemReadings(bundle)

        return bundle
    }
}
