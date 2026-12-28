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

import android.app.Application
import android.content.SharedPreferences
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReading
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsState
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChargingOemDiagnosticsTest {
    private val battery = "/sys/class/power_supply/battery"
    private val time = BatteryMeasurementTime(1_000L, 500L)
    private val policy = reading("pixel.google_battery", "$battery/charging_policy")
    private val unrelated = reading("pixel.google_battery", "$battery/health_index")

    private fun reading(provider: String, path: String) = OemReading(
        provider,
        "1",
        OemRaw(path, "unparsed input", time = time),
        listOf(OemMeasurement("approved", path, "1", OemUnit.NONE, note = "Settings conflict")),
        "root",
        0,
        time,
    )

    private fun report(reading: OemReading, raw: Boolean) = buildString {
        appendOemReadings(listOf(reading), includeRaw = raw)
    }

    @Test
    fun `charging reports export normalized public interpretations and never their local raw data`() {
        val fields = listOf(
            "charging_policy",
            "charging_state",
            "charge_to_limit",
            "charging_speed",
            "charge_stage",
            "charge_limit",
            "charge_deadline",
        )
        val rows = fields.map { reading("pixel.google_battery", "$battery/$it") } + listOf(
            reading("samsung.battery_protection", "dumpsys battery / mProtectBatteryMode"),
            reading("samsung.sm8550_full_soc", "$battery/batt_misc_event"),
            reading("oneplus.qpnp_smbcharger", "$battery/chg_protect_status"),
            reading("oplus.configfs", "/sys/class/oplus_chg/battery/charge_technology"),
        )
        for (row in rows) {
            val restricted = row.measurements.single().copy(value = "restricted", sensitivity = OemSensitivity.RAW)
            for (raw in listOf(false, true)) {
                val text = report(row.copy(measurements = row.measurements + restricted), raw)
                assertTrue(text.contains(row.raw.path))
                assertTrue(text.contains("approved: 1"))
                assertTrue(text.contains("Settings conflict"))
                assertTrue(text.contains("backend=root"))
                assertTrue(text.contains("collected="))
                assertFalse(text.contains("restricted"))
                assertFalse(text.contains("unparsed input"))
            }
        }
        assertTrue(report(unrelated, true).contains("unparsed input"))
    }

    @Test
    fun `failed and unsupported readings keep their availability and no stale interpretation`() {
        val denied = policy.copy(
            raw = OemRaw(policy.raw.path, availability = OemAvailability.INACCESSIBLE),
            latestAvailability = OemAvailability.INACCESSIBLE,
            measurements = emptyList(),
        )
        assertTrue(report(denied, true).contains("${policy.raw.path}: inaccessible"))
        for (availability in OemAvailability.entries - OemAvailability.SUCCESS) {
            val reading = policy.copy(
                raw = policy.raw.copy(value = if (availability == OemAvailability.MISSING) null else "91123"),
                latestAvailability = availability,
                retained = true,
            )
            for (raw in listOf(false, true)) {
                val text = report(reading, raw)
                assertTrue(text.contains("${policy.raw.path}: ${availability.name.lowercase()}"))
                assertTrue(text.contains("attempted="))
                assertFalse(text.contains("Settings conflict"))
                assertFalse(text.contains("91123"))
            }
        }
    }

    @Test
    fun `failed or not ready samples do not revive the previous charge session`() {
        for (availability in listOf(OemAvailability.NOT_READY, OemAvailability.FAILED)) {
            val failed = policy.copy(
                raw = OemRaw(policy.raw.path, "91123", availability),
                measurements = emptyList(),
                latestAvailability = availability,
            )
            val next = failed.retaining(policy)
            assertFalse(next.retained)
            assertTrue(next.measurements.isEmpty())
            assertEquals("91123", next.raw.value)
        }
    }

    @Test
    fun `access changes cancel an in-flight app capture before starting a new session`() {
        val app = RuntimeEnvironment.getApplication()
        val model = DiagnosticsViewModel(app)
        var cancelled = false
        val pending = object : Thread() {
            override fun interrupt() {
                cancelled = true
            }
        }

        // Drive the existing listener without connecting to Shizuku or starting real collection workers.
        fun field(name: String) = model.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field("rawWorker").set(model, pending)
        val listener = field("accessListener").get(model) as SharedPreferences.OnSharedPreferenceChangeListener
        listener.onSharedPreferenceChanged(app.getSharedPreferences("access", 0), SettingsContract.KEY_USE_ROOT)
        assertTrue(cancelled)
    }

    @Test
    fun `ending a diagnostics session invalidates charging values and preserves unrelated readings`() {
        val snapshot = AdvancedBatterySnapshot().apply {
            oemReadings = listOf(policy, unrelated)
        }
        val state = DiagnosticsState(advanced = snapshot, appRaw = snapshot, adb = snapshot)
        val stopped = state.withoutPendingLoad()
        val refreshing = state.startingRefresh(PrivilegedAccessSettings(root = true), emptySet(), statsVisible = true)
        for (capture in listOf(stopped.advanced, stopped.appRaw, stopped.adb, refreshing.advanced, refreshing.appRaw)) {
            val rows = requireNotNull(capture).oemReadings
            assertEquals(OemAvailability.STALE, rows.first().latestAvailability)
            assertFalse(report(rows.first(), true).contains("Settings conflict"))
            assertEquals(unrelated, rows.last())
        }
        assertEquals(OemAvailability.SUCCESS, snapshot.oemReadings.first().latestAvailability)
    }
}
