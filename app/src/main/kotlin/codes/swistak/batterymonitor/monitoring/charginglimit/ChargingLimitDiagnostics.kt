/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.monitoring.charginglimit

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import codes.swistak.batterymonitor.advancedstats.PowerSupplyReadPolicy
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.providers.GoogleBmsCharging
import codes.swistak.batterymonitor.common.PrivilegedShellExecutor
import codes.swistak.batterymonitor.common.readBoundedSysfsText
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal sealed class ChargingDiagnosticCondition(val reportLabel: String) {
    data object Off : ChargingDiagnosticCondition("Protection off / unrestricted")

    data class Fixed(val percent: Int) : ChargingDiagnosticCondition("Fixed charging target $percent%") {
        init {
            require(percent in MIN_FIXED_PERCENT..MAX_FIXED_PERCENT)
        }
    }

    data object Adaptive : ChargingDiagnosticCondition("Adaptive / smart charging")
    data object Scheduled : ChargingDiagnosticCondition("Scheduled charging")
    data object Other : ChargingDiagnosticCondition("Other OEM mode")

    fun toStorageValue(): String = when (this) {
        Off -> "OFF"
        is Fixed -> "FIXED:$percent"
        Adaptive -> "ADAPTIVE"
        Scheduled -> "SCHEDULED"
        Other -> "OTHER"
    }

    companion object {
        const val MIN_FIXED_PERCENT = 60
        const val MAX_FIXED_PERCENT = 100

        fun fromStorageValue(value: String): ChargingDiagnosticCondition = when {
            value == "OFF" -> Off
            value == "ADAPTIVE" -> Adaptive
            value == "SCHEDULED" -> Scheduled
            value == "OTHER" -> Other
            value == "MAXIMUM_100" -> Fixed(100)
            value.startsWith("FIXED:") -> parseFixed(value.substringAfter(':'))
            value.startsWith("FIXED_") -> parseFixed(value.substringAfter('_'))
            else -> Other
        }

        private fun parseFixed(percent: String): ChargingDiagnosticCondition =
            percent.toIntOrNull()?.takeIf { it in MIN_FIXED_PERCENT..MAX_FIXED_PERCENT }
                ?.let(::Fixed) ?: Other
    }
}

internal data class ChargingDiagnosticSnapshot(
    val condition: ChargingDiagnosticCondition,
    val capturedAtEpochMillis: Long,
    val plugged: Boolean?,
    val device: Map<String, String>,
    val discoveryAccess: Map<String, String>,
    val sectionStatus: Map<String, String>,
    val settings: Map<String, String>,
    val properties: Map<String, String>,
    val systemPackages: Map<String, String>,
    val powerSupplyNodes: Map<String, String>,
    val batteryState: Map<String, String>,
    val adapterStates: Map<String, String>,
)

