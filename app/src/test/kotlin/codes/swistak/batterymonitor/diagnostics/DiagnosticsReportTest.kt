/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.diagnostics

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemClock
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReading
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class DiagnosticsReportTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun `Android process exits remain bounded and only the detailed report has descriptions`() {
        val activityManager = shadowOf(context.getSystemService(ActivityManager::class.java))
        val timestamp = Instant.parse("2026-11-14T10:00:00Z")
        repeat(20) { index ->
            activityManager.addApplicationExitInfo(
                ApplicationExitInfoBuilder.newBuilder()
                    .setProcessName(if (index == 0) "old-process" else context.packageName)
                    .setPid(300 + index).setReason(ApplicationExitInfo.REASON_CRASH).build(),
            )
        }
        val description = "stop codes.swistak.batterymonitor due to test"
        val continuation = "private data on the next line"
        val trace = "private trace data"
        val process = "codes.swistak.batterymonitor.BIS"
        activityManager.addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder().setProcessName(process).setPid(999)
                .setReason(ApplicationExitInfo.REASON_USER_REQUESTED)
                .setDescription("$description\n$continuation")
                .setTimestamp(timestamp.toEpochMilli()).setTraceInputStream(trace.byteInputStream())
                .build(),
        )

        val captured = capture()
        val standard = DiagnosticsReport.create(captured)
        assertTrue(standard.contains("$timestamp $process (pid=999)"))
        assertTrue(standard.contains("USER_REQUESTED (${ApplicationExitInfo.REASON_USER_REQUESTED})"))
        assertFalse(standard.contains("old-process"))
        assertFalse(standard.contains(description))

        activityManager.addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder().setProcessName("exit-after-capture").build(),
        )
        val detailed = DiagnosticsReport.create(captured, includeDebugLogs = true)
        assertFalse(detailed.contains("exit-after-capture"))
        assertTrue(detailed.contains(description))
        assertFalse(detailed.contains(continuation))
        assertFalse(detailed.contains(trace))
    }

    @Test
    @Config(sdk = [28])
    fun `diagnostics report is available before Android process exit history`() {
        assertTrue(DiagnosticsReport.create(capture()).contains("Monitoring service"))
    }

    @Test
    fun `OEM formatting uses captured readings and gates raw and identifiers independently of debug logs`() {
        val collected = BatteryMeasurementTime(1_790_000_000_000)
        val attempted = BatteryMeasurementTime(1_790_000_030_000)
        val energyPath = "/sys/test/energy"
        val serialPath = "/sys/test/serial_number"
        val snapshot = AdvancedBatterySnapshot().apply {
            oemReadings = listOf(
                OemReading(
                    "test-meter",
                    "2",
                    OemRaw(energyPath, "raw-rail-header\nenergy=0", time = collected),
                    listOf(
                        OemMeasurement(
                            "rail_energy",
                            energyPath,
                            "0",
                            OemUnit.MICROJOULES,
                            OemKind.COUNTER,
                            OemScope.RAIL,
                            channel = "rail0",
                            sourceTimestampMillis = 351_226L,
                            sourceClock = OemClock.BOOT,
                        ),
                    ),
                    "shizuku",
                    2000,
                    attempted,
                    retained = true,
                    latestAvailability = OemAvailability.FAILED,
                ),
                OemReading(
                    "test-gauge",
                    "1",
                    OemRaw(serialPath, "73469821", sensitivity = OemSensitivity.IDENTIFIER),
                    listOf(
                        OemMeasurement(
                            "serial_number",
                            serialPath,
                            "73469821",
                            sensitivity = OemSensitivity.IDENTIFIER,
                        ),
                    ),
                    "root",
                    0,
                    attempted,
                ),
            )
        }
        val captured = capture(listOf(snapshot))
        snapshot.oemReadings = emptyList()
        val standard = DiagnosticsReport.create(captured, includeDebugLogs = true)
        assertTrue(standard.contains("Report schema: 2"))
        assertTrue(standard.contains("test-meter/2 $energyPath: failed"))
        assertTrue(standard.contains("retained from earlier read"))
        assertTrue(standard.contains("rail_energy [rail0]: 0 µJ"))
        assertTrue(standard.contains("source time=351226 ms since boot"))
        assertTrue(standard.contains("backend=shizuku; uid=2000"))
        assertTrue(standard.contains("collected=${Instant.ofEpochMilli(collected.wallMillis)}"))
        assertTrue(standard.contains("attempted=${Instant.ofEpochMilli(attempted.wallMillis)}"))
        assertFalse(standard.contains("raw-rail-header"))
        assertFalse(standard.contains(serialPath))
        assertFalse(standard.contains("73469821"))

        val detailed = DiagnosticsReport.create(captured, includeOemRaw = true)
        assertTrue(detailed.contains("    raw-rail-header\n    energy=0"))
        assertTrue(detailed.contains("test-gauge/1 $serialPath: success"))
        assertTrue(detailed.contains("73469821"))
        assertEquals(
            standard.lineSequence().first { it.startsWith("Generated:") },
            detailed.lineSequence().first { it.startsWith("Generated:") },
        )
    }

    private fun capture(oemSnapshots: List<AdvancedBatterySnapshot> = emptyList()) = DiagnosticsReport.capture(
        context,
        null,
        DiagnosticsReport.ShizukuStatus.NOT_RUNNING,
        oemSnapshots,
    )
}
