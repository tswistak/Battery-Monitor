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

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import codes.swistak.batterymonitor.advancedstats.oem.DiagnosticProbe
import codes.swistak.batterymonitor.advancedstats.oem.KernelContextSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemReadTransport
import codes.swistak.batterymonitor.advancedstats.oem.OemTelemetry
import codes.swistak.batterymonitor.advancedstats.oem.ServiceDiagnosticsSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OnePlusQpnpChargerSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OnePlusQpnpSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OnyxFrontlightSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherLenovoSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.SamsungProtectionSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.SamsungSm8550Source
import codes.swistak.batterymonitor.advancedstats.oem.providers.hasPixelBattery
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.common.PrivilegedShellExecutor
import codes.swistak.batterymonitor.common.getIntPropertyCompat
import codes.swistak.batterymonitor.monitoring.BatteryCurrent
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import java.io.File

internal object AdvancedBatteryStatsCollector {
    private const val BATTERY_PROPERTY_MANUFACTURING_DATE = 7
    private const val BATTERY_PROPERTY_FIRST_USAGE_DATE = 8
    internal const val BATTERY_PROPERTY_CHARGING_POLICY = 9
    internal const val BATTERY_PROPERTY_STATE_OF_HEALTH = 10
    private const val BATTERY_PROPERTY_SERIAL_NUMBER = 11
    private const val BATTERY_PROPERTY_PART_STATUS = 12
    private const val BATTERY_PROPERTY_MANUFACTURER = 13
    private const val BATTERY_PROPERTY_MODEL_NAME = 14
    private const val BATTERY_PROPERTY_VOLTAGE_MIN_DESIGN = 15
    private const val SYSFS_ROOT = "/sys/class/power_supply"
    private val SYSFS_FALLBACK_DIRS = arrayOf(
        "$SYSFS_ROOT/battery",
        "$SYSFS_ROOT/bms",
        "$SYSFS_ROOT/usb",
        "$SYSFS_ROOT/main",
        "$SYSFS_ROOT/wireless",
    )
    private const val MAX_POWER_SUPPLIES = 24
    private const val MAX_GENERIC_PROPERTY_BYTES = 1024

    private val MONITORING_SERVICE_FIELDS = setOf(
        "Charge counter",
        "voltage",
        "temperature",
        "health",
        "status",
        "level",
        "scale",
        "plugged",
        "AC powered",
        "USB powered",
        "Wireless powered",
        "Dock powered",
    )
    private val MONITORING_SYSFS_FIELDS = listOf(
        "current_now",
        "current_avg",
        "charge_counter",
        "voltage_now",
        "temp",
        "health",
        "status",
        "capacity",
    )
    private const val MONITORING_FILE_MARKER = "__BATTERY_MONITOR_FILE__"
    private val serviceFields = mapOf(
        "Charge counter" to "charge_counter",
        "voltage" to "voltage",
        "temperature" to "temperature",
        "health" to "health",
        "status" to "charging_state",
        "level / scale" to "capacity",
        "plugged" to "plugged",
        "Max charging current" to "max_charging_current",
        "Max charging voltage" to "max_charging_voltage",
        "Charging policy" to "charging_policy",
        "Charging state" to "charging_state",
        "capacity level" to "capacity_level",
    )

    private fun sysfsField(path: String): String = when (val name = path.substringAfterLast('/')) {
        "current_avg" -> "current_average"
        "energy_now" -> "energy_counter"
        "voltage_now" -> "voltage"
        "temp" -> "temperature"
        "time_to_full_now" -> "charge_time_remaining"
        "status" -> "charging_state"
        else -> name
    }

    private fun recordServiceCheck(
        snapshot: AdvancedBatterySnapshot,
        source: String,
        time: BatteryMeasurementTime,
        failed: Boolean,
    ) {
        snapshot.recordCheck(source, emptyList(), time, failed)
        serviceFields.forEach { (key, field) ->
            snapshot.recordCheck("$source / $key", listOf(field), time, failed)
        }
    }

    fun collectMonitoring(
        executor: CommandExecutor,
        context: Context? = null,
        now: () -> BatteryMeasurementTime = { BatteryMeasurementTime.now() },
        capabilities: MonitoringBatteryCapabilities? = null,
        readBatteryManager: ((AdvancedBatterySnapshot) -> Unit)? = null,
    ): AdvancedBatterySnapshot = if (capabilities == null) {
        collectMonitoringFields(executor, context, now, null, readBatteryManager)
    } else synchronized(capabilities) {
        collectMonitoringFields(executor, context, now, capabilities, readBatteryManager)
    }

    private fun collectMonitoringFields(
        executor: CommandExecutor,
        context: Context?,
        now: () -> BatteryMeasurementTime,
        capabilities: MonitoringBatteryCapabilities?,
        readBatteryManager: ((AdvancedBatterySnapshot) -> Unit)?,
    ): AdvancedBatterySnapshot {
        val snapshot = AdvancedBatterySnapshot()
        val device = OemDevice.current()
        if (readBatteryManager == null) {
            collectBatteryManagerFields(snapshot, context, false, now, forMonitoring = true)
        } else {
            readBatteryManager(snapshot)
        }
        val dumpTime = now()
        val rawDump = executor.runRaw("dumpsys battery")
        val batteryDump =
            parseDump(rawDump).filterKeys { it in MONITORING_SERVICE_FIELDS }.toMutableMap()
        recordServiceCheck(snapshot, "dumpsys battery", dumpTime, rawDump == null)
        collectServiceFields(snapshot, batteryDump, dumpTime)

        val cachedTopology = capabilities?.topology()
        val metadata: Map<String, String>
        val batterySupplies: List<String>
        if (cachedTopology != null) {
            metadata = cachedTopology.metadata
            batterySupplies = cachedTopology.supplies
            snapshot.sourceReadTimes.putAll(cachedTopology.sourceReadTimes)
        } else {
            val supplies = discoverSysfsDirs(executor).map { it.substringAfterLast('/') }
            metadata = readMonitoringFiles(snapshot, executor, supplies.map { "$it/type" }, now)
            val classified = metadata.toMutableMap().apply {
                supplies.forEach { put("$it/", "") }
            }
            batterySupplies = batterySupplyNames(classified)
            if (capabilities != null) {
                val classification =
                    metadata.filterKeys { it.substringBefore('/') in batterySupplies }
                capabilities.rememberTopology(
                    MonitoringBatteryCapabilities.Topology(
                        batterySupplies,
                        classification,
                        snapshot.sourceReadTimes.filterKeys {
                            it.removePrefix("$SYSFS_ROOT/") in classification
                        },
                    ),
                )
            }
        }
        val candidatePaths = batterySupplies.flatMap { supply ->
            MONITORING_SYSFS_FIELDS.filter { PowerSupplyReadPolicy.allows(supply, it, device) }
                .map { "$supply/$it" }
        }
        val paths = capabilities?.pathsToRead(candidatePaths) ?: candidatePaths
        val measurements = readMonitoringFiles(snapshot, executor, paths, now)
        capabilities?.recordPaths(paths, measurements)
        val fields =
            metadata.filterKeys { it.substringBefore('/') in batterySupplies } + measurements
        snapshot.sysfsLabels.addAll(fields.keys)
        snapshot.sysfsValues.addAll(fields.values)
        projectCollectedFields(snapshot, batteryDump)

        if (snapshot.currentNowUa == null) snapshot.currentNowUa = commandProperty(
            snapshot,
            executor,
            "current_now",
            now,
            BatteryCurrent::isValidMicroAmps,
            capabilities,
        )
        if (snapshot.currentAverageUa == null) snapshot.currentAverageUa = commandProperty(
            snapshot,
            executor,
            "current_average",
            now,
            BatteryCurrent::isValidMicroAmps,
            capabilities,
        )
        if (snapshot.chargeCounterUah == null) snapshot.chargeCounterUah =
            commandProperty(snapshot, executor, "charge_counter", now, { it >= 0 }, capabilities)
                ?: parseLong(batteryDump["Charge counter"])?.takeIf { it >= 0 }?.also {
                    snapshot.fieldSources["charge_counter"] = "dumpsys battery / Charge counter"
                }
        snapshot.capturedAtMillis = System.currentTimeMillis()
        return snapshot
    }

