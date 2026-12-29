/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.diagnostics

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import codes.swistak.batterymonitor.advancedstats.AdbBatteryPermission
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.oem.OemReading
import codes.swistak.batterymonitor.monitoring.BackgroundServiceWatchdog
import codes.swistak.batterymonitor.monitoring.MonitoringHealthStore
import codes.swistak.batterymonitor.monitoring.charge.ChargeSettings
import codes.swistak.batterymonitor.settings.SettingsContract
import java.time.Instant
import java.util.Locale

internal object DiagnosticsReport {
    private const val MAX_PROCESS_EXITS = 20
    private const val MAX_EXIT_DESCRIPTION_LENGTH = 240

    enum class ShizukuStatus {
        NOT_RUNNING,
        PERMISSION_GRANTED,
        PERMISSION_MISSING,
    }

    data class Captured(
        val summary: String,
        val processExitsAvailable: Boolean,
        val processExits: List<ProcessExit>?,
        val debugLogs: String,
        val oemReadings: List<OemReading>,
        val oemLimitations: List<String>,
    ) {
        fun withPowerMonitorReport(report: String): Captured =
            if (report.isEmpty()) this else copy(summary = "$summary$report\n")
    }

    data class ProcessExit(val summary: String, val description: String?)

    fun capture(
        context: Context,
        rootAvailable: Boolean?,
        shizukuStatus: ShizukuStatus,
        oemSnapshots: List<AdvancedBatterySnapshot> = emptyList(),
        oemLimitations: List<String> = emptyList(),
    ): Captured {
        val capturedAtMillis = System.currentTimeMillis()
        val processExitsAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        return Captured(
            summary(context, rootAvailable, shizukuStatus, capturedAtMillis),
            processExitsAvailable,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) readProcessExits(context) else null,
            runCatching {
                buildString {
                    DebugLogCollector.appendToReport(
                        context,
                        this,
                    )
                }
            }.getOrDefault("\nDebug logs unavailable\n"),
            oemSnapshots.flatMap(AdvancedBatterySnapshot::oemReadings),
            oemLimitations.toList(),
        )
    }

    fun create(captured: Captured, includeDebugLogs: Boolean = false, includeOemRaw: Boolean = false): String =
        buildString {
            append(captured.summary)
            if (captured.processExitsAvailable) {
                appendProcessExits(captured.processExits, includeDebugLogs)
            }
            appendOemReadings(captured.oemReadings, includeRaw = includeOemRaw)
            captured.oemLimitations.forEach { appendLine(it) }
            if (includeDebugLogs) append(captured.debugLogs)
        }

    private fun summary(
        context: Context,
        rootAvailable: Boolean?,
        shizukuStatus: ShizukuStatus,
        capturedAtMillis: Long,
    ): String {
        val settings = context.getSharedPreferences(
            SettingsContract.SETTINGS_FILE,
            Context.MODE_PRIVATE,
        )
        val healthState = MonitoringHealthStore.read(context)
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val now = SystemClock.elapsedRealtime()
        val heartbeat = healthState.serviceHeartbeatElapsedTime
        val databaseHeartbeat = healthState.databaseHeartbeatElapsedTime

        @SuppressLint("AppBundleLocaleChanges")
        val reportContext =
            context.createConfigurationContext(
                Configuration(context.resources.configuration).apply {
                    setLocale(Locale.ENGLISH)
                },
            )

        fun booleanStatus(value: Boolean): String = if (value) "Yes" else "No"
        fun line(label: String, value: CharSequence): String = "$label: $value"

        val rootStatus = when (rootAvailable) {
            true -> "Yes"
            false -> "Not available"
            null -> "Not checked"
        }
        val shizukuStatusText = when (shizukuStatus) {
            ShizukuStatus.NOT_RUNNING -> "Not running"
            ShizukuStatus.PERMISSION_GRANTED -> "Yes"
            ShizukuStatus.PERMISSION_MISSING -> "Permission missing"
        }
        val optimizationStatus =
            if (powerManager.isIgnoringBatteryOptimizations(context.packageName)) "Unrestricted" else "Restricted"

        return buildString {
            append(diagnosticReportHeader(context, "Diagnostics", capturedAtMillis))
            appendLine(
                line(
                    "Notifications",
                    booleanStatus(notificationManager.areNotificationsEnabled()),
                ),
            )
            appendLine(line("Root access", rootStatus))
            appendLine(line("Shizuku access", shizukuStatusText))
            val adbGrants = AdbBatteryPermission.granted(context)
            for (permission in AdbBatteryPermission.entries) {
                appendLine(
                    line(
                        permission.permissionName,
                        if (permission in adbGrants) "Granted" else "Not granted",
                    ),
                )
            }
            appendLine(line("Battery optimization", optimizationStatus))
            val reason = ChargeSettings.assessmentLabel(ChargeSettings.read(settings))
            appendLine(line("Remaining charge trends", reportContext.getString(reason)))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.getSystemService(ActivityManager::class.java)?.let {
                    appendLine(
                        line(
                            "Background restricted",
                            booleanStatus(it.isBackgroundRestricted),
                        ),
                    )
                }
            }
            appendLine(
                line(
                    "Monitoring service",
                    monitoringStatus(
                        reportContext,
                        BackgroundServiceWatchdog.isServiceDesired(context),
                        now,
                        heartbeat,
                        "No recent response",
                    ),
                ),
            )
            appendLine(
                line(
                    "Logging database",
                    monitoringStatus(
                        reportContext,
                        settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true),
                        now,
                        databaseHeartbeat,
                        "No recent successful database access",
                    ),
                ),
            )
            appendLine(
                line(
                    "Debug logs",
                    booleanStatus(settings.getBoolean(SettingsContract.KEY_DEBUG_LOGGING, false)),
                ),
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readProcessExits(context: Context): List<ProcessExit>? {
        val exits = try {
            context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, 0, MAX_PROCESS_EXITS)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        return exits.map { exit ->
            val reason = exitReasonName(exit.reason)
            val summary =
                "${Instant.ofEpochMilli(exit.timestamp)} ${exit.processName} (pid=${exit.pid}): " +
                    "$reason (${exit.reason}), status=${exit.status}, importance=${exit.importance}"
            val description = exit.description?.lineSequence()?.firstOrNull()?.trim()
                ?.take(MAX_EXIT_DESCRIPTION_LENGTH)?.takeIf(String::isNotEmpty)
            ProcessExit(summary, description)
        }
    }

    private fun StringBuilder.appendProcessExits(exits: List<ProcessExit>?, includeDebugLogs: Boolean) {
        appendLine().appendLine("Recent Android process exits")
        if (exits.isNullOrEmpty()) {
            appendLine(if (exits == null) "Unavailable" else "None recorded by Android")
            return
        }
        for ((summary, description) in exits) {
            append(summary)
            if (includeDebugLogs) description?.let {
                append("; Android description: ").append(
                    it,
                )
            }
            appendLine()
        }
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "Exited normally"
        ApplicationExitInfo.REASON_SIGNALED -> "OS signal"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Low memory"
        ApplicationExitInfo.REASON_CRASH -> "Java crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
        ApplicationExitInfo.REASON_ANR -> "Application not responding"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Initialization failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "Permission change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Excessive resource use"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "Android user stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "Dependency died"
        ApplicationExitInfo.REASON_OTHER -> "Other system reason"
        ApplicationExitInfo.REASON_FREEZER -> "App Freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "Package state change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "Package updated"
        else -> "Unknown reason"
    }

    private fun monitoringStatus(
        context: Context,
        enabled: Boolean,
        now: Long,
        timestamp: Long,
        unavailableText: String,
    ): String {
        if (!enabled) return "Disabled"
        if (timestamp !in 1..now) return unavailableText
        if (now - timestamp >= 300_000) return "Stale - no recent response"

        val age = DiagnosticsDurationFormatter.format(context, now - timestamp)
        return "Working - last response $age ago"
    }
}
