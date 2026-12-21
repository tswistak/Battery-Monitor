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
package codes.swistak.batterymonitor.advancedstats.oem

import codes.swistak.batterymonitor.advancedstats.MAX_BATTERY_CAPACITY_MAH

internal enum class DiagnosticProbe(val path: String, val command: String) {
    ANDROID(
        "dumpsys batterystats",
        "dumpsys -t 4 batterystats --charged 2>&1 | head -c 65536 | " +
            "sed -n '/^[[:space:]]*Time on battery:/{s/.*/__SUMMARY_END__/;p;q;};" +
            "/battery capacity:/p;/Permission/p;/SecurityException/p;/Can.t find service/p' | head -c 4097",
    ),
    MIUI(
        "dumpsys miui.battery",
        "{ dumpsys -t 3 miui.battery 2>&1 && printf '\\n__MIUI_END__\\n'; } | head -c 16385",
    ),
    PROPERTIES(
        "getprop",
        $$"""for k in vendor.battery.charge_now ro.battery.capacity persist.sys.battery.capacity; do
            printf '%s=' "$k"; getprop "$k" 2>&1; done | head -c 4097
        """.trimIndent(),
    ),
    GESTURES(
        "system/oplus_screen_off_gesture_state",
        "settings get system oplus_screen_off_gesture_state 2>&1 | head -c 129",
    ),
}

private val capacities = mapOf(
    "Estimated battery capacity" to "android_estimated",
    "Learned battery capacity" to "android_learned",
    "Last learned battery capacity" to "android_learned",
    "Min learned battery capacity" to "android_min",
    "Max learned battery capacity" to "android_max",
)
private val cycleKeys = setOf("cycle", "cycle_count", "mf_02")
private val propertyKeys = setOf("vendor.battery.charge_now", "ro.battery.capacity", "persist.sys.battery.capacity")
private val capacity = Regex("""([0-9]{1,6}(?:[.][0-9]{1,6})?)\s+mAh""")
private val numeric = Regex("""-?[0-9]{1,19}""")
private val miuiPair = Regex("""(?i)(cycle|cycle_count|mf_02)\s*[:=]\s*(.*)""")

private val accessFailure = Regex("permission|SecurityException", RegexOption.IGNORE_CASE)
private val commandFailure = Regex("exception|error|timed out|failed", RegexOption.IGNORE_CASE)

private fun DiagnosticProbe.failure(output: String): OemAvailability? {
    val limit = when (this) {
        DiagnosticProbe.MIUI -> 16384
        DiagnosticProbe.GESTURES -> 128
        else -> 4096
    }
    return when {
        output.isBlank() -> OemAvailability.FAILED
        output.toByteArray().size > limit -> OemAvailability.TRUNCATED
        accessFailure.containsMatchIn(output) -> OemAvailability.INACCESSIBLE
        output.contains("can't find service", true) -> OemAvailability.UNSUPPORTED
        commandFailure.containsMatchIn(output) -> OemAvailability.FAILED
        this == DiagnosticProbe.ANDROID && !output.trimEnd().endsWith("__SUMMARY_END__") -> OemAvailability.TRUNCATED
        else -> null
    }
}

internal fun DiagnosticProbe.commandRows(output: String?): List<OemRaw> {
    val result = parse(output)
    val status = result.singleOrNull()?.availability
    val keys = when (this) {
        DiagnosticProbe.ANDROID -> capacities.keys
        DiagnosticProbe.MIUI -> cycleKeys
        DiagnosticProbe.PROPERTIES -> propertyKeys
        DiagnosticProbe.GESTURES -> emptySet()
    }
    return when {
        status == OemAvailability.FAILED && keys.isNotEmpty() -> keys.map {
            OemRaw("$path / $it", availability = status)
        }

        this == DiagnosticProbe.MIUI && result.any { it.availability == OemAvailability.SUCCESS } &&
            output?.lineSequence()?.lastOrNull { it.isNotBlank() } != "__MIUI_END__" ->
            listOf(OemRaw(path, availability = OemAvailability.TRUNCATED))

        else -> result
    }
}