    private fun readMonitoringFiles(
        snapshot: AdvancedBatterySnapshot,
        executor: CommandExecutor,
        relativePaths: List<String>,
        now: () -> BatteryMeasurementTime,
    ): Map<String, String> {
        if (relativePaths.isEmpty()) return emptyMap()
        val paths = relativePaths.map { "$SYSFS_ROOT/$it" }
        val command = $$"""
            for battery_file in $${paths.joinToString(" ") { "'$it'" }}; do
                [ -r "$battery_file" ] || continue
                printf '\n$$MONITORING_FILE_MARKER%s\n' "$battery_file"
                head -c $$MAX_GENERIC_PROPERTY_BYTES "$battery_file" 2>/dev/null
                printf '\n'
            done
        """.trimIndent()
        val readTime = now()
        val output = executor.runRaw(command)
        paths.forEach { path ->
            snapshot.recordCheck(path, listOf(sysfsField(path)), readTime, output == null)
        }
        if (output == null) return emptyMap()
        val fields = linkedMapOf<String, String>()
        var path: String? = null
        val value = StringBuilder()
        fun addField() {
            val key = path?.takeIf { it in paths }?.removePrefix("$SYSFS_ROOT/") ?: return
            value.toString().trim().takeIf(String::isNotEmpty)?.let {
                fields[key] = it
                snapshot.sourceReadTimes["$SYSFS_ROOT/$key"] = readTime
            }
        }
        output.lineSequence().forEach { line ->
            if (line.startsWith(MONITORING_FILE_MARKER)) {
                addField()
                path = line.removePrefix(MONITORING_FILE_MARKER)
                value.setLength(0)
            } else if (path != null) value.appendLine(line)
        }
        addField()
        return fields
    }

    private fun commandProperty(
        snapshot: AdvancedBatterySnapshot,
        executor: CommandExecutor,
        key: String,
        now: () -> BatteryMeasurementTime,
        valid: (Long) -> Boolean = { true },
        capabilities: MonitoringBatteryCapabilities? = null,
    ): Long? {
        val commands = if (key == "current_now" || key == "current_average") {
            listOf("cmd battery get -f $key", "cmd battery get $key")
        } else listOf("cmd battery get $key")
        for (command in commands) {
            if (capabilities?.mayTryCommand(command) == false) continue
            val readTime = now()
            val raw = executor.runRaw("$command 2>/dev/null")
            snapshot.recordCheck(command, listOf(key), readTime, raw == null)
            val value = parseLong(raw)
            capabilities?.recordCommand(command, value != null && valid(value))
            value?.let {
                addLabeledValue(snapshot.metadataLabels, snapshot.metadataValues, command, raw)
                snapshot.sourceReadTimes[command] = readTime
                if (valid(it)) {
                    snapshot.fieldSources[key] = command
                    return it
                }
            }
        }
        return null
    }

    fun collect(
        executor: CommandExecutor,
        accessMethod: String?,
        remoteUid: Int,
        context: Context?,
        allowPrivilegedBatteryApi: Boolean,
        now: () -> BatteryMeasurementTime = { BatteryMeasurementTime.now() },
        readServiceDump: Boolean = true,
        readBatteryManager: ((AdvancedBatterySnapshot) -> Unit)? = null,
        installedApk: String? = null,
        device: OemDevice = OemDevice.current(),
        explicitRefresh: Boolean = false,
    ): AdvancedBatterySnapshot {
        val snapshot = AdvancedBatterySnapshot()
        snapshot.accessMethod = accessMethod
        snapshot.remoteUid = remoteUid
        val dumpTime = now()
        val rawDump = if (readServiceDump) executor.runRaw("dumpsys battery") else null
        if (readServiceDump) recordServiceCheck(snapshot, "dumpsys battery", dumpTime, rawDump == null)
        val batteryDump = parseDump(rawDump)

        fun property(key: String, valid: (Long) -> Boolean = { true }): Long? =
            commandProperty(snapshot, executor, key, now, valid)

        snapshot.chargeCounterUah = property("charge_counter") { it >= 0 }
        snapshot.currentNowUa = property("current_now", BatteryCurrent::isValidMicroAmps)
        snapshot.currentAverageUa = property("current_average", BatteryCurrent::isValidMicroAmps)
        snapshot.energyCounterNwh = property("energy_counter") { it >= 0 }
        projectServiceFields(snapshot, batteryDump)
        if (readBatteryManager == null) {
            collectBatteryManagerFields(snapshot, context, allowPrivilegedBatteryApi, now)
        } else {
            readBatteryManager(snapshot)
        }
        collectServiceFields(snapshot, batteryDump, dumpTime)
        val entries = collectSysfsFields(snapshot, executor, now, device, explicitRefresh)
        collectOem(
            snapshot, executor, context, now, device, batteryDump, dumpTime, installedApk, explicitRefresh,
            rawDump = rawDump, manualBatteryEntries = entries.takeIf { explicitRefresh },
        )
        projectCollectedFields(snapshot, batteryDump)
        OemTelemetry.fillBatteryStatistics(snapshot)

        snapshot.capturedAtMillis = System.currentTimeMillis()
        return snapshot
    }

