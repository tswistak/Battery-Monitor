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
package codes.swistak.batterymonitor.monitoring.charginglimit

import android.app.Application
import android.content.Context
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitContentProvider.Companion.toBundle
import codes.swistak.batterymonitor.settings.SettingsContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChargingLimitTransportTest {
    @Test
    fun `old contribution storage remains comparable after a new capture`() {
        val app = RuntimeEnvironment.getApplication()
        val preferences = app.getSharedPreferences("charging_limit_diagnostics", Context.MODE_PRIVATE)
        val old = """
            [{"condition":"FIXED_80","captured_at":12,"device":{},"properties":{},"system_packages":{},
            "settings":{"system/regular_charge_protection_open_power_level":"80 [APP_SHELL]"},
            "power_supply":{},"battery":{"plugged":"1"},"adapters":{}}]
        """.trimIndent()
        preferences.edit().putString("snapshots", old).apply()
        val legacy = ChargingDiagnosticStore.read(app).single()
        assertTrue(legacy.plugged == true)
        val recent = legacy.copy(
            condition = ChargingDiagnosticCondition.Fixed(85),
            settings = mapOf("system/regular_charge_protection_open_power_level" to "85 [APP_SHELL]"),
            sectionStatus = mapOf("lineagehealth" to "UNAVAILABLE"),
        )
        ChargingDiagnosticStore.append(app, recent)
        val saved = ChargingDiagnosticStore.read(app)
        assertEquals(saved, listOf(legacy, recent))
        assertTrue("MATCHES_TARGET_PERCENT" in ChargingDiagnosticReport.createCandidateSection(saved))
    }

    @Test
    fun `bundle preserves enabled unknown and managed evidence and manual target wins`() {
        val evidence =
            ChargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, setOf(ReadSource.CONTENT_RESOLVER))
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("limits", Context.MODE_PRIVATE)
        val resolver = ChargingTargetResolver(preferences)
        val states = listOf(
            ChargingLimitState.Fixed(90, evidence = evidence, systemManaged = true),
            ChargingLimitState.Fixed(100, evidence = evidence),
            ChargingLimitState.NoFixedLimit(NoFixedLimitKind.ADAPTIVE, evidence),
            ChargingLimitState.Unavailable(ChargingLimitUnavailableReason.READ_FAILED, "oplus", "denied", true),
        )
        for (state in states) {
            val result = ChargingLimitContentProvider.fromBundle(state.toBundle())
            assertEquals(state, result)
            assertEquals(resolveDetectedChargingTarget(state), resolver.resolveChargingTarget(result))
        }
        preferences.edit().putString(
            SettingsContract.KEY_CHARGING_TARGET_MODE,
            SettingsContract.CHARGING_TARGET_MODE_CUSTOM,
        )
            .putInt(SettingsContract.KEY_CUSTOM_CHARGING_TARGET, 77).apply()
        for (state in states) {
            assertEquals(
                ResolvedTarget(77, TargetSource.CUSTOM),
                resolver.resolveChargingTarget(state),
            )
        }
    }

    @Test
    fun `discovery exceptions are exact and provider summaries exclude schedules`() {
        for (key in listOf("asw_ui_state", "UserSmartPeakCap")) {
            assertTrue(ChargingLimitDiagnostics.matchesDiscoverySetting(SettingNamespace.SYSTEM, key))
            assertFalse(ChargingLimitDiagnostics.matchesDiscoverySetting(SettingNamespace.SECURE, key))
            assertFalse(ChargingLimitDiagnostics.matchesDiscoverySetting(SettingNamespace.SYSTEM, key + "_id"))
        }
        val prefix = "Provider: org.lineageos.platform.internal.health.ccprovider."
        assertEquals(
            "observed provider=Deadline, mode=2",
            lineageHealthSummary("${prefix}Deadline\nMode: 2\nStartTime: private"),
        )
        assertFalse(lineageHealthSummary("Provider: private.Limit").contains("private"))
        assertEquals("TRUNCATED", lineageHealthSummary("x".repeat(8193)))
    }
}