internal fun DiagnosticProbe.parse(output: String?): List<OemRaw> {
    val text = output.orEmpty()
    val failure = failure(text)
    if (failure != null) return listOf(OemRaw(path, availability = failure))
    val fields = text.lineSequence().map(String::trim).filter(String::isNotEmpty).mapNotNull { field(it) }
        .groupBy({ it.first }, { it.second })
    return fields.map { (key, values) -> reading(key, values.distinct().singleOrNull()) }
        .rejectConflicts().ifEmpty { listOf(OemRaw(path, availability = OemAvailability.MISSING)) }
}

private fun DiagnosticProbe.field(line: String): Pair<String, String>? = when (this) {
    DiagnosticProbe.ANDROID -> line.substringBefore(':').takeIf { it in capacities }?.let {
        it to line.substringAfter(':', "").trim()
    }

    DiagnosticProbe.MIUI -> miuiPair.matchEntire(line)?.destructured?.let { (key, value) ->
        key.lowercase() to value.trim()
    }

    DiagnosticProbe.PROPERTIES -> line.substringBefore('=').takeIf { it in propertyKeys && '=' in line }?.let {
        it to line.substringAfter('=').trim()
    }

    DiagnosticProbe.GESTURES -> "" to line
}

private fun DiagnosticProbe.reading(key: String, value: String?): OemRaw {
    val source = if (key.isEmpty()) path else "$path / $key"
    return when {
        value == null -> OemRaw(source, availability = OemAvailability.MALFORMED)
        value == "null" || value.isEmpty() -> OemRaw(source, availability = OemAvailability.MISSING)
        accepts(value) -> OemRaw(source, value)
        else -> OemRaw(source, value.takeIf { numeric.matches(it) }, OemAvailability.MALFORMED)
    }
}

private fun DiagnosticProbe.accepts(value: String): Boolean = when (this) {
    DiagnosticProbe.ANDROID -> parseCapacity(value) != null
    DiagnosticProbe.MIUI -> numeric.matches(value) && value.toIntOrNull()?.let { it in 0 until Int.MAX_VALUE } == true
    else -> numeric.matches(value) && value.toLongOrNull() != null
}

private fun parseCapacity(value: String) = capacity.matchEntire(value)?.groupValues?.get(1)
    ?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 && it <= MAX_BATTERY_CAPACITY_MAH.toBigDecimal() }

private fun List<OemRaw>.rejectConflicts(): List<OemRaw> {
    val conflicts = groupBy { metric(it.path) }.filter { (key, rows) ->
        key != null && rows.size > 1 && (
            rows.any { it.availability != OemAvailability.SUCCESS } ||
                rows.map { it.value }.distinct().size > 1
            )
    }.keys
    return map { if (metric(it.path) in conflicts) it.copy(availability = OemAvailability.MALFORMED) else it }
}

private fun metric(path: String): String? {
    val key = path.substringAfterLast(" / ")
    return if (key in cycleKeys && key != "mf_02") "miui_cycles" else capacities[key]
}

internal object ServiceDiagnosticsSource : OemDataSource {
    override val id = "diagnostics.services"
    override val frameworkDump = true
    override fun matches(device: OemDevice) = true

    override fun collect(access: OemReadAccess) = buildList {
        addAll(access.probe(DiagnosticProbe.ANDROID))
        val xiaomi = access.device.isBrand("Xiaomi", "Redmi", "POCO")
        if (xiaomi) addAll(access.probe(DiagnosticProbe.MIUI))
        if (xiaomi || access.device.isBrand("Huawei", "Honor")) {
            addAll(access.probe(DiagnosticProbe.PROPERTIES))
        }
        if (access.device.isBrand("Oplus", "OnePlus", "OPPO", "realme")) {
            addAll(access.probe(DiagnosticProbe.GESTURES))
        }
    }

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull { row ->
        val value = row.value ?: return@mapNotNull null
        val metric = metric(row.path) ?: return@mapNotNull null
        if (metric == "miui_cycles") {
            OemMeasurement(metric, row.path, value, OemUnit.COUNT, OemKind.COUNTER)
        } else {
            val mah = parseCapacity(value) ?: return@mapNotNull null
            OemMeasurement(metric, row.path, mah.toPlainString(), OemUnit.MAh, OemKind.ESTIMATE)
        }
    }
}