internal class ChargingLimitDiagnostics(
    context: Context,
    private val privilegedAccessEnabled: () -> Boolean,
    private val privilegedCommand: (String) -> PrivilegedAccess.CommandResult? = PrivilegedAccess::runWithBackend,
) {
    private data class DiscoveryCommandRead(
        val output: String?,
        val source: String,
        val status: String,
        val succeeded: Boolean,
    )

    private data class ShellCommandRead(val output: String?, val exitCode: Int)

    private sealed class BulkNodeRead(val source: String, val sampledAt: Instant) {
        class Value(val value: String, source: String, at: Instant) : BulkNodeRead(source, at)
        class Failed(source: String, at: Instant) : BulkNodeRead(source, at)
    }

    private val appContext = context.applicationContext
    private val appShell = PrivilegedShellExecutor()
    private val redactor = DiagnosticValueRedactor(appContext)
    private val stringPrivilegedCommand: (String) -> String? = { privilegedCommand(it)?.output }
    private val settingReader = AndroidSettingReader(
        appContext,
        privilegedAccessEnabled,
        stringPrivilegedCommand,
    )
    private val batteryReader = AndroidBatteryChargingStateReader(appContext)
    private val powerSupplyReader = AndroidPowerSupplyReader(
        privilegedAccessEnabled,
        stringPrivilegedCommand,
    )

    fun capture(condition: ChargingDiagnosticCondition): ChargingDiagnosticSnapshot {
        val propertyReads = PROPERTY_KEYS.associateWith { key -> runDiscoveryCommand("getprop $key") }
        val profile = AndroidDeviceProfile.current(appContext).withRomVersion { key ->
            propertyReads[key]?.takeIf { it.succeeded }?.output
        }
        val sectionStatus = sortedMapOf<String, String>()
        sectionStatus.putAll(profile.diagnosticAdapterSignals())
        val hardware = mutableMapOf<String, ReadResult<String>>()
        var batteryState = mapOf("status" to "<unavailable>")
        val battery = batteryReader.read { batteryState = collectBatteryState(it) }
        val knownSettings = ChargingSettingDiagnostics(
            profile,
            privilegedAccessEnabled(),
            privilegedCommand,
            settingReader::readWithFallback,
        )
        if (profile.hasLineageSettingsProvider) collectLineageHealth(sectionStatus)
        return ChargingDiagnosticSnapshot(
            condition = condition,
            capturedAtEpochMillis = System.currentTimeMillis(),
            plugged = batteryState["plugged"]?.toIntOrNull()?.let { it != 0 },
            device = linkedMapOf(
                "manufacturer" to profile.manufacturer,
                "brand" to Build.BRAND.orEmpty(),
                "model" to profile.model,
                "device" to profile.device,
                "product" to Build.PRODUCT.orEmpty(),
                "android_release" to Build.VERSION.RELEASE.orEmpty(),
                "api" to profile.sdkInt.toString(),
            ),
            discoveryAccess = collectDiscoveryAccess(),
            sectionStatus = sectionStatus,
            settings = collectSettings(sectionStatus, knownSettings),
            properties = collectProperties(sectionStatus, propertyReads),
            systemPackages = collectSystemPackages(sectionStatus),
            powerSupplyNodes = collectPowerSupplyNodes(profile, sectionStatus, hardware),
            batteryState = batteryState,
            adapterStates = collectAdapterStates(profile, knownSettings, battery, sectionStatus) { path ->
                hardware.getOrPut(path) { powerSupplyReader.read(path) }
            },
        )
    }

    internal fun collectAdapterStates(
        profile: DeviceProfile,
        settings: ChargingSettingDiagnostics,
        battery: ReadResult<BatteryChargingSnapshot>,
        status: MutableMap<String, String>,
        powerSupply: PowerSupplyReader,
    ): Map<String, String> {
        return DEFAULT_CHARGING_LIMIT_ADAPTERS.associate { adapter ->
            if (!adapter.supports(profile)) return@associate adapter.id to "not matched"
            val prefix = "adapter/${adapter.id}"
            var batteryConsulted = false
            val state = ChargingLimitDetector(
                profile,
                { namespace, key ->
                    status["$prefix/settings/${namespace.commandName}/$key"] = "CONSULTED"
                    settings.read(namespace, key)
                },
                {
                    batteryConsulted = true
                    battery
                },
                { path ->
                    val result = powerSupply.read(path)
                    status["$prefix/power_supply/$path"] = result.statusText()
                    result
                },
                listOf(adapter),
            ).readState()
            if (adapter === PixelChargingLimitAdapter || adapter === GrapheneOsChargingLimitAdapter) {
                val signal = if (batteryConsulted) PixelChargingLimitAdapter.hardwareSignal(battery) else null
                status["$prefix/battery_read"] = if (batteryConsulted) battery.statusText() else "NOT_REQUESTED"
                status["$prefix/hardware_status"] = signal?.name ?: "NOT_REQUESTED"
                status["$prefix/hardware_considered"] = (signal?.considered == true).toString()
            }
            if (adapter === GrapheneOsChargingLimitAdapter) {
                val used = state is ChargingLimitState.Fixed &&
                    state.evidence.kind == ChargingLimitEvidenceKind.HARDWARE_STATE
                status["$prefix/hardware_eligible"] = PixelChargingLimitAdapter.supports(profile).toString()
                status["$prefix/hardware_fallback_attempted"] = batteryConsulted.toString()
                status["$prefix/hardware_fallback_used"] = used.toString()
            }
            adapter.id to state.toDiagnosticText()
        }
    }

    private fun collectDiscoveryAccess(): Map<String, String> {
        val requested = privilegedAccessEnabled()
        val test = if (requested) privilegedCommand("id") else null
        return linkedMapOf(
            "privileged_requested" to requested.toString(),
            "privileged_backend" to (test?.backend?.name ?: "none"),
            "privileged_command_test" to when {
                !requested -> "NOT_REQUESTED"
                test != null -> "OK"
                else -> "FAILED"
            },
        )
    }

    private fun collectLineageHealth(status: MutableMap<String, String>) {
        val owner = DeviceProfileSignals.lineageProvider(appContext.packageManager) ?: return
        val read = runDiscoveryCommand("dumpsys -t 3 lineagehealth 2>&1 | head -c 8193")
        if (DeviceProfileSignals.lineageProvider(appContext.packageManager) != owner) return
        status["lineagehealth"] = "${lineageHealthSummary(read.output)} [${read.source}]"
    }

    private fun collectSettings(
        sectionStatus: MutableMap<String, String>,
        knownSettings: ChargingSettingDiagnostics,
    ): Map<String, String> {
        val result = sortedMapOf<String, String>()
        SettingNamespace.entries.filter { it != SettingNamespace.LINEAGE_SYSTEM }.forEach { ns ->
            val read = runDiscoveryCommand("settings list ${ns.commandName}")
            sectionStatus["settings/${ns.commandName}"] = read.status
            read.output?.lineSequence()?.forEach { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) return@forEach
                val key = line.substring(0, separator).trim()
                if (!SAFE_SETTING_NAME.matches(key) || !matchesDiscoverySetting(ns, key) || isSensitiveName(key)) {
                    return@forEach
                }
                result["${ns.commandName}/$key"] =
                    "${redactor.sanitize(line.substring(separator + 1))} [${read.source}]"
            }
        }

        knownSettings.appendTo(result, sectionStatus)
        return result
    }

    private fun collectProperties(
        sectionStatus: MutableMap<String, String>,
        reads: Map<String, DiscoveryCommandRead>,
    ): Map<String, String> = reads.mapValues { (key, read) ->
        sectionStatus["properties/$key"] = read.status
        if (!read.succeeded) {
            "<failed:COMMAND_FAILED> [${read.source}]"
        } else if (read.output.isNullOrBlank()) {
            "<absent> [${read.source}]"
        } else {
            "${sanitizeKnownProperty(read.output.trim())} [${read.source}]"
        }
    }

    private fun collectSystemPackages(sectionStatus: MutableMap<String, String>): Map<String, String> {
        val read = runDiscoveryCommand("pm list packages -s")
        sectionStatus["system_packages"] = read.status
        return read.output?.lineSequence()?.map { it.removePrefix("package:").trim() }
            ?.filter { SAFE_PACKAGE_NAME.matches(it) && DISCOVERY_PACKAGE.containsMatchIn(it) }
            ?.distinct()?.sorted()?.associateWith { "present [${read.source}]" }.orEmpty()
    }

    internal fun collectPowerSupplyNodes(
        profile: DeviceProfile,
        sectionStatus: MutableMap<String, String>,
        readings: MutableMap<String, ReadResult<String>>,
        localRoot: File = File(CHARGING_SUPPLY_ROOT),
    ): Map<String, String> {
        val discovery = ChargingPowerSupplyDiscovery(
            SonyChargingLimitAdapter.supports(profile),
            OemDevice.current(),
            sectionStatus,
        )
        val selectedPaths = discovery.select(localRoot, privilegedCommand.takeIf { privilegedAccessEnabled() })
        val directReads = selectedPaths.associateWith { readPowerSupplyNodeDirect(File(localRoot, it)) }
        val pathsNeedingPrivilegedRead = directReads.filterValues { it !is ReadResult.Value }.keys
        val googleBatch = if (discovery.googleBackend != null) discovery.googleReads else emptyList()
        val privilegedReads = if (privilegedAccessEnabled() && !Thread.currentThread().isInterrupted) {
            readPowerSupplyNodesInBatches(googleBatch + pathsNeedingPrivilegedRead, sectionStatus)
        } else {
            emptyMap()
        }
        collectGoogleContext(discovery, localRoot, privilegedReads, sectionStatus)
        val unreadable = pathsNeedingPrivilegedRead.count { privilegedReads[it] !is BulkNodeRead.Value }
        sectionStatus["power_supply/readable"] = (selectedPaths.size - unreadable).toString()
        sectionStatus["power_supply/unreadable"] = unreadable.toString()

        // Only successful individual reads can corroborate an adapter. Discovery supplies paths only.
        return selectedPaths.associateWith { path ->
            val direct = directReads.getValue(path)
            when (val read = privilegedReads[path]) {
                is BulkNodeRead.Value -> {
                    readings[path] = ReadResult.Value(read.value.trim(), ReadSource.PRIVILEGED_SHELL)
                    "${redactor.sanitize(read.value)} [${read.source}]"
                }

                is BulkNodeRead.Failed -> "<failed:COMMAND_FAILED> [${read.source}]"

                null -> {
                    if (direct is ReadResult.Value) readings[path] = direct
                    direct.toDiagnosticValue()
                }
            }
        }
    }

    private fun collectGoogleContext(
        discovery: ChargingPowerSupplyDiscovery,
        root: File,
        reads: Map<String, BulkNodeRead>,
        status: MutableMap<String, String>,
    ) {
        val backend = discovery.googleBackend
        for (relative in discovery.googleReads) {
            val path = "$CHARGING_SUPPLY_ROOT/$relative"
            val shell = reads[relative]
            val changed = shell is BulkNodeRead.Value && shell.source != backend?.name
            val reading = when {
                backend == null -> googleLocalRead(path, File(root, relative))
                changed || shell !is BulkNodeRead.Value -> OemRaw(path, availability = OemAvailability.FAILED)
                else -> OemRaw(path, shell.value)
            }
            val checked = GoogleBmsCharging.classify(reading)
            val result = checked.value?.takeIf { checked.availability == OemAvailability.SUCCESS }
                ?.let { GoogleBmsCharging.measurement(path, it) }
            status["google_bms/${relative.substringAfter('/')}"] = buildString {
                append("source=$path sampled_at=${shell?.sampledAt ?: Instant.now()}")
                append(" access=${shell?.source ?: backend?.name ?: "APP_FILE"} availability=${checked.availability}")
                if (result != null) append(" ${result.metric}=${result.value}${result.unit.symbol.orEmpty()}")
                if (changed) append(" reason=ACCESS_CHANGED")
                result?.note?.let { append(" reason=$it") }
            }
        }
    }

    private fun googleLocalRead(path: String, file: File): OemRaw = when (val read = readPowerSupplyNodeDirect(file)) {
        is ReadResult.Value -> OemRaw(path, read.value)

        is ReadResult.Absent -> OemRaw(path, availability = OemAvailability.MISSING)

        is ReadResult.Failed -> OemRaw(
            path,
            availability = when (read.reason) {
                ReadFailureReason.ACCESS_DENIED -> OemAvailability.INACCESSIBLE
                ReadFailureReason.INVALID_OUTPUT -> OemAvailability.MALFORMED
                else -> OemAvailability.FAILED
            },
        )
    }

    private fun readPowerSupplyNodeDirect(file: File): ReadResult<String> {
        return try {
            if (!file.isFile) ReadResult.Absent(ReadSource.APP_FILE)
            else {
                val value = file.readBoundedSysfsText(MAX_POWER_SUPPLY_VALUE_LENGTH)
                if (value.isNullOrBlank()) ReadResult.Failed(
                    ReadFailureReason.INVALID_OUTPUT,
                    ReadSource.APP_FILE,
                )
                else ReadResult.Value(value.trim(), ReadSource.APP_FILE)
            }
        } catch (_: SecurityException) {
            ReadResult.Failed(ReadFailureReason.ACCESS_DENIED, ReadSource.APP_FILE)
        } catch (_: Throwable) {
            ReadResult.Failed(ReadFailureReason.EXCEPTION, ReadSource.APP_FILE)
        }
    }

    private fun readPowerSupplyNodesInBatches(
        relativePaths: List<String>,
        sectionStatus: MutableMap<String, String>,
    ): Map<String, BulkNodeRead> {
        if (relativePaths.isEmpty()) {
            sectionStatus["power_supply/privileged_reads"] = "NOT_NEEDED"
            return emptyMap()
        }
        val result = mutableMapOf<String, BulkNodeRead>()
        relativePaths.chunked(POWER_SUPPLY_BATCH_SIZE).forEachIndexed { index, batch ->
            val absolutePaths = batch.map { "$CHARGING_SUPPLY_ROOT/$it" }
            val command = buildPowerSupplyBatchCommand(absolutePaths)
            val read = runPrivilegedCommand(command)
            val sampledAt = Instant.now()
            val failed = BulkNodeRead.Failed(read.source, sampledAt)
            sectionStatus["power_supply/read_batch_${index + 1}"] = read.status
            val absoluteToRelative = absolutePaths.zip(batch).toMap()
            read.output?.lineSequence()?.forEach { line ->
                val fields = line.split('\t', limit = 3)
                val relative = absoluteToRelative[fields.firstOrNull()] ?: return@forEach
                val value = fields.getOrNull(2)?.takeIf {
                    it.isNotBlank() && it.length <= MAX_POWER_SUPPLY_VALUE_LENGTH
                }
                result[relative] = if (fields.getOrNull(1) == "OK" && value != null && relative !in result) {
                    BulkNodeRead.Value(value, read.source, sampledAt)
                } else {
                    failed
                }
            }
            batch.forEach { relative ->
                result.putIfAbsent(relative, failed)
            }
        }
        return result
    }

    private fun buildPowerSupplyBatchCommand(absolutePaths: List<String>): String = buildString {
        append("for f in ")
        append(absolutePaths.joinToString(" "))
        append($$"; do printf '%s\\t' \"$f\"; ")
        append($$"if [ -f \"$f\" ] && [ -r \"$f\" ]; then value=$(head -c 513 \"$f\" 2>/dev/null); ")
        append($$"code=$?; if [ \"$code\" -eq 0 ] && [ \"${#value}\" -le 512 ]; then ")
        append($$"printf 'OK\\t%s\\n' \"$value\"; else printf 'FAILED\\n'; fi; ")
        append("else printf 'FAILED\\n'; fi; done")
    }

    private fun collectBatteryState(battery: Intent): Map<String, String> {
        val result = linkedMapOf(
            "level" to battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1).toString(),
            "scale" to battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1).toString(),
            "plugged" to battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0).toString(),
            "status" to battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0).toString(),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            result["charging_status"] = readChargingStatus(battery).toString()
        }
        return result
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun readChargingStatus(battery: Intent): Int = battery.getIntExtra(BatteryManager.EXTRA_CHARGING_STATUS, 0)

    private fun runDiscoveryCommand(command: String): DiscoveryCommandRead {
        var privilegedFailed = false
        if (privilegedAccessEnabled()) {
            val privileged = runPrivilegedCommandWithStatus(command)
            if (privileged != null && privileged.first.exitCode == 0) {
                return DiscoveryCommandRead(
                    privileged.first.output,
                    privileged.second.name,
                    "OK [${privileged.second.name}]",
                    true,
                )
            }
            privilegedFailed = true
        }
        val appRead = runAppCommandWithStatus(command)
        val detail = if (privilegedFailed) "; privileged=FAILED" else ""
        return if (appRead != null && appRead.exitCode == 0) {
            DiscoveryCommandRead(
                appRead.output,
                "APP_SHELL",
                "OK [APP_SHELL$detail]",
                true,
            )
        } else {
            DiscoveryCommandRead(
                null,
                "APP_SHELL",
                "FAILED [APP_SHELL$detail]",
                false,
            )
        }
    }

    private fun runPrivilegedCommand(command: String): DiscoveryCommandRead {
        val privileged = runPrivilegedCommandWithStatus(command)
        return if (privileged == null || privileged.first.exitCode != 0) {
            DiscoveryCommandRead(
                null,
                "PRIVILEGED_SHELL",
                "FAILED [PRIVILEGED_SHELL]",
                false,
            )
        } else {
            DiscoveryCommandRead(
                privileged.first.output,
                privileged.second.name,
                "OK [${privileged.second.name}]",
                true,
            )
        }
    }

    private fun runAppCommandWithStatus(command: String): ShellCommandRead? =
        parseCommandWithStatus(appShell.run(wrapCommandWithExitStatus(command)))

    private fun runPrivilegedCommandWithStatus(command: String): Pair<ShellCommandRead, PrivilegedAccess.Backend>? {
        val result = privilegedCommand(wrapCommandWithExitStatus(command)) ?: return null
        return parseCommandWithStatus(result.output)?.let { it to result.backend }
    }

    private fun parseCommandWithStatus(output: String?): ShellCommandRead? {
        if (output == null) return null
        val markerIndex = output.lastIndexOf(COMMAND_EXIT_MARKER)
        if (markerIndex < 0) return null
        val exitCode =
            output.substring(markerIndex + COMMAND_EXIT_MARKER.length).lineSequence().firstOrNull()
                ?.trim()?.toIntOrNull() ?: return null
        val commandOutput = output.substring(0, markerIndex).trim().takeIf(String::isNotEmpty)
        return ShellCommandRead(commandOutput, exitCode)
    }

    private fun wrapCommandWithExitStatus(command: String): String =
        $$"{ $$command; }; code=$?; printf '\\n$$COMMAND_EXIT_MARKER%s\\n' \"$code\""

    private fun ReadResult<*>.statusText(): String = when (this) {
        is ReadResult.Value -> "OK [${source.name}]"
        is ReadResult.Absent -> "ABSENT [${source.name}]"
        is ReadResult.Failed -> "${reason.name} [${source?.name ?: "unknown"}]"
    }

    private fun ReadResult<String>.toDiagnosticValue(): String = when (this) {
        is ReadResult.Value -> "${redactor.sanitize(value)} [${source.name}]"
        is ReadResult.Absent -> "<absent> [${source.name}]"
        is ReadResult.Failed -> "<failed:${reason.name}> [${source?.name ?: "unknown"}]"
    }

    internal fun ChargingLimitState.toDiagnosticText(): String = when (this) {
        is ChargingLimitState.Fixed ->
            "fixed(configured=$configuredPercent,effective=$effectivePercent,systemManaged=$systemManaged," +
                "evidence=${evidence.kind},sources=${evidence.sources.sortedBy { it.name }})"

        is ChargingLimitState.NoFixedLimit ->
            "no_fixed_limit(kind=$kind,evidence=${evidence.kind},sources=${evidence.sources.sortedBy { it.name }})"

        is ChargingLimitState.Unavailable ->
            "unavailable(reason=$reason,enabled=${if (protectionEnabled) "yes" else "unknown"}," +
                "detail=${ReadFailureReason.entries.find { it.name == detail } ?: "none"})"
    }

    private fun isSensitiveName(name: String): Boolean = SENSITIVE_NAME.containsMatchIn(name)

    companion object {
        private const val MAX_POWER_SUPPLY_VALUE_LENGTH = 512
        private const val POWER_SUPPLY_BATCH_SIZE = 25

        private const val COMMAND_EXIT_MARKER = "__BATTERY_MONITOR_EXIT_CODE__:"
        private val SETTINGS_DISCOVERY_NAME = Regex(
            "battery|batt|charg|protect|lrc",
            RegexOption.IGNORE_CASE,
        )

        internal fun matchesDiscoverySetting(namespace: SettingNamespace, key: String): Boolean =
            SETTINGS_DISCOVERY_NAME.containsMatchIn(key) ||
                (namespace == SettingNamespace.SYSTEM && key in setOf("UserSmartPeakCap", "asw_ui_state"))

        private val SENSITIVE_NAME = Regex(
            "(?:^|[^a-z0-9])(?:serial|serial_number|serialnumber|imei|imsi|android_id|battery_id|phone_number|subscriber_id|email|account_name|token|secret|password|credential)(?:$|[^a-z0-9])",
            RegexOption.IGNORE_CASE,
        )
        private val SAFE_PACKAGE_NAME = Regex("[A-Za-z0-9_.]+")
        private val DISCOVERY_PACKAGE = Regex(
            "battery|batt|charg|protect|health|care|motorola\\.actions|motorola\\.aiservices",
            RegexOption.IGNORE_CASE,
        )

        private val SAFE_SETTING_NAME = Regex("[A-Za-z0-9_.-]{1,128}")

        private val PROPERTY_KEYS = listOf(
            "ro.lineage.version",
            "ro.build.version.oneui",
            "ro.mi.os.version.name",
            "ro.mi.os.version.code",
            "ro.build.version.oplusrom",
            "ro.build.version.emui",
            "ro.build.version.magic",
            NothingChargingLimitAdapter.VERSION_PROPERTY,
            "ro.build.version.asus",
            "ro.build.version.motorola",
        )

        private fun sanitizeKnownProperty(value: String): String =
            Regex("(?i)v?[0-9]+(?:\\.[0-9]+)+|[0-9]+").find(value)?.value ?: "<present:redacted>"
    }
}