    enum class AdbMode { MONITORING, DIAGNOSTICS, MANUAL_REFRESH }

    fun collectAdb(
        context: Context,
        grants: Set<AdbBatteryPermission>,
        executor: CommandExecutor = PrivilegedShellExecutor(),
        now: () -> BatteryMeasurementTime = { BatteryMeasurementTime.now() },
        mode: AdbMode = AdbMode.DIAGNOSTICS,
    ): AdvancedBatterySnapshot {
        val forMonitoring = mode == AdbMode.MONITORING
        val explicitRefresh = mode == AdbMode.MANUAL_REFRESH
        val snapshot = AdvancedBatterySnapshot().apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ADB
            remoteUid = android.os.Process.myUid()
        }
        if (AdbBatteryPermission.DUMP in grants) {
            val readTime = now()
            val rawDump = executor.runRaw("dumpsys battery")
            val fields = parseDump(rawDump)
            if (fields.isEmpty()) {
                snapshot.recordCheck("dumpsys battery", emptyList(), readTime, true)
                collectPowerServiceFields(snapshot, executor, now)
            } else {
                recordServiceCheck(snapshot, "dumpsys battery", readTime, false)
                collectServiceFields(snapshot, fields, readTime)
                projectServiceFields(snapshot, fields)
                projectCollectedFields(snapshot, fields)
            }
            if (!forMonitoring && (fields.isNotEmpty() || explicitRefresh)) {
                collectOem(
                    snapshot, null, context, now, OemDevice.current(), fields, readTime,
                    explicitRefresh = explicitRefresh,
                    rawDump = rawDump,
                    adbCapacity = { readAdbCapacity(context, executor) },
                )
                OemTelemetry.fillBatteryStatistics(snapshot)
            }
            val hasServiceTemperature =
                fields["temperature"]?.toIntOrNull()?.let { it in -1000..2000 } == true
            if (Build.VERSION.SDK_INT >= 29 && (!forMonitoring || !hasServiceTemperature)) {
                collectThermalServiceFields(snapshot, executor, now)
            }
        }
        if (AdbBatteryPermission.BATTERY_STATS in grants) {
            collectBatteryManagerFields(snapshot, context, true, now, protectedOnly = true)
        }
        snapshot.capturedAtMillis = System.currentTimeMillis()
        return snapshot
    }

    private fun readAdbCapacity(context: Context, executor: CommandExecutor): String? {
        fun allowed() = executor.isValid && !Thread.currentThread().isInterrupted &&
            AdbBatteryPermission.DUMP.isGranted(context)
        return if (allowed()) executor.runRaw(DiagnosticProbe.ANDROID.command)?.takeIf { allowed() } else null
    }

    private val thermalBatterySensor = Regex(
        """Temperature\{mValue=([^,]+), mType=2, mName=([^,}]+), mStatus=(\d+)\}""",
    )

    private fun collectThermalServiceFields(
        snapshot: AdvancedBatterySnapshot,
        executor: CommandExecutor,
        now: () -> BatteryMeasurementTime,
    ) {
        val service = AdvancedBatterySnapshot.THERMAL_SERVICE
        val time = now()
        val dump = executor.runRaw(service).orEmpty()
        val header = "Current temperatures from HAL:"
        val failed = !dump.lineSequence().any { it.trim() == header }
        snapshot.recordCheck(service, emptyList(), time, failed)
        if (failed) return

        dump.lineSequence().map(String::trim).dropWhile { it != header }.drop(1)
            .takeWhile { it.startsWith("Temperature{") }.forEach { line ->
                val sensor = thermalBatterySensor.matchEntire(line) ?: return@forEach
                val (degrees, name, status) = sensor.destructured
                fun record(field: String, value: String) {
                    val source = "$service / $name / $field"
                    addLabeledValue(snapshot.metadataLabels, snapshot.metadataValues, source, value)
                    snapshot.sourceReadTimes[source] = time
                    snapshot.recordCheck(source, emptyList(), time, false)
                }
                if (degrees.toDoubleOrNull()
                        ?.let { it in -100.0..200.0 } == true
                ) record("temperature", degrees)
                if (status.toIntOrNull()?.let { it in 0..6 } == true) record(
                    "throttling status",
                    status,
                )
            }
    }

    private fun collectPowerServiceFields(
        snapshot: AdvancedBatterySnapshot,
        executor: CommandExecutor,
        now: () -> BatteryMeasurementTime,
    ) {
        // Stock SELinux policies can hide the battery service from the app UID even with DUMP.
        val time = now()
        val dump = executor.runRaw("dumpsys power").orEmpty()
        val failed = dump.lineSequence().none { it.trim() == "Power Manager State:" }
        val batteryFields = setOf(
            "mIsPowered",
            "mPlugType",
            "mBatteryLevel",
            "mBatteryLevelLow",
            "mSettingBatterySaverTriggerThreshold",
        )
        snapshot.recordCheck("dumpsys power", listOf("capacity"), time, failed)
        batteryFields.forEach {
            snapshot.recordCheck(
                "dumpsys power / $it",
                emptyList(),
                time,
                failed,
            )
        }
        if (failed) return
        dump.lineSequence().forEach { line ->
            val key = line.substringBefore('=').trim()
            if (key !in batteryFields) return@forEach
            val source = "dumpsys power / $key"
            val value = line.substringAfter('=').trim()
            if (source in snapshot.sourceReadTimes) return@forEach
            if (value.toIntOrNull() == null && value.toBooleanStrictOrNull() == null) return@forEach
            addLabeledValue(snapshot.metadataLabels, snapshot.metadataValues, source, value)
            snapshot.sourceReadTimes[source] = time
            if (key == "mBatteryLevel") value.toIntOrNull()?.takeIf { it in 0..100 }?.let {
                snapshot.reportedCapacityPercent = it
                snapshot.fieldSources["capacity"] = source
            }
        }
    }

    private fun projectServiceFields(snapshot: AdvancedBatterySnapshot, batteryDump: Map<String, String>) {
        if (snapshot.chargeCounterUah == null) {
            snapshot.chargeCounterUah =
                parseLong(batteryDump["Charge counter"])?.takeIf { it >= 0 }?.also {
                    snapshot.fieldSources["charge_counter"] = "dumpsys battery / Charge counter"
                }
        }
        snapshot.maxChargingCurrentUa =
            parseLong(batteryDump["Max charging current"])?.takeIf { it >= 0 }
        snapshot.maxChargingVoltageUv =
            parseLong(batteryDump["Max charging voltage"])?.takeIf { it >= 0 }
        snapshot.chargingPolicy =
            cleanString(batteryDump["Charging policy"])?.takeUnless { it == "-1" }
        snapshot.chargingState =
            cleanString(batteryDump["Charging state"])?.takeUnless { it == "-1" }
        snapshot.capacityLevel =
            cleanString(batteryDump["capacity level"])?.takeUnless { it == "-1" }
        listOf(
            Triple("max_charging_current", "Max charging current", snapshot.maxChargingCurrentUa),
            Triple("max_charging_voltage", "Max charging voltage", snapshot.maxChargingVoltageUv),
            Triple("charging_policy", "Charging policy", snapshot.chargingPolicy),
            Triple("charging_state", "Charging state", snapshot.chargingState),
            Triple("capacity_level", "capacity level", snapshot.capacityLevel),
        ).forEach { (field, key, value) ->
            if (value != null) snapshot.fieldSources[field] = "dumpsys battery / $key"
        }
    }

    internal fun batterySupplyNames(fields: Map<String, String>): List<String> =
        fields.keys.asSequence().map { it.substringBefore('/') }.distinct().mapNotNull { supply ->
            val type = fields["$supply/type"]?.trim() ?: fields["$supply/uevent"]?.lineSequence()
                ?.firstOrNull { it.startsWith("POWER_SUPPLY_TYPE=") }?.substringAfter('=')?.trim()
            BatteryCurrent.batterySupplyRank(supply, type)?.let { supply to it }
        }
            .sortedWith(compareBy<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase(java.util.Locale.ROOT) })
            .map { it.first }.toList()

    internal fun projectCollectedFields(snapshot: AdvancedBatterySnapshot, batteryDump: Map<String, String>) {
        if (snapshot.reportedCapacityPercent == null) {
            val level = parseLong(batteryDump["level"])
            val scale = parseLong(batteryDump["scale"])
            if (level != null && scale != null && scale > 0 && level in 0..scale) {
                snapshot.reportedCapacityPercent = (level.toDouble() * 100 / scale).toInt()
                snapshot.fieldSources["capacity"] = "dumpsys battery / level / scale"
            }
        }
        if (snapshot.chargingState == null) {
            parseLong(batteryDump["status"])?.takeIf { it in 1..5 }?.let {
                snapshot.chargingState = it.toString()
                snapshot.fieldSources["charging_state"] = "dumpsys battery / status"
            }
        }

        val fields = snapshot.sysfsLabels.zip(snapshot.sysfsValues).toMap()
        val supplies = batterySupplyNames(fields)
        fun number(field: String, key: String = field, valid: (Long) -> Boolean = { true }): Long? {
            for (supply in supplies) {
                val path = "$supply/$key"
                parseLong(fields[path])?.takeIf(valid)?.let {
                    snapshot.fieldSources[field] = "$SYSFS_ROOT/$path"
                    return it
                }
            }
            return null
        }

        fun text(field: String, key: String): String? {
            for (supply in supplies) {
                val path = "$supply/$key"
                cleanString(fields[path])?.let {
                    snapshot.fieldSources[field] = "$SYSFS_ROOT/$path"
                    return it
                }
            }
            return null
        }
        if (snapshot.chargeCounterUah == null) snapshot.chargeCounterUah =
            number("charge_counter") { it >= 0 }
        if (snapshot.currentNowUa == null) snapshot.currentNowUa =
            number("current_now", valid = BatteryCurrent::isValidMicroAmps)
        if (snapshot.currentAverageUa == null) snapshot.currentAverageUa =
            number("current_average", "current_avg", BatteryCurrent::isValidMicroAmps)
        // Linux energy_now is µWh; the BatteryManager snapshot uses nWh.
        if (snapshot.energyCounterNwh == null) snapshot.energyCounterNwh = number(
            "energy_counter",
            "energy_now",
        ) { it >= 0 && it <= Long.MAX_VALUE / 1000 }?.let { it * 1000 }
        if (snapshot.reportedCapacityPercent == null) snapshot.reportedCapacityPercent =
            number("capacity") { it in 0..100 }?.toInt()
        if (snapshot.stateOfHealthPercent == null) snapshot.stateOfHealthPercent =
            number("state_of_health") { it in 0..100 }?.toInt()
        // Linux time_to_full_now is seconds; the snapshot uses milliseconds.
        if (snapshot.chargeTimeRemainingMs == null) snapshot.chargeTimeRemainingMs = number(
            "charge_time_remaining",
            "time_to_full_now",
        ) { it >= 0 && it <= Long.MAX_VALUE / 1000 }?.let { it * 1000 }
        if (snapshot.chargingState == null) snapshot.chargingState =
            text("charging_state", "status")
        if (snapshot.capacityLevel == null) snapshot.capacityLevel =
            text("capacity_level", "capacity_level")
        if (snapshot.cycleCount == null) snapshot.cycleCount = number("cycle_count") { it > 0 }
        val legacyGauge = "bms" in supplies && snapshot.oemReadings.any {
            it.provider == OnePlusQpnpSource.LEGACY.id && it.raw.path.startsWith("$SYSFS_ROOT/bms/")
        }
        if (snapshot.cycleCount == null && legacyGauge && parseLong(fields["bms/cycle_count"]) == 0L) {
            snapshot.cycleCount = 0L
            snapshot.fieldSources["cycle_count"] = "$SYSFS_ROOT/bms/cycle_count"
        }
        // Prefer a usable pair over an unrelated or implausible first match. Otherwise
        // preserve independent reports even when they cannot support a health estimate.
        fun capacity(supply: String, key: String) =
            parseLong(fields["$supply/$key"])?.takeIf { it in 1..MAX_BATTERY_CAPACITY_UAH }

        fun hasValidPair(supply: String) =
            capacityHealthPercent(capacity(supply, "charge_full"), capacity(supply, "charge_full_design")) != null

        val pair = supplies.firstOrNull(::hasValidPair)
        if (snapshot.designChargeUah == null) {
            val supply = pair ?: supplies.firstOrNull { capacity(it, "charge_full_design") != null }
            if (supply != null) {
                snapshot.designChargeUah = capacity(supply, "charge_full_design")
                snapshot.fieldSources["charge_full_design"] = "$SYSFS_ROOT/$supply/charge_full_design"
            }
        }
        if (snapshot.reportedFullChargeUah == null) {
            val supply = pair ?: supplies.firstOrNull {
                capacity(it, "charge_full") != null && fields["$it/charge_full_design"] == null
            } ?: supplies.firstOrNull {
                snapshot.fieldSources["charge_full_design"] == "$SYSFS_ROOT/$it/charge_full_design" &&
                    capacity(it, "charge_full") != null
            }
            if (supply != null) {
                snapshot.fullChargeUah = capacity(supply, "charge_full")
                snapshot.fieldSources["charge_full"] = "$SYSFS_ROOT/$supply/charge_full"
            }
        }
    }

    private fun collectDischargeTime(
        context: Context,
        snapshot: AdvancedBatterySnapshot,
        now: () -> BatteryMeasurementTime,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val source = AdvancedBatterySnapshot.DISCHARGE_PREDICTION
        val millis = readAndroidProperty(snapshot, source, now, { it > 0L }) {
            context.getSystemService(android.os.PowerManager::class.java)?.batteryDischargePrediction?.toMillis()
        }
        snapshot.checks[source]?.let { snapshot.checks["discharge_time_remaining"] = it }
        addLabeledValue(snapshot.metadataLabels, snapshot.metadataValues, source, millis?.toString())
    }

    fun collectBasic(
        context: Context,
        now: () -> BatteryMeasurementTime = { BatteryMeasurementTime.now() },
    ): AdvancedBatterySnapshot {
        val snapshot = AdvancedBatterySnapshot().apply { accessMethod = "Android" }
        collectBatteryManagerFields(snapshot, context, false, now)
        collectDischargeTime(context, snapshot, now)
        fun currentFromFile(average: Boolean, key: String): Long? {
            val file = BatteryCurrent.findCurrentFile(File(SYSFS_ROOT), average) ?: return null
            val readTime = now()
            val result = runCatching {
                file.bufferedReader().use {
                    it.readLine()?.trim()?.toLongOrNull()?.takeIf(BatteryCurrent::isValidMicroAmps)
                }
            }
            snapshot.recordCheck(file.path, listOf(key), readTime, result.isFailure)
            return result.getOrNull()?.also {
                snapshot.fieldSources[key] = file.path
                snapshot.sourceReadTimes[file.path] = readTime
            }
        }
        if (snapshot.currentNowUa == null) snapshot.currentNowUa =
            currentFromFile(false, "current_now")
        if (snapshot.currentAverageUa == null) snapshot.currentAverageUa =
            currentFromFile(true, "current_average")
        val intentTime = now()
        val broadcast = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
        val battery = broadcast.getOrNull()
        recordServiceCheck(snapshot, "ACTION_BATTERY_CHANGED", intentTime, broadcast.isFailure)
        if (Build.VERSION.SDK_INT >= 34) snapshot.recordCheck(
            "ACTION_BATTERY_CHANGED / ${BatteryManager.EXTRA_CYCLE_COUNT}",
            listOf("cycle_count"),
            intentTime,
            broadcast.isFailure,
        )
        battery?.extras?.let { extras ->
            extras.keySet().sorted().forEach { key ->
                // Battery broadcasts can include vendor fields whose types are unknown until inspected.
                @Suppress("DEPRECATION")
                val value = extras.get(key)
                if (value is Number || value is Boolean || value is String) {
                    addLabeledValue(
                        snapshot.serviceLabels,
                        snapshot.serviceValues,
                        key,
                        value.toString(),
                    )
                    snapshot.sourceReadTimes["ACTION_BATTERY_CHANGED / $key"] = intentTime
                }
            }
        }
        if (snapshot.serviceLabels.containsAll(listOf("level", "scale"))) {
            snapshot.sourceReadTimes["ACTION_BATTERY_CHANGED / level / scale"] = intentTime
        }
        projectBatteryIntentFields(
            snapshot,
            snapshot.serviceLabels.zip(snapshot.serviceValues).toMap(),
        )
        snapshot.cycleCount = AndroidCycleCount.read(battery)
        if (Build.VERSION.SDK_INT >= 34 && snapshot.cycleCount != null) snapshot.fieldSources["cycle_count"] =
            "ACTION_BATTERY_CHANGED / ${BatteryManager.EXTRA_CYCLE_COUNT}"
        snapshot.capturedAtMillis = System.currentTimeMillis()
        return snapshot
    }

    @SuppressLint("InlinedApi")
    internal fun projectBatteryIntentFields(snapshot: AdvancedBatterySnapshot, fields: Map<String, String>) {
        if (snapshot.chargeCounterUah == null) {
            parseLong(fields["charge_counter"])?.takeIf { it >= 0 }?.let {
                snapshot.chargeCounterUah = it
                snapshot.fieldSources["charge_counter"] = "ACTION_BATTERY_CHANGED / charge_counter"
            }
        }
        if (snapshot.reportedCapacityPercent == null) {
            val level = fields["level"]?.toIntOrNull()?.toLong()
            val scale = fields["scale"]?.toIntOrNull()?.toLong()
            if (level != null && scale != null && scale > 0 && level in 0..scale) {
                snapshot.reportedCapacityPercent = (level * 100 / scale).toInt()
                snapshot.fieldSources["capacity"] = "ACTION_BATTERY_CHANGED / level / scale"
            }
        }
        parseLong(fields["max_charging_current"])?.takeIf { it >= 0 }?.let {
            snapshot.maxChargingCurrentUa = it
            snapshot.fieldSources["max_charging_current"] =
                "ACTION_BATTERY_CHANGED / max_charging_current"
        }
        parseLong(fields["max_charging_voltage"])?.takeIf { it >= 0 }?.let {
            snapshot.maxChargingVoltageUv = it
            snapshot.fieldSources["max_charging_voltage"] =
                "ACTION_BATTERY_CHANGED / max_charging_voltage"
        }
        fields[BatteryManager.EXTRA_CAPACITY_LEVEL]?.toIntOrNull()?.takeIf { it in 0..5 }?.let {
            snapshot.capacityLevel = it.toString()
            snapshot.fieldSources["capacity_level"] =
                "ACTION_BATTERY_CHANGED / ${BatteryManager.EXTRA_CAPACITY_LEVEL}"
        }
        val hardwareStatus =
            fields[BatteryManager.EXTRA_CHARGING_STATUS]?.toIntOrNull()?.takeIf { it in 0..5 }
        if (hardwareStatus != null) {
            snapshot.chargingState = hardwareStatus.toString()
            snapshot.fieldSources["charging_state"] =
                "ACTION_BATTERY_CHANGED / ${BatteryManager.EXTRA_CHARGING_STATUS}"
        } else if (snapshot.chargingState == null ||
            snapshot.fieldSources["charging_state"] == "ACTION_BATTERY_CHANGED / status"
        ) {
            fields["status"]?.toIntOrNull()?.takeIf { it in 1..5 }?.let {
                snapshot.chargingState = it.toString()
                snapshot.fieldSources["charging_state"] = "ACTION_BATTERY_CHANGED / status"
            }
        }
    }

    fun collectAppRaw(
        context: Context,
        explicitRefresh: Boolean = false,
        cancelled: () -> Boolean,
    ): AdvancedBatterySnapshot {
        val shell = PrivilegedShellExecutor()
        val grants = AdbBatteryPermission.granted(context)
        fun active() = !cancelled() && !Thread.currentThread().isInterrupted
        return collect(
            object : CommandExecutor {
                override val isValid: Boolean get() = active()

                override fun run(command: String): String? =
                    if (!active()) null else shell.run(command)?.takeIf { active() }

                override fun runRaw(command: String): String? =
                    if (!active()) null else shell.runRaw(command)?.takeIf { active() }
            },
            "App UID",
            android.os.Process.myUid(),
            context,
            AdbBatteryPermission.BATTERY_STATS !in grants,
            readServiceDump = AdbBatteryPermission.DUMP !in grants,
            explicitRefresh = explicitRefresh,
        )
    }

    private fun collectOem(
        snapshot: AdvancedBatterySnapshot,
        executor: CommandExecutor?,
        context: Context?,
        now: () -> BatteryMeasurementTime,
        device: OemDevice,
        batteryDump: Map<String, String>,
        dumpTime: BatteryMeasurementTime,
        installedApk: String? = null,
        explicitRefresh: Boolean = false,
        rawDump: String?,
        manualBatteryEntries: Set<String>? = null,
        adbCapacity: (() -> String?)? = null,
    ) {
        val shell = snapshot.remoteUid in setOf(0, 2000) && snapshot.accessMethod in setOf(
            AdvancedBatterySnapshot.ACCESS_ROOT,
            AdvancedBatterySnapshot.ACCESS_SHIZUKU,
        )
        val probes = when {
            !explicitRefresh -> emptySet()
            executor == null -> setOf(DiagnosticProbe.ANDROID)
            shell -> DiagnosticProbe.entries.toSet()
            else -> setOf(DiagnosticProbe.PROPERTIES, DiagnosticProbe.GESTURES)
        }
        val samsung = explicitRefresh && SamsungProtectionSource.matches(device)
        val transport = OemReadTransport(
            executor,
            device,
            now,
            if (samsung) batteryDump + SamsungProtectionSource.dumpFields(rawDump) else batteryDump,
            dumpTime,
            manualBatteryEntries = manualBatteryEntries,
            intent = {
                context?.takeIf { snapshot.accessMethod == "App UID" }?.let {
                    runCatching {
                        it.registerReceiver(
                            null,
                            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                        )
                    }.getOrNull()
                }
            },
            allowLogs = shell,
            probes = probes,
            adbCapacity = adbCapacity,
            readLenovoBattery = {
                val root = snapshot.accessMethod == AdvancedBatterySnapshot.ACCESS_ROOT
                OtherLenovoSource.readFrom(executor.takeIf { root }, installedApk.takeIf { root })
            },
        )
        val additional = if (explicitRefresh) {
            listOf(
                SamsungProtectionSource,
                SamsungSm8550Source(),
                OnePlusQpnpChargerSource(),
                ServiceDiagnosticsSource,
                OnyxFrontlightSource,
                KernelContextSource,
            )
        } else emptyList()
        OemTelemetry.collect(snapshot, transport, frameworkOnly = executor == null, additional = additional)
        if (samsung && context != null && transport.active) {
            snapshot.oemReadings = snapshot.oemReadings.map { row ->
                SamsungProtectionSource.compareSettings(row) { key ->
                    runCatching { Settings.Global.getString(context.contentResolver, key) }.getOrNull()
                }
            }
        }
    }

    private fun parseDump(dump: String?): MutableMap<String, String> {
        val values: MutableMap<String, String> = LinkedHashMap()
        // dumpsys may exit successfully with an error instead of a battery-service dump.
        if (dump == null || dump.lineSequence()
                .none { it.trim() == "Current Battery Service state:" }
        ) return values

        val lines = dump.split("\\r?\\n".toRegex()).dropLastWhile { it.isEmpty() }.toTypedArray()
        for (s in lines) {
            val line = s.trim()
            val separator = line.indexOf(':')
            if (separator <= 0) continue

            val key = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) values[key] = value
        }

        return values
    }

    private fun collectBatteryManagerFields(
        snapshot: AdvancedBatterySnapshot,
        context: Context?,
        allowPrivilegedBatteryApi: Boolean,
        now: () -> BatteryMeasurementTime,
        protectedOnly: Boolean = false,
        forMonitoring: Boolean = false,
    ) {
        if (context == null) return

        // Some releases expose state of health to ordinary apps; earlier ones require BATTERY_STATS.
        val readStateOfHealth = when {
            forMonitoring -> false

            protectedOnly -> !publicStateOfHealth

            else -> allowPrivilegedBatteryApi || !AdbBatteryPermission.BATTERY_STATS.isGranted(
                context,
            ) || publicStateOfHealth
        }
        val batteryManager = runCatching {
            checkNotNull(context.getSystemService(BatteryManager::class.java))
        }
        collectBatteryManagerFields(
            snapshot,
            batteryManager,
            allowPrivilegedBatteryApi,
            now,
            protectedOnly = protectedOnly,
            readStateOfHealth = readStateOfHealth,
            forMonitoring = forMonitoring,
        )
    }

    internal fun collectBatteryManagerFields(
        snapshot: AdvancedBatterySnapshot,
        batteryManager: BatteryManager,
        allowPrivilegedBatteryApi: Boolean,
        now: () -> BatteryMeasurementTime,
        protectedOnly: Boolean = false,
        useLongForIntProperties: Boolean = true,
        forMonitoring: Boolean = false,
    ) = collectBatteryManagerFields(
        snapshot,
        Result.success(batteryManager),
        allowPrivilegedBatteryApi,
        now,
        protectedOnly,
        useLongForIntProperties = useLongForIntProperties,
        forMonitoring = forMonitoring,
    )

    internal fun recordBatteryManagerFailure(
        snapshot: AdvancedBatterySnapshot,
        now: () -> BatteryMeasurementTime,
        allowPrivilegedBatteryApi: Boolean = true,
        forMonitoring: Boolean = false,
    ) = collectBatteryManagerFields(
        snapshot,
        Result.failure(IllegalStateException("BatteryManager unavailable")),
        allowPrivilegedBatteryApi,
        now,
        forMonitoring = forMonitoring,
    )

    private fun collectBatteryManagerFields(
        snapshot: AdvancedBatterySnapshot,
        batteryManager: Result<BatteryManager>,
        allowPrivilegedBatteryApi: Boolean,
        now: () -> BatteryMeasurementTime,
        protectedOnly: Boolean = false,
        readStateOfHealth: Boolean = true,
        useLongForIntProperties: Boolean = false,
        forMonitoring: Boolean = false,
    ) {
        fun intProperty(id: Int): Int = batteryManager.getOrThrow().getIntPropertyCompat(id, useLongForIntProperties)

        collectBatteryManagerReadings(
            snapshot,
            ::intProperty,
            { batteryManager.getOrThrow().getLongProperty(it) },
            {
                if (Build.VERSION.SDK_INT >= 28) {
                    batteryManager.getOrThrow().computeChargeTimeRemaining()
                } else null
            },
            allowPrivilegedBatteryApi,
            now,
            chargeTimeAvailable = Build.VERSION.SDK_INT >= 28,
            protectedOnly = protectedOnly,
            readStateOfHealth = readStateOfHealth,
            forMonitoring = forMonitoring,
        )

        if (forMonitoring || !allowPrivilegedBatteryApi) return

        fun property(name: String, read: () -> String?) {
            readAndroidProperty(snapshot, "BatteryManager / $name", now, { true }, read)?.let {
                addLabeledValue(snapshot.metadataLabels, snapshot.metadataValues, name, it)
            }
        }

        fun positiveProperty(id: Int): String? =
            batteryManager.getOrThrow().getLongProperty(id).takeIf { it > 0 }?.toString()

        fun stringProperty(id: Int): String? =
            readStringProperty(batteryManager.getOrThrow(), id)?.takeIf(String::isNotBlank)

        property("BATTERY_PROPERTY_MANUFACTURING_DATE") {
            positiveProperty(BATTERY_PROPERTY_MANUFACTURING_DATE)
        }
        property("BATTERY_PROPERTY_FIRST_USAGE_DATE") {
            positiveProperty(BATTERY_PROPERTY_FIRST_USAGE_DATE)
        }
        property("BATTERY_PROPERTY_SERIAL_NUMBER") {
            stringProperty(BATTERY_PROPERTY_SERIAL_NUMBER)
        }
        property("BATTERY_PROPERTY_PART_STATUS") {
            intProperty(BATTERY_PROPERTY_PART_STATUS).takeIf { it > 0 }?.toString()
        }
        property("BATTERY_PROPERTY_MANUFACTURER") {
            stringProperty(BATTERY_PROPERTY_MANUFACTURER)
        }
        property("BATTERY_PROPERTY_MODEL_NAME") {
            stringProperty(BATTERY_PROPERTY_MODEL_NAME)
        }
        property("BATTERY_PROPERTY_VOLTAGE_MIN_DESIGN") {
            positiveProperty(BATTERY_PROPERTY_VOLTAGE_MIN_DESIGN)
        }
    }

    private fun <T> readAndroidProperty(
        snapshot: AdvancedBatterySnapshot,
        source: String,
        now: () -> BatteryMeasurementTime,
        valid: (T) -> Boolean,
        read: () -> T?,
    ): T? {
        val readTime = now()
        val result = runCatching(read)
        val value = result.getOrNull()
        snapshot.recordCheck(
            source,
            emptyList(),
            readTime,
            result.isFailure,
            unsupported = result.isSuccess && (value == null || !valid(value)),
        )
        if (value != null) snapshot.sourceReadTimes[source] = readTime
        return value
    }

    internal val publicStateOfHealth by lazy {
        Build.VERSION.SDK_INT >= 36 && runCatching {
            android.os.flagging.AconfigPackage.load("android.os")
                .getBooleanFlagValue("state_of_health_public", false)
        }.getOrDefault(false)
    }

    internal fun collectBatteryManagerReadings(
        snapshot: AdvancedBatterySnapshot,
        getIntProperty: (Int) -> Int,
        getLongProperty: (Int) -> Long,
        getChargeTimeRemaining: () -> Long? = { null },
        collectChargingPolicy: Boolean = false,
        now: () -> BatteryMeasurementTime = { BatteryMeasurementTime.now() },
        chargeTimeAvailable: Boolean = true,
        protectedOnly: Boolean = false,
        readStateOfHealth: Boolean = true,
        forMonitoring: Boolean = false,
    ) {
        val properties = linkedMapOf<String, Long?>()
        fun property(
            name: String,
            valid: (Long) -> Boolean = { it != Int.MIN_VALUE.toLong() && it != Long.MIN_VALUE },
            read: () -> Long?,
        ) {
            properties[name] = readAndroidProperty(snapshot, "BatteryManager / $name", now, valid, read)
        }
        if (!protectedOnly) {
            property("BATTERY_PROPERTY_CHARGE_COUNTER", { it >= 0 }) {
                getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).toLong()
            }
            property("BATTERY_PROPERTY_CURRENT_NOW") {
                getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toLong()
            }
            property("BATTERY_PROPERTY_CURRENT_AVERAGE") {
                getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE).toLong()
            }
            if (!forMonitoring) property("BATTERY_PROPERTY_ENERGY_COUNTER", { it >= 0 }) {
                getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
            }
            property("BATTERY_PROPERTY_CAPACITY", { it in 0..100 }) {
                getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).toLong()
            }
            if (!forMonitoring) property("BATTERY_PROPERTY_STATUS", { it in 1..5 }) {
                getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS).toLong()
            }
        }
        if (!forMonitoring && readStateOfHealth) property("BATTERY_PROPERTY_STATE_OF_HEALTH", { it in 0..100 }) {
            getIntProperty(BATTERY_PROPERTY_STATE_OF_HEALTH).toLong()
                .takeIf { !protectedOnly || it in 0..100 }
        }
        if (!forMonitoring && !protectedOnly && chargeTimeAvailable) property(
            "computeChargeTimeRemaining",
            { it >= 0 },
            getChargeTimeRemaining,
        )
        if (!forMonitoring && collectChargingPolicy) property("BATTERY_PROPERTY_CHARGING_POLICY", { it >= 0 }) {
            getIntProperty(BATTERY_PROPERTY_CHARGING_POLICY).toLong()
                .takeIf { !protectedOnly || it > 0 }
        }
        properties.forEach { (key, value) ->
            addLabeledValue(
                snapshot.metadataLabels,
                snapshot.metadataValues,
                key,
                value?.toString(),
            )
        }
        fun value(field: String, property: String, valid: (Long) -> Boolean): Long? {
            snapshot.checks["BatteryManager / $property"]?.let { snapshot.checks[field] = it }
            return properties[property]?.takeIf(valid)?.also {
                snapshot.fieldSources[field] = "BatteryManager / $property"
            }
        }
        if (snapshot.chargeCounterUah == null) snapshot.chargeCounterUah =
            value("charge_counter", "BATTERY_PROPERTY_CHARGE_COUNTER") { it >= 0 }
        if (snapshot.currentNowUa == null) snapshot.currentNowUa =
            value("current_now", "BATTERY_PROPERTY_CURRENT_NOW", BatteryCurrent::isValidMicroAmps)
        if (snapshot.currentAverageUa == null) snapshot.currentAverageUa = value(
            "current_average",
            "BATTERY_PROPERTY_CURRENT_AVERAGE",
            BatteryCurrent::isValidMicroAmps,
        )
        if (snapshot.energyCounterNwh == null) snapshot.energyCounterNwh =
            value("energy_counter", "BATTERY_PROPERTY_ENERGY_COUNTER") { it >= 0 }
        if (snapshot.reportedCapacityPercent == null) snapshot.reportedCapacityPercent =
            value("capacity", "BATTERY_PROPERTY_CAPACITY") { it in 0..100 }?.toInt()
        if (snapshot.stateOfHealthPercent == null) snapshot.stateOfHealthPercent =
            value("state_of_health", "BATTERY_PROPERTY_STATE_OF_HEALTH") { it in 0..100 }?.toInt()
        if (snapshot.chargeTimeRemainingMs == null) snapshot.chargeTimeRemainingMs =
            value("charge_time_remaining", "computeChargeTimeRemaining") { it >= 0 }
        if (snapshot.chargingPolicy == null) snapshot.chargingPolicy =
            value("charging_policy", "BATTERY_PROPERTY_CHARGING_POLICY") { it >= 0 }?.toInt()
                ?.let(::formatChargingPolicy)
    }

    private fun collectServiceFields(
        snapshot: AdvancedBatterySnapshot,
        batteryDump: MutableMap<String, String>,
        readTime: BatteryMeasurementTime,
    ) {
        batteryDump.forEach { (key, value) ->
            // The dedicated projection accepts only normalized scalars, never free-form service text.
            if (SamsungProtectionSource.fields.any { key.startsWith(it) }) return@forEach
            addLabeledValue(
                snapshot.serviceLabels,
                snapshot.serviceValues,
                key,
                value,
            )
            snapshot.sourceReadTimes["dumpsys battery / $key"] = readTime
        }
        if (batteryDump.keys.containsAll(listOf("level", "scale"))) {
            snapshot.sourceReadTimes["dumpsys battery / level / scale"] = readTime
        }
    }

    private fun collectSysfsFields(
        snapshot: AdvancedBatterySnapshot,
        executor: CommandExecutor,
        now: () -> BatteryMeasurementTime,
        device: OemDevice,
        explicitRefresh: Boolean,
    ): Set<String> {
        var batteryEntries = emptySet<String>()
        val properties = if (device.hasPixelBattery() && !explicitRefresh) {
            PowerSupplyReadPolicy.diagnosticProperties - "time_to_full_now"
        } else PowerSupplyReadPolicy.diagnosticProperties
        for (dir in discoverSysfsDirs(executor)) {
            if (!executor.isValid) break
            val supply = dir.substringAfterLast('/')
            val entries = splitLines(executor.run("ls $dir 2>/dev/null")).map(String::trim).toSet()
            if (supply == "battery") batteryEntries = entries
            for (entry in properties) {
                if (!executor.isValid) return emptySet()
                if (entry !in entries || !PowerSupplyReadPolicy.allows(
                        supply,
                        entry,
                        device,
                    )
                ) continue
                val readTime = now()
                val path = "$dir/$entry"
                val output =
                    executor.runRaw("head -c ${MAX_GENERIC_PROPERTY_BYTES + 1} $path 2>/dev/null")
                val value =
                    output?.takeIf { it.toByteArray(Charsets.UTF_8).size <= MAX_GENERIC_PROPERTY_BYTES }
                snapshot.recordCheck(path, listOf(sysfsField(entry)), readTime, value == null)
                if (value != null) {
                    addLabeledValue(
                        snapshot.sysfsLabels,
                        snapshot.sysfsValues,
                        "$supply/$entry",
                        value,
                    )
                    snapshot.sourceReadTimes[path] = readTime
                }
            }
        }
        return batteryEntries
    }

    private fun splitLines(value: String?): MutableList<String> {
        return (
            if (value == null) mutableListOf() else mutableListOf(
                *value.split(
                    "\\r?\\n".toRegex(),
                ).dropLastWhile { it.isEmpty() }.toTypedArray(),
            )
            )
    }

    private fun discoverSysfsDirs(executor: CommandExecutor): MutableList<String> {
        val entries = splitLines(executor.run("ls $SYSFS_ROOT 2>/dev/null"))
        val dirs = LinkedHashSet<String>()

        for (s in entries) {
            val entry = s.trim()
            if (entry == "." || entry == ".." || !entry.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) continue
            if (dirs.size >= MAX_POWER_SUPPLIES) break
            dirs.add("$SYSFS_ROOT/$entry")
        }

        if (dirs.isNotEmpty()) return ArrayList(dirs)

        return mutableListOf(*SYSFS_FALLBACK_DIRS)
    }

    private fun addLabeledValue(labels: ArrayList<String>, values: ArrayList<String>, label: String?, value: String?) {
        if (label == null || value == null) return

        labels.add(label)
        values.add(value)
    }

    private val batteryManagerStringGetter by lazy {
        try {
            BatteryManager::class.java.getMethod(
                "getStringProperty",
                Int::class.javaPrimitiveType,
            )
        } catch (_: NoSuchMethodException) {
            null
        }
    }

    private fun readStringProperty(batteryManager: BatteryManager, id: Int): String? =
        batteryManagerStringGetter?.invoke(batteryManager, id) as? String

    internal fun parseLong(value: String?): Long? = value?.trim()?.toLongOrNull()

    private fun cleanString(value: String?): String? {
        if (value == null) return null

        val cleaned = value.trim()
        return cleaned.ifEmpty { null }
    }

    private fun formatChargingPolicy(value: Int): String =
        FrameworkChargingPolicy.entries.firstOrNull { it.code == value }?.token ?: value.toString()
}

private const val POLICY_ADAPTIVE_AC = 3
private const val POLICY_LONG_LIFE = 4
private const val POLICY_FORCE_FULL = 5

internal enum class FrameworkChargingPolicy(val code: Int, val token: String) {
    DEFAULT(1, "default"),
    ADAPTIVE_AON(2, "adaptive_aon"),
    ADAPTIVE_AC(POLICY_ADAPTIVE_AC, "adaptive_ac"),
    ADAPTIVE_LONGLIFE(POLICY_LONG_LIFE, "adaptive_longlife"),
    FORCE_FULL_CHARGE(POLICY_FORCE_FULL, "force_full_charge"),
}

internal object AndroidCycleCount {
    fun read(intent: Intent?): Long? = if (Build.VERSION.SDK_INT >= 34) {
        value(
            intent?.hasExtra(BatteryManager.EXTRA_CYCLE_COUNT) == true,
            intent?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1) ?: -1,
        )
    } else null

    internal fun value(present: Boolean, count: Int): Long? = count.takeIf { present && it >= 0 }?.toLong()
}
