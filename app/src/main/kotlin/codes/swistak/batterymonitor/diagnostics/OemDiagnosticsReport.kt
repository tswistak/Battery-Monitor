/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.diagnostics

import android.content.Context
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.oem.OemClock
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemReading
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.isComponentEnergyOrPower
import java.time.Instant
import java.util.Locale

internal fun diagnosticReportHeader(context: Context, title: String, capturedAtMillis: Long): String {
    val app = context.packageManager.getPackageInfo(context.packageName, 0)
    return buildString {
        appendLine(title)
        appendLine("Report schema: 2")
        appendLine("Generated: ${Instant.ofEpochMilli(capturedAtMillis)}")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Battery Monitor: ${app.versionName} (${PackageInfoCompat.getLongVersionCode(app)})")
        appendLine(
            "Product: ${Build.PRODUCT}; device: ${Build.DEVICE}; board: ${Build.BOARD}; hardware: ${Build.HARDWARE}",
        )
        appendLine("Build ID: ${Build.ID}; security patch: ${Build.VERSION.SECURITY_PATCH}")
        System.getProperty("os.version")?.let { appendLine("Kernel: $it") }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appendLine("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        }
    }
}

internal fun StringBuilder.appendOemDiagnostics(
    snapshots: List<AdvancedBatterySnapshot>,
    includeRaw: Boolean,
    includeInterpreted: Boolean = true,
) = appendOemReadings(
    snapshots.flatMap(AdvancedBatterySnapshot::oemReadings),
    includeRaw,
    includeInterpreted,
)

internal fun StringBuilder.appendOemReadings(
    oemReadings: List<OemReading>,
    includeRaw: Boolean,
    includeInterpreted: Boolean = true,
) {
    appendLine().appendLine("OEM telemetry")
    val readings = oemReadings.sortedWith(
        compareByDescending<OemReading> {
            it.attempt?.elapsedMillis ?: Long.MIN_VALUE
        }.thenByDescending { it.attempt?.wallMillis ?: Long.MIN_VALUE },
    ).distinctBy(OemReading::key)
        .filter {
            !includeRaw || it.hasReading || it.chargingDiagnostic || it.provider.startsWith("diagnostics.")
        }.sortedWith(
            compareBy(OemReading::provider, OemReading::schema, { it.raw.path }, { it.backend }),
        )
    if (readings.isEmpty()) {
        appendLine("No matching OEM readings captured.")
        return
    }
    appendLine("Interface availability and access vary by device and Android build.")
    for (reading in readings) {
        append("${reading.provider}/${reading.schema}")
        if (includeRaw || reading.raw.sensitivity != OemSensitivity.IDENTIFIER) {
            append(" ${reading.raw.path}")
        }
        append(": ${reading.latestAvailability.name.lowercase(Locale.ROOT)}")
        reading.backend?.let { append("; backend=$it") }
        reading.uid?.takeIf { includeRaw || it in setOf(0, 2000) }?.let { append("; uid=$it") }
        appendTime("collected", reading.raw.time?.wallMillis)
        appendTime("attempted", reading.attempt?.wallMillis)
        appendSourceTime(reading.raw.sourceTimestampMillis, reading.raw.sourceClock)
        if (reading.retained) append("; retained from earlier read")
        if (includeRaw) reading.contextScope()?.let { append("; scope=$it") }
        appendLine()
        for (measurement in reading.measurements) {
            val public = reading.isPublicInterpretation(measurement)
            if (!public && (!includeRaw || reading.chargingDiagnostic)) continue
            if (!includeInterpreted && public && measurement.isComponentEnergyOrPower) continue
            if (includeInterpreted || measurement.scope in setOf(
                    OemScope.RAIL,
                    OemScope.COMPONENT,
                )
            ) {
                appendMeasurement(measurement)
            }
        }
        if (includeRaw && !reading.chargingDiagnostic) reading.raw.value?.let { raw ->
            appendLine("  Raw (${reading.raw.sensitivity.name.lowercase(Locale.ROOT)}):")
            raw.lineSequence().forEach { appendLine("    $it") }
        }
    }
}

private fun OemReading.contextScope(): String? = when (provider) {
    "diagnostics.kernel" if raw.path.startsWith("/sys/class/wakeup/") -> "wakeup source since registration"
    "diagnostics.kernel" -> "system suspend since boot"
    "onyx.frontlight" if raw.path.contains("onyx_bl_br/") -> "frontlight brightness control"
    "onyx.frontlight" -> "frontlight warmth control"
    "diagnostics.services" if raw.path.startsWith("getprop / ") -> "system property, freshness unknown"
    "diagnostics.services" if raw.path.startsWith("system/") -> "device setting"
    else -> null
}

private fun StringBuilder.appendMeasurement(measurement: OemMeasurement) {
    append("  ${measurement.metric}")
    measurement.channel?.let { append(" [$it]") }
    append(": ${measurement.value}")
    val unit = measurement.unit.symbol
    if (unit == null) append(" [unit unknown]") else if (unit.isNotEmpty()) append(" $unit")
    append(
        " (${measurement.scope.name.lowercase(Locale.ROOT)}, ${
            measurement.kind.name.lowercase(
                Locale.ROOT,
            )
        })",
    )
    appendSourceTime(measurement.sourceTimestampMillis, measurement.sourceClock)
    measurement.durationMillis?.let { append("; source duration=$it ms") }
    measurement.counterEpochMillis?.let { append("; counter epoch=$it ms") }
    measurement.note?.let { append("; $it") }
    appendLine()
}

private fun StringBuilder.appendTime(label: String, millis: Long?) {
    millis?.let { append("; $label=${Instant.ofEpochMilli(it)}") }
}

private fun StringBuilder.appendSourceTime(millis: Long?, clock: OemClock) {
    if (millis == null) return
    if (clock == OemClock.BOOT) append("; source time=$millis ms since boot")
    else appendTime("source time", millis)
}