// Standard power_supply ABI: https://www.kernel.org/doc/Documentation/ABI/testing/sysfs-class-power
private val CHARGING_REPORT_STANDARD_PROPERTIES = setOf(
    "type",
    "status",
    "online",
    "present",
    "usb_type",
    "charge_control_start_threshold",
    "charge_control_end_threshold",
    "charge_control_limit",
    "charge_control_limit_max",
    "charge_behaviour",
    "current_max",
    "voltage_max",
    "input_current_limit",
    "input_voltage_limit",
    "constant_charge_current",
    "constant_charge_current_max",
    "constant_charge_voltage",
    "constant_charge_voltage_max",
)
private val SONY_CHARGING_LIMIT_PROPERTIES = setOf("lrc_enable", "lrc_socmax")

private val SUPPLY_NAME = Regex("[A-Za-z0-9_.-]{1,255}")

internal fun chargingReportProperties(sony: Boolean): Set<String> = if (sony) {
    CHARGING_REPORT_STANDARD_PROPERTIES + SONY_CHARGING_LIMIT_PROPERTIES
} else {
    CHARGING_REPORT_STANDARD_PROPERTIES
}

internal fun isReviewedChargingReportNode(relativePath: String, sony: Boolean, device: OemDevice): Boolean {
    val supply = relativePath.substringBefore('/')
    if (supply == "." || supply == ".." || !SUPPLY_NAME.matches(supply)) return false
    val property = relativePath.substringAfter('/', "")
    if (property in CHARGING_REPORT_STANDARD_PROPERTIES) {
        return PowerSupplyReadPolicy.allows(supply, property, device)
    }
    return sony && supply in SonyChargingLimitAdapter.nodeFamilies && property in SONY_CHARGING_LIMIT_PROPERTIES
}

