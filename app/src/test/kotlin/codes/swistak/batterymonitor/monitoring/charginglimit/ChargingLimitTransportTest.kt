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
    fun `Nothing refresh reuses cached reads and immediately discards a revoked shell result`() {
        var time = 0L
        var allowed = true
        var mode = "3"
        var settingsReads = 0
        val provider = DeviceChargingLimitProvider(
            RuntimeEnvironment.getApplication(),
            privilegedAccessEnabled = { allowed },
            privilegedCommand = { command ->
                when (command) {
                    "settings get system nt_battery_health" -> {
                        settingsReads++
                        mode
                    }

                    else -> null
                }
            },
            profile = metroid,
            elapsedRealtime = { time },
        )
        fun target() = resolveDetectedChargingTarget(provider.readState())
        assertEquals(ResolvedTarget(80, TargetSource.DEVICE), target())
        mode = "4"
        time += CHARGING_LIMIT_CACHE_MS - 1
        assertEquals(ResolvedTarget(80, TargetSource.DEVICE), target())
        assertEquals(1, settingsReads)
        time++
        assertEquals(ResolvedTarget(90, TargetSource.DEVICE), target())
        assertEquals(2, settingsReads)

        for ((value, kind) in listOf("1" to NoFixedLimitKind.ADAPTIVE, "0" to NoFixedLimitKind.DISABLED)) {
            mode = value
            time += CHARGING_LIMIT_CACHE_MS
            val state = provider.readState() as ChargingLimitState.NoFixedLimit
            assertEquals(kind, state.kind)
            assertEquals(setOf(ReadSource.PRIVILEGED_SHELL), state.evidence.sources)
            assertEquals(ResolvedTarget(100, TargetSource.DEFAULT), target())
        }
        mode = "2"
        time += CHARGING_LIMIT_CACHE_MS
        assertEquals(ResolvedTarget(70, TargetSource.DEVICE), target())
        allowed = false
        assertEquals(ResolvedTarget(100, TargetSource.DEFAULT), target())
        assertEquals(5, settingsReads)
    }

    private val metroid = DeviceProfile("Nothing", "A024", "Metroid", 37).withRomVersion { "5.0" }

    private fun nothingAdaptive() = ChargingLimitDetector(
        metroid,
        settings = { namespace, key ->
            check(namespace == SettingNamespace.SYSTEM && key == "nt_battery_health")
            ReadResult.Value("1", ReadSource.CONTENT_RESOLVER)
        },
        battery = { error("Unexpected battery read") },
        powerSupply = { error("Adaptive charging has no fixed threshold") },
        adapters = DEFAULT_CHARGING_LIMIT_ADAPTERS,
    ).readState()

    @Test
    fun `Nothing adaptive mode and feature result survive storage and report export`() {
        val app = RuntimeEnvironment.getApplication()
        val adaptive = nothingAdaptive()
        val diagnostics = ChargingLimitDiagnostics(app, { false })
        val snapshot = ChargingDiagnosticSnapshot(
            condition = ChargingDiagnosticCondition.Adaptive,
            capturedAtEpochMillis = 1,
            plugged = false,
            device = mapOf("manufacturer" to metroid.manufacturer),
            discoveryAccess = emptyMap(),
            sectionStatus = metroid.diagnosticAdapterSignals(),
            settings = mapOf("system/nt_battery_health" to "1 [CONTENT_RESOLVER]"),
            properties = mapOf("ro.nothing.version.id" to "5.0 [APP_SHELL]"),
            systemPackages = emptyMap(),
            powerSupplyNodes = emptyMap(),
            batteryState = emptyMap(),
            adapterStates = mapOf("nothing" to with(diagnostics) { adaptive.toDiagnosticText() }),
        )
        ChargingDiagnosticStore.append(app, snapshot)
        val report = ChargingDiagnosticReport.create(app, ChargingDiagnosticStore.read(app))
        assertTrue("feature/com.nothing.feature=false" in report)
        assertTrue("selected_adapter=nothing" in report)
        assertTrue("ro.nothing.version.id=5.0 [APP_SHELL]" in report)
        assertTrue("system/nt_battery_health=1 [CONTENT_RESOLVER]" in report)
        assertTrue("nothing=no_fixed_limit(kind=ADAPTIVE,evidence=CONFIG_SETTING,sources=[CONTENT_RESOLVER])" in report)
    }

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
            nothingAdaptive(),
            ChargingLimitState.Unavailable(
                ChargingLimitUnavailableReason.READ_FAILED,
                "oplus",
                "denied",
                true,
            ),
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
