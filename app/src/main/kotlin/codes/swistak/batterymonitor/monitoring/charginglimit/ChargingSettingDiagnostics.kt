/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.monitoring.charginglimit

import codes.swistak.batterymonitor.privileged.PrivilegedAccess

internal class ChargingSettingDiagnostics(
    profile: DeviceProfile,
    private val requested: Boolean,
    private val command: (String) -> PrivilegedAccess.CommandResult?,
    private val readWithFallback: (
        SettingNamespace,
        String,
        (ReadResult<String>) -> ReadResult<String>,
    ) -> ReadResult<String>,
) : SettingReader {
    private val keys = diagnosticSettingKeys(profile)
    private val reads = mutableMapOf<Pair<SettingNamespace, String>, SettingTrace>()

    override fun read(namespace: SettingNamespace, key: String): ReadResult<String> {
        val setting = namespace to key
        if (setting !in keys) return ReadResult.Failed(ReadFailureReason.INVALID_OUTPUT)
        return reads.getOrPut(setting) { trace(namespace, key) }.result
    }

    private fun trace(namespace: SettingNamespace, key: String): SettingTrace {
        var direct: ReadResult<String>? = null
        var attempted = false
        var backend: PrivilegedAccess.Backend? = null
        val result = readWithFallback(namespace, key) { first ->
            direct = first
            readSettingWithPrivilegedFallback(first, requested, namespace, key) { query ->
                attempted = true
                val response = command(query)
                backend = response?.backend
                response?.output
            }
        }
        return SettingTrace(direct ?: result, attempted, backend, result)
    }

    fun appendTo(settings: MutableMap<String, String>, status: MutableMap<String, String>) {
        if (keys.none { it.first == SettingNamespace.LINEAGE_SYSTEM }) {
            status["settings/lineage_system"] = "UNSUPPORTED_NAMESPACE"
        }
        for ((ns, key) in keys) {
            val path = "${ns.commandName}/$key"
            val result = read(ns, key)
            val trace = reads.getValue(ns to key)
            val listed = settings[path]
            status["settings/$path"] = trace.describe(key, requested, listed != null)
            settings[path] = when {
                listed == null -> result.settingText(key)
                isConfigurationNumber(listed.substringBefore(" ["), key) -> listed
                else -> "<invalid>"
            }
        }
    }
}

private data class SettingTrace(
    val direct: ReadResult<String>,
    val attempted: Boolean,
    val backend: PrivilegedAccess.Backend?,
    val result: ReadResult<String>,
) {
    fun describe(key: String, requested: Boolean, listed: Boolean): String {
        val privileged = when {
            !requested -> "NOT_REQUESTED"
            !attempted -> "NOT_NEEDED"
            backend == null -> "UNAVAILABLE"
            else -> "${result.status(key)} [$backend]"
        }
        val value = (result as? ReadResult.Value)?.value?.takeIf { result.status(key) == "OK" }
        val outcome = if (result is ReadResult.Failed) "READ_FAILED" else result.status(key)
        return buildString {
            append("listed=$listed content_resolver=${direct.status(key)} privileged=$privileged")
            append(" fallback_attempted=$attempted")
            if (attempted) append(" fallback_succeeded=${outcome == "OK" || outcome == "ABSENT"}")
            append(" result=$outcome source=${result.sourceName()}")
            if (result is ReadResult.Failed) append(" reason=${result.reason}")
            if (value != null) append(" value=$value")
        }
    }
}

private fun ReadResult<String>.sourceName() = when (this) {
    is ReadResult.Value -> source.name
    is ReadResult.Absent -> source.name
    is ReadResult.Failed -> source?.name ?: "UNKNOWN"
}

private fun ReadResult<String>.status(key: String): String = when (this) {
    is ReadResult.Absent -> "ABSENT"

    is ReadResult.Failed -> reason.name

    is ReadResult.Value -> when {
        source != ReadSource.CONTENT_RESOLVER && source != ReadSource.PRIVILEGED_SHELL -> "UNSUPPORTED_SOURCE"
        !isConfigurationNumber(value, key) -> "INVALID_VALUE"
        else -> "OK"
    }
}

private val BOOLEAN_KEYS = setOf(
    PixelChargingLimitAdapter.MODE_KEY,
    PixelChargingLimitAdapter.ADAPTIVE_KEY,
    "adaptive_charging_active_state",
    "battery_charge_limit",
    "battery_protected_charge",
    "regular_charge_protection_switch_state",
    "smart_charge_protection_switch_state",
    "charging_control_enabled",
)

private fun isConfigurationNumber(raw: String, key: String): Boolean {
    val number = raw.toIntOrNull() ?: return false
    val maximum = if (key in BOOLEAN_KEYS) 1 else ChargingDiagnosticCondition.MAX_FIXED_PERCENT
    return number in 0..maximum && number.toString() == raw
}

private fun ReadResult<String>.settingText(key: String): String {
    val text = when (this) {
        is ReadResult.Failed -> "<failed:$reason>"
        is ReadResult.Absent -> "<absent>"
        is ReadResult.Value -> if (status(key) == "OK") value else "<invalid>"
    }
    return "$text [${sourceName()}]"
}