internal class DiagnosticValueRedactor(context: Context) {
    private val key: ByteArray by lazy { loadOrCreateKey(context.applicationContext) }

    fun sanitize(value: String): String = sanitizeWithKey(value, key)

    companion object {
        internal fun sanitizeWithKey(value: String, key: ByteArray): String {
            val normalized = value.trim().replace('\n', ' ').replace('\r', ' ').take(512)
            if (SAFE_EXPORTED_VALUE.matches(normalized)) return normalized
            return "<redacted:${tokenFor(normalized, key)}>"
        }

        private const val STORE_FILE = "charging_limit_diagnostics_secrets"
        private const val KEY_HMAC = "redaction_hmac_key_v1"
        private const val KEY_SIZE_BYTES = 32
        private const val TOKEN_BYTES = 6
        private val SAFE_EXPORTED_VALUE = Regex(
            "-?[0-9]+(?:\\.[0-9]+)?|true|false|on|off|enabled|disabled|null|adaptive|smart|auto|manual|scheduled",
            RegexOption.IGNORE_CASE,
        )

        internal fun tokenFor(value: String, key: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(value.toByteArray(Charsets.UTF_8)).take(TOKEN_BYTES)
                .joinToString("") { "%02X".format(it.toInt() and 0xff) }
        }

        private fun loadOrCreateKey(context: Context): ByteArray {
            val preferences = context.getSharedPreferences(STORE_FILE, Context.MODE_PRIVATE)
            preferences.getString(KEY_HMAC, null)?.let {
                return Base64.getDecoder().decode(it)
            }
            val generated = ByteArray(KEY_SIZE_BYTES).also(SecureRandom()::nextBytes)
            preferences.edit(commit = true) {
                putString(KEY_HMAC, Base64.getEncoder().encodeToString(generated))
            }
            return generated
        }
    }
}

