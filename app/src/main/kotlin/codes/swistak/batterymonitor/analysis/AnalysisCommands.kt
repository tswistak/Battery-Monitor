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
package codes.swistak.batterymonitor.analysis

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import codes.swistak.batterymonitor.advancedstats.AdbBatteryPermission
import codes.swistak.batterymonitor.common.PrivilegedShellExecutor
import codes.swistak.batterymonitor.privileged.PrivilegedAccess

// Keep unrelated system records out of the app and below the shell/Binder output limit.
internal enum class AnalysisCommand(val command: String) {
    BATTERY(
        "(set -o pipefail; /system/bin/dumpsys -t 6 batterystats --charged | " +
            "/system/bin/sed -nE '/^ *Start clock time:|DUMP TIMEOUT|Permission Denial|SecurityException/p; " +
            "/Estimated power use .mAh.:/,/^ *$|^[^:]+: *$/ { " +
            "/^ *(Estimated power use |[^():=]*:|[(].*[)] *$|Global)/p; }')",
    ),
    USAGE(
        "(set -o pipefail; /system/bin/dumpsys -t 6 usagestats -c | " +
            "/system/bin/sed -nE '/^ *user=[0-9]+ *$/p; /Last 24 hour events|DUMP TIMEOUT/p; " +
            "s/^ *(time=[0-9]+ type=(ACTIVITY_RESUMED|ACTIVITY_PAUSED|ACTIVITY_STOPPED|" +
            "MOVE_TO_FOREGROUND|MOVE_TO_BACKGROUND|DEVICE_SHUTDOWN|DEVICE_STARTUP|" +
            "SCREEN_INTERACTIVE|SCREEN_NON_INTERACTIVE|KEYGUARD_SHOWN) package=[^ ]+)" +
            "( class=[^ ]+)?( instanceId=[-0-9]+)?.*/\\1\\4/p')",
    ),
    CPU("/system/bin/dumpsys -t 4 cpuinfo"),
    CPU_TICKS(
        // Keep only uptime, total CPU and process counters through field 22 (start time).
        "/system/bin/cat /proc/uptime /proc/stat /proc/[0-9]*/stat 2>/dev/null | " +
            "/system/bin/sed -nE '/^(cpu |[0-9]+[.])/p; s/^([0-9]+ [(].*[)]( [^ ]+){20}) .*/\\1/p'; " +
            "echo ---; /system/bin/ps -A -o PID,UID,NAME",
    ),
}

internal data class AnalysisOutput(val text: String, val source: String)

internal fun readAnalysisCommand(context: Context, command: AnalysisCommand): AnalysisOutput? =
    commandOutput(context, command)?.takeIf { usable(command, it.text) }

internal fun readPowerReport(context: Context): EnergySample {
    if (!powerReportConfigured(context)) return EnergySample(null, EnergyIssue.ACCESS)
    return energySample(commandOutput(context, AnalysisCommand.BATTERY))
}

private fun commandOutput(context: Context, command: AnalysisCommand): AnalysisOutput? {
    val access = PrivilegedAccess
    val revision = access.accessRevision
    val settings = access.settings
    if (!settings.enabled || !stillEnabled(revision)) return null
    val shell = if (settings.shellEnabled) shellOutput(command) else null
    // Keep an explicit denial or incomplete report if the fallback yields no output.
    val result = when {
        shell != null && usable(command, shell.text) -> shell
        settings.adb -> adbOutput(context, command, revision) ?: shell
        else -> shell
    }
    return result?.takeIf { stillEnabled(revision) }
}

private fun stillEnabled(revision: Long) =
    PrivilegedAccess.accessRevision == revision && !Thread.currentThread().isInterrupted

private fun shellOutput(command: AnalysisCommand): AnalysisOutput? {
    val result = PrivilegedAccess.runWithBackend(command.command) ?: return null
    val source = if (result.backend == PrivilegedAccess.Backend.ROOT) "root" else "Shizuku"
    return AnalysisOutput(result.output, source)
}

internal fun powerReportConfigured(context: Context): Boolean {
    val settings = PrivilegedAccess.settings
    return settings.shellEnabled || (settings.adb && canDump(context, AnalysisCommand.BATTERY))
}

private fun canDump(context: Context, command: AnalysisCommand) =
    AdbBatteryPermission.DUMP.isGranted(context) && when (command) {
        AnalysisCommand.CPU -> true

        AnalysisCommand.BATTERY ->
            context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED

        // On the app UID, foreground events use UsageStatsManager. /proc needs a shell.
        AnalysisCommand.USAGE, AnalysisCommand.CPU_TICKS -> false
    }

private fun adbOutput(context: Context, command: AnalysisCommand, revision: Long): AnalysisOutput? {
    fun allowed() = stillEnabled(revision) && canDump(context, command)

    if (!allowed()) return null
    return PrivilegedShellExecutor().run(command.command)
        ?.takeIf { allowed() }
        ?.let { AnalysisOutput(it, "ADB") }
}

private val dumpErrors = listOf("Permission Denial", "DUMP TIMEOUT", "SecurityException")

private fun usable(command: AnalysisCommand, text: String): Boolean {
    return !(text.isBlank() || dumpErrors.any { it in text }) && when (command) {
        AnalysisCommand.BATTERY -> "Start clock time:" in text && POWER_HEADING in text
        AnalysisCommand.CPU -> "CPU usage" in text
        AnalysisCommand.USAGE -> "time=" in text || "Last 24 hour events" in text
        AnalysisCommand.CPU_TICKS -> "\n---\n" in text
    }
}
