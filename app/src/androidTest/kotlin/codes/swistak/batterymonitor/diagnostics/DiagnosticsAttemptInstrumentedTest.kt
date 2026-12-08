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
package codes.swistak.batterymonitor.diagnostics

import android.os.Parcel
import androidx.compose.runtime.saveable.SaverScope
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticOemDetails
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticRow
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticRowSaver
import codes.swistak.batterymonitor.ui.diagnostics.normalizedDiagnosticGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsAttemptInstrumentedTest {
    @Test
    fun snapshotIpcAndDialogRecreationKeepMeasurementAndFailedAttemptSeparate() {
        val old = AdvancedBatterySnapshot().apply {
            currentAverageUa = -250000
            fieldSources["current_average"] = "BatteryManager / BATTERY_PROPERTY_CURRENT_AVERAGE"
            sourceReadTimes[fieldSources.getValue("current_average")] =
                BatteryMeasurementTime(100, 10)
        }
        val failed = AdvancedBatterySnapshot().apply {
            recordCheck(
                "BatteryManager / BATTERY_PROPERTY_CURRENT_AVERAGE",
                listOf("current_average"),
                BatteryMeasurementTime(200, 20),
                true,
            )
        }
        val retained = failed.retainFailedReadingsFrom(old)
        val parcel = Parcel.obtain()
        val restored = try {
            parcel.writeBundle(retained.toBundle())
            parcel.setDataPosition(0)
            AdvancedBatterySnapshot.fromBundle(requireNotNull(parcel.readBundle(javaClass.classLoader)))
        } finally {
            parcel.recycle()
        }
        val row = normalizedDiagnosticGroups(restored, 1).flatMap { it.rows }
            .single { it.rawKey == "current_average" }
        assertEquals(100L, row.observedAtMillis)
        assertEquals(10L, row.observedElapsedMillis)
        assertEquals(200L, row.checkedAtMillis)
        assertEquals(20L, row.checkedElapsedMillis)
        assertTrue(row.checkFailed)
        assertTrue(row.retained)
        val scope = SaverScope { true }
        val saved = with(DiagnosticRowSaver) { requireNotNull(scope.save(row)) }
        assertEquals(row, DiagnosticRowSaver.restore(saved))
    }

    @Test
    fun selectedOemReadingKeepsProvenanceAcrossRecreation() {
        val row = DiagnosticRow(
            label = 0,
            rawKey = "fixture://current/cell1",
            value = "-1\u00A0mA",
            rawValue = "reading=-1000",
            unit = "µA",
            source = "/sys/class/fixture/fuel-gauge",
            observedAtMillis = 100L,
            accessMethod = "Shizuku",
            checkedAtMillis = 200L,
            retained = true,
            titleOverride = "Cell current",
            oem = DiagnosticOemDetails(
                provider = "fixture.gauge",
                schema = "gauge-1",
                status = "not_ready",
                sensitivity = "public",
                kind = "measurement",
                scope = "cell",
                channel = "1",
                note = "signed current",
                uid = 2000,
                sourceTimestampMillis = 7L,
                sourceClock = "boot",
                durationMillis = 6L,
                counterEpochMillis = 1L,
                normalizedValue = "-1000",
            ),
        )
        val scope = SaverScope { true }
        val saved = with(DiagnosticRowSaver) { requireNotNull(scope.save(row)) }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(saved)
            parcel.setDataPosition(0)
            val restored = requireNotNull(parcel.readBundle(javaClass.classLoader))
            assertEquals(row, DiagnosticRowSaver.restore(restored))
        } finally {
            parcel.recycle()
        }
    }
}