internal object ChargingDiagnosticStore {
    private const val STORE_FILE = "charging_limit_diagnostics"
    private const val KEY_SNAPSHOTS = "snapshots"
    private const val MAX_SNAPSHOTS = 12

    fun read(context: Context): List<ChargingDiagnosticSnapshot> {
        val raw = context.getSharedPreferences(STORE_FILE, Context.MODE_PRIVATE)
            .getString(KEY_SNAPSHOTS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) add(array.getJSONObject(index).toSnapshot())
            }
        }.getOrDefault(emptyList())
    }

    fun append(context: Context, snapshot: ChargingDiagnosticSnapshot) {
        val updated = (read(context) + snapshot).takeLast(MAX_SNAPSHOTS)
        val array = JSONArray()
        updated.forEach { array.put(it.toJson()) }
        context.getSharedPreferences(STORE_FILE, Context.MODE_PRIVATE).edit {
            putString(KEY_SNAPSHOTS, array.toString())
        }
    }

    fun clear(context: Context) {
        context.getSharedPreferences(STORE_FILE, Context.MODE_PRIVATE).edit { clear() }
    }

    private fun ChargingDiagnosticSnapshot.toJson(): JSONObject = JSONObject().apply {
        put("condition", condition.toStorageValue())
        put("schema", 3)
        put("captured_at", capturedAtEpochMillis)
        plugged?.let { put("plugged", it) }
        put("device", device.toJson())
        put("discovery_access", discoveryAccess.toJson())
        put("section_status", sectionStatus.toJson())
        put("settings", settings.toJson())
        put("properties", properties.toJson())
        put("system_packages", systemPackages.toJson())
        put("power_supply", powerSupplyNodes.toJson())
        put("battery", batteryState.toJson())
        put("adapters", adapterStates.toJson())
    }

    private fun JSONObject.toSnapshot(): ChargingDiagnosticSnapshot {
        val batteryState = getJSONObject("battery").toMap()
        val plugged = if (has("plugged") && !isNull("plugged")) {
            getBoolean("plugged")
        } else {
            batteryState["plugged"]?.toIntOrNull()?.let { it != 0 }
        }
        return ChargingDiagnosticSnapshot(
            condition = ChargingDiagnosticCondition.fromStorageValue(getString("condition")),
            capturedAtEpochMillis = getLong("captured_at"),
            plugged = plugged,
            device = getJSONObject("device").toMap(),
            discoveryAccess = optJSONObject("discovery_access")?.toMap().orEmpty(),
            sectionStatus = optJSONObject("section_status")?.toMap().orEmpty(),
            settings = getJSONObject("settings").toMap(),
            properties = getJSONObject("properties").toMap(),
            systemPackages = getJSONObject("system_packages").toMap(),
            powerSupplyNodes = getJSONObject("power_supply").toMap(),
            batteryState = batteryState,
            adapterStates = getJSONObject("adapters").toMap(),
        )
    }

    private fun Map<String, String>.toJson() = JSONObject(this)

    private fun JSONObject.toMap(): Map<String, String> = keys().asSequence().associateWith { getString(it) }
}

private fun String.toBooleanSignal(): Boolean? = when (this) {
    "1", "true", "on", "enabled" -> true
    "0", "false", "off", "disabled" -> false
    else -> null
}

internal object ChargingDiagnosticReport {
    private data class CandidateSignal(
        val key: String,
        val classification: String,
        val values: List<Pair<ChargingDiagnosticCondition, String>>,
    )

    fun create(
        context: Context,
        capturedSnapshots: List<ChargingDiagnosticSnapshot>,
        includeAppNames: Boolean = false,
    ): String {
        val snapshots = if (includeAppNames) capturedSnapshots else capturedSnapshots.map {
            it.copy(systemPackages = emptyMap())
        }
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        return buildString {
            appendLine("Battery Monitor - OEM charging-target diagnostics")
            appendLine("Generated: ${Instant.now()}")
            appendLine("App version: ${packageInfo.versionName}")
            append(createCandidateSection(snapshots))
            snapshots.forEachIndexed { index, snapshot ->
                appendLine()
                appendLine("Snapshot ${index + 1}: ${snapshot.condition.reportLabel}")
                appendLine("Captured: ${Instant.ofEpochMilli(snapshot.capturedAtEpochMillis)}")
                appendSection(
                    "Capture context",
                    mapOf("plugged" to (snapshot.plugged?.toString() ?: "<unknown>")),
                )
                appendSection("Device", snapshot.device)
                appendSection("Discovery access", snapshot.discoveryAccess)
                appendSection("Section status", snapshot.sectionStatus)
                appendSection("Detected adapters", snapshot.adapterStates)
                appendSection("Battery state (context only)", snapshot.batteryState)
                appendSection("Filtered settings", snapshot.settings)
                appendSection("Allowlisted properties", snapshot.properties)
                appendSection("Filtered system packages", snapshot.systemPackages)
                appendSection("Filtered power_supply nodes", snapshot.powerSupplyNodes)
                if (index > 0) appendDiff(snapshots[index - 1], snapshot)
            }
        }
    }

    internal fun createCandidateSection(snapshots: List<ChargingDiagnosticSnapshot>): String =
        buildString { appendCandidateSignals(snapshots) }

    private fun StringBuilder.appendCandidateSignals(snapshots: List<ChargingDiagnosticSnapshot>) {
        val signalsBySnapshot = snapshots.map(::candidateSignals)
        // Keep missing reads in the observations for validation, but a change of access or
        // source alone is not a configuration change.
        val changingKeys = signalsBySnapshot.flatMapTo(sortedSetOf()) { it.keys }.filter { key ->
            signalsBySnapshot.mapNotNull { it[key]?.let(::coreValue) }
                .filter { !it.startsWith("<") || it.startsWith("<redacted:") }
                .distinct().size > 1
        }
        val candidates = changingKeys.map { key ->
            val values = snapshots.indices.map { index ->
                snapshots[index].condition to (signalsBySnapshot[index][key] ?: "<absent>")
            }
            CandidateSignal(key, classifyCandidate(key, values), values)
        }
        val highConfidence =
            candidates.filter { it.classification in HIGH_CONFIDENCE_CLASSES }.sortedWith(
                compareBy({ CLASSIFICATION_PRIORITY.getValue(it.classification) }, { it.key }),
            )
        val otherChanges =
            candidates.filterNot { it.classification in HIGH_CONFIDENCE_CLASSES }.sortedWith(
                compareBy({ CLASSIFICATION_PRIORITY.getValue(it.classification) }, { it.key }),
            )

        appendLine()
        appendCandidateGroup("High-confidence candidate signals", highConfidence)
        appendLine()
        appendCandidateGroup("Other changing values", otherChanges)
    }

    private fun StringBuilder.appendCandidateGroup(title: String, candidates: List<CandidateSignal>) {
        appendLine("$title:")
        if (candidates.isEmpty()) appendLine("  <none found>")
        candidates.forEach { candidate ->
            appendLine("  ${candidate.key} [${candidate.classification}]")
            candidate.values.forEach { (condition, value) ->
                appendLine("    ${condition.reportLabel} = $value")
            }
        }
    }

    private fun candidateSignals(snapshot: ChargingDiagnosticSnapshot): Map<String, String> = buildMap {
        snapshot.settings.forEach { (key, value) -> put("settings/$key", value) }
        snapshot.properties.forEach { (key, value) -> put("properties/$key", value) }
        snapshot.systemPackages.forEach { (key, value) -> put("system_packages/$key", value) }
        snapshot.powerSupplyNodes.forEach { (key, value) -> put("power_supply/$key", value) }
    }

    private fun classifyCandidate(key: String, values: List<Pair<ChargingDiagnosticCondition, String>>): String {
        val fixedValues = values.mapNotNull { (condition, value) ->
            (condition as? ChargingDiagnosticCondition.Fixed)?.let { it.percent to coreValue(value) }
        }
        val fixedPercentages = fixedValues.map { it.first }.distinct()
        val matchesTargets = fixedValues.all { (percent, value) -> value.toIntOrNull() == percent }
        if (fixedPercentages.size >= 2 && matchesTargets) return "MATCHES_TARGET_PERCENT"
        val normalizedValues = values.map { (condition, value) ->
            condition to coreValue(value).lowercase()
        }
        if (fixedPercentages.size >= 2 && isEncodedTarget(key, normalizedValues)) {
            return "ENUM_ENCODED_TARGET"
        }
        val allNumeric = normalizedValues.map { it.second.toLongOrNull() }
        val fallback = if (allNumeric.all { it != null }) "NUMERIC_VALUE_CHANGED" else "VALUE_CHANGED"
        val booleans = normalizedValues.mapNotNull { (condition, value) ->
            value.toBooleanSignal()?.let { condition to it }
        }
        if (booleans.size == values.size) {
            // Ambiguous switches must not regain high confidence as small numeric enums.
            return classifyBoolean(key, booleans) ?: fallback
        }
        val fixedModeValues = normalizedValues.mapNotNull { (condition, value) ->
            value.takeIf { condition is ChargingDiagnosticCondition.Fixed }
        }.distinct()
        val otherModeValues = normalizedValues.mapNotNull { (condition, value) ->
            value.takeUnless { condition is ChargingDiagnosticCondition.Fixed }
        }
        if (allNumeric.all { it != null } && allNumeric.filterNotNull()
                .all { it in -32L..32L } && normalizedValues.map { it.second }
                .distinct().size in 2..4 && fixedPercentages.size >= 2 && fixedModeValues.size == 1 &&
            otherModeValues.any { it != fixedModeValues.single() }
        ) {
            return "SMALL_ENUM_SIGNAL"
        }
        if (normalizedValues.all { it.second.startsWith("<redacted:") }) {
            return "REDACTED_VALUE_CHANGED"
        }
        return fallback
    }

    private val BOOLEAN_SETTING = Regex(
        "charg|batt.*(?:mode|switch|enabl|protect|limit)|protect.*batt|lrc|smart.*cap",
        RegexOption.IGNORE_CASE,
    )
    private val BOOLEAN_TELEMETRY = Regex("level|percent|plugged|screen|notification", RegexOption.IGNORE_CASE)

    private fun classifyBoolean(key: String, values: List<Pair<ChargingDiagnosticCondition, Boolean>>): String? {
        val setting = key.startsWith("settings/") && BOOLEAN_SETTING.containsMatchIn(key)
        val telemetry = MEASUREMENT.containsMatchIn(key) || BOOLEAN_TELEMETRY.containsMatchIn(key)
        val hasFixed = values.any { it.first is ChargingDiagnosticCondition.Fixed }
        val hasOff = values.any { it.first == ChargingDiagnosticCondition.Off }
        val hasAdaptive = values.any { it.first == ChargingDiagnosticCondition.Adaptive }
        return when {
            !setting || telemetry || !hasFixed || !hasOff -> null

            values.all { (condition, enabled) -> enabled == (condition is ChargingDiagnosticCondition.Fixed) } ->
                "BOOLEAN_ENABLE_SIGNAL"

            hasAdaptive && values.all { (condition, enabled) ->
                enabled == (condition == ChargingDiagnosticCondition.Adaptive)
            } -> "BOOLEAN_ADAPTIVE_SIGNAL"

            else -> null
        }
    }

    // Only configuration settings can be encoded targets. Even tiny telemetry readings
    // can coincide with a short sequence of user-selected targets.
    private val TARGET_SETTING = Regex(
        "(?:charg|batt).*(?:limit|target|mode|control|protect|health)|protect.*(?:charg|batt)|lrc",
        RegexOption.IGNORE_CASE,
    )
    private val MEASUREMENT = Regex(
        "count|time|duration|cycle|current|voltage|temp|status|capacity|actual|last|now|rate|usage|statistic|saver",
        RegexOption.IGNORE_CASE,
    )

    private fun isEncodedTarget(key: String, values: List<Pair<ChargingDiagnosticCondition, String>>): Boolean {
        if (!key.startsWith("settings/") || !TARGET_SETTING.containsMatchIn(key) || MEASUREMENT.containsMatchIn(key)) {
            return false
        }
        val mapping = values.toMap()
        val consistent = values.all { (condition, raw) ->
            val code = raw.toIntOrNull()
            code != null && code in -32..32 && code.toString() == raw && mapping[condition] == raw
        }
        val distinct = mapping.values.distinct().size == mapping.size
        val fixed = values.mapNotNull { it.first as? ChargingDiagnosticCondition.Fixed }
        val corroborated = ChargingDiagnosticCondition.Off in mapping || fixed.distinct().size < fixed.size
        return consistent && distinct && corroborated
    }

    private fun coreValue(value: String): String = value.substringBefore(" [")

    private fun StringBuilder.appendSection(title: String, values: Map<String, String>) {
        appendLine("$title:")
        if (values.isEmpty()) appendLine("  <none readable>")
        else values.toSortedMap().forEach { (key, value) -> appendLine("  $key=$value") }
    }

    private fun StringBuilder.appendDiff(previous: ChargingDiagnosticSnapshot, current: ChargingDiagnosticSnapshot) {
        appendLine("Changes from previous snapshot (battery context excluded):")
        val sections = linkedMapOf(
            "settings" to (previous.settings to current.settings),
            "properties" to (previous.properties to current.properties),
            "system_packages" to (previous.systemPackages to current.systemPackages),
            "power_supply" to (previous.powerSupplyNodes to current.powerSupplyNodes),
            "adapters" to (previous.adapterStates to current.adapterStates),
        )
        var changeFound = false
        sections.forEach { (section, maps) ->
            (maps.first.keys + maps.second.keys).toSortedSet().forEach { key ->
                val before = maps.first[key]
                val after = maps.second[key]
                if (before != after) {
                    changeFound = true
                    appendLine("  $section/$key: ${before ?: "<absent>"} -> ${after ?: "<absent>"}")
                }
            }
        }
        if (!changeFound) appendLine("  <no changes in exported fields>")
    }

    private val HIGH_CONFIDENCE_CLASSES = listOf(
        "MATCHES_TARGET_PERCENT",
        "ENUM_ENCODED_TARGET",
        "BOOLEAN_ENABLE_SIGNAL",
        "BOOLEAN_ADAPTIVE_SIGNAL",
        "SMALL_ENUM_SIGNAL",
    )
    private val CLASSIFICATION_PRIORITY = (
        HIGH_CONFIDENCE_CLASSES + listOf("REDACTED_VALUE_CHANGED", "VALUE_CHANGED", "NUMERIC_VALUE_CHANGED")
        ).withIndex().associate { it.value to it.index }
}
