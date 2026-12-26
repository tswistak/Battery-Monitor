/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.monitoring.charginglimit

import android.app.Application
import codes.swistak.batterymonitor.privileged.PrivilegedAccess.Backend
import codes.swistak.batterymonitor.privileged.PrivilegedAccess.CommandResult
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
class ChargingSettingDiagnosticsTest {
    private val pixel = DeviceProfile("Google", "Pixel 7a", "lynx", 37)
    private val mode = "secure/charge_optimization_mode"
    private val adaptive = "secure/adaptive_charging_enabled"
    private val active = "global/adaptive_charging_active_state"
    private val denied = ReadResult.Failed(ReadFailureReason.ACCESS_DENIED, ReadSource.CONTENT_RESOLVER)
    private val absent = ReadResult.Absent(ReadSource.CONTENT_RESOLVER)
    private val status = mutableMapOf<String, String>()
    private val settings = mutableMapOf<String, String>()
    private val queries = mutableListOf<String>()

    @Test
    fun `failed list cannot hide successful direct reads and the detector reuses them`() {
        status["settings/secure"] = "FAILED [APP_SHELL]"
        val reader = reader(mapOf(mode to direct("1"), adaptive to absent))
        val result = detect(reader, plugged = false, code = 4)
        assertTrue("evidence=CONFIG_SETTING" in result)
        assertEquals("FAILED [APP_SHELL]", status["settings/secure"])
        assertEquals("1 [CONTENT_RESOLVER]", settings[mode])
        assertTrace(mode, "listed=false", "content_resolver=OK", "fallback_attempted=false", "value=1")
        assertTrace(adaptive, "content_resolver=ABSENT", "result=ABSENT")
        assertEquals("ABSENT [APP_FILE]", status["adapter/pixel/power_supply/battery/charge_control_end_threshold"])
        assertEquals(setOf(mode, adaptive, active), queries.toSet())
        assertEquals(3, queries.size)
        assertFalse("adapter/pixel/settings/$active" in status)
    }

    @Test
    fun `unplugged Pixel exposes failed reads without inferring an exception or using a list as evidence`() {
        settings[mode] = "1 [APP_SHELL]"
        val result = detect(reader(), plugged = false, code = 1)
        assertTrue("reason=READ_FAILED" in result && "detail=ACCESS_DENIED" in result)
        assertTrace(
            mode,
            "listed=true",
            "content_resolver=ACCESS_DENIED",
            "privileged=NOT_REQUESTED",
            "result=READ_FAILED",
        )
        assertTrace(adaptive, "fallback_attempted=false", "reason=ACCESS_DENIED")
        assertEquals("1 [APP_SHELL]", settings[mode])
        assertHardware("IGNORED_UNPLUGGED", false)
        assertEquals("UNSUPPORTED_NAMESPACE", status["settings/lineage_system"])
    }

    @Test
    fun `Shizuku fallback reports backend source and combined evidence for both Pixel modes`() {
        val commands = mutableListOf<String>()
        val reader = reader(command = { command ->
            commands.add(command)
            CommandResult(if (command.endsWith("charge_optimization_mode")) "0" else "1", Backend.SHIZUKU)
        })
        val result = detect(reader, plugged = true, code = 5)
        assertTrue("kind=ADAPTIVE,evidence=SETTING_AND_HARDWARE" in result)
        assertTrace(adaptive, "content_resolver=ACCESS_DENIED", "privileged=OK [SHIZUKU]", "fallback_attempted=true")
        assertTrace(adaptive, "fallback_succeeded=true", "source=PRIVILEGED_SHELL", "value=1")
        assertHardware("ADAPTIVE", true)
        assertEquals(3, commands.size)
        val fixed = detect(reader(mapOf(mode to direct("1"))), plugged = true, code = 4)
        assertTrue("configured=80" in fixed && "evidence=SETTING_AND_HARDWARE" in fixed)
        assertHardware("LONG_LIFE", true)
    }

    @Test
    fun `failed fallback is distinct from absence and valid hardware remains usable`() {
        val result = detect(reader(command = { null }), plugged = true, code = 4)
        assertTrue("evidence=HARDWARE_STATE,sources=[SYSTEM_API]" in result)
        assertTrace(
            mode,
            "privileged=UNAVAILABLE",
            "fallback_succeeded=false",
            "result=READ_FAILED",
            "reason=COMMAND_FAILED",
        )
        assertHardware("LONG_LIFE", true)
        val normal = detect(reader(), plugged = true, code = 1)
        assertTrue("reason=READ_FAILED" in normal)
        assertHardware("NORMAL", true)
        detect(reader(), plugged = true, code = 0)
        assertHardware("UNAVAILABLE", false)
        val conflict = detect(reader(mapOf(mode to direct("0"))), plugged = true, code = 4)
        assertTrue("CONFLICTING_SIGNALS" in conflict)
    }

    @Test
    fun `unknown keys are never queried and malformed values cannot expose shell output or exception text`() {
        val reader = reader(mapOf(mode to direct("private message"), adaptive to direct("2"))) {
            CommandResult("Permission denied: private message", Backend.ROOT)
        }
        assertTrue(reader.read(SettingNamespace.SECURE, "battery_token") is ReadResult.Failed)
        val result = detect(reader, plugged = true, code = 1)
        assertTrue("UNKNOWN_VALUE" in result && "detail=none" in result)
        assertTrace(mode, "result=INVALID_VALUE")
        assertTrace(adaptive, "result=INVALID_VALUE")
        assertTrace(active, "privileged=ACCESS_DENIED [ROOT]", "fallback_succeeded=false")
        assertFalse("battery_token" in queries.toString())
        assertFalse("private" in "$settings$status$result")
        assertFalse("value=2" in status.getValue("settings/$adaptive"))
    }

    @Test
    fun `matching and selection report trusted ROM precedence and emulator exclusions`() {
        val custom = pixel.copy(hasGrapheneOsSystemPackage = true).diagnosticAdapterSignals()
        assertEquals("grapheneos", custom["selected_adapter"])
        assertEquals("true", custom["adapter/pixel/manufacturer_match"])
        assertEquals("LOWER_PRIORITY", custom["adapter/pixel/precedence"])
        val emulator = pixel.copy(device = "generic").diagnosticAdapterSignals()
        assertEquals("false", emulator["adapter/pixel/eligible"])
        assertEquals("true", emulator["adapter/pixel/emulator_excluded"])
        val nothing = DeviceProfile("Nothing", "A024", "Metroid", 37, hasNothingFeature = true)
        val known = ChargingSettingDiagnostics(nothing, false, { error("unexpected command") }) { _, key, _ ->
            check(key == "nt_battery_health")
            direct("4")
        }
        known.appendTo(settings, status)
        assertTrace("system/nt_battery_health", "result=OK", "value=4")
    }

    private val graphene =
        DeviceProfile("Google", "Pixel 9 Pro XL", "komodo", 37, hasGrapheneOsSystemPackage = true)
    private val limit = "global/battery_charge_limit"

    @Test
    fun `GrapheneOS diagnostics preserve access denial alongside hardware detection`() {
        val result = detect(reader(profile = graphene), plugged = true, code = 4, profile = graphene)
        assertEquals("SELECTED", status["adapter/grapheneos/precedence"])
        assertEquals("LOWER_PRIORITY", status["adapter/pixel/precedence"])
        assertEquals("CONSULTED", status["adapter/grapheneos/settings/$limit"])
        assertFalse("adapter/grapheneos/settings/$mode" in status)
        assertFalse("adapter/grapheneos/settings/$adaptive" in status)
        assertTrace(limit, "content_resolver=ACCESS_DENIED", "privileged=NOT_REQUESTED", "reason=ACCESS_DENIED")
        assertEquals(1, queries.count { it == limit })
        assertEquals("true", status["adapter/grapheneos/hardware_eligible"])
        assertEquals("OK [SYSTEM_API]", status["adapter/grapheneos/battery_read"])
        assertEquals("true", status["adapter/grapheneos/hardware_fallback_attempted"])
        assertEquals("LONG_LIFE", status["adapter/grapheneos/hardware_status"])
        assertEquals("true", status["adapter/grapheneos/hardware_considered"])
        assertEquals("true", status["adapter/grapheneos/hardware_fallback_used"])
        assertEquals(
            "fixed(configured=80,effective=80,systemManaged=false,evidence=HARDWARE_STATE,sources=[SYSTEM_API])",
            result,
        )
    }

    @Test
    fun `GrapheneOS diagnostics distinguish inconclusive and unplugged signals`() {
        val normal = detect(reader(profile = graphene), plugged = true, code = 1, profile = graphene)
        assertTrue("reason=READ_FAILED" in normal && "detail=ACCESS_DENIED" in normal)
        assertEquals("true", status["adapter/grapheneos/hardware_fallback_attempted"])
        assertEquals("NORMAL", status["adapter/grapheneos/hardware_status"])
        assertEquals("true", status["adapter/grapheneos/hardware_considered"])
        assertEquals("false", status["adapter/grapheneos/hardware_fallback_used"])

        val unplugged = detect(reader(profile = graphene), plugged = false, code = 4, profile = graphene)
        assertEquals(normal, unplugged)
        assertEquals("true", status["adapter/grapheneos/hardware_fallback_attempted"])
        assertEquals("IGNORED_UNPLUGGED", status["adapter/grapheneos/hardware_status"])
        assertEquals("false", status["adapter/grapheneos/hardware_considered"])
        assertEquals("false", status["adapter/grapheneos/hardware_fallback_used"])
    }

    @Test
    fun `GrapheneOS diagnostics distinguish readable configuration from unsupported hardware`() {
        val configured = reader(mapOf(limit to direct("0")), profile = graphene)
        val result = detect(configured, plugged = true, code = 4, profile = graphene)
        assertTrue("kind=DISABLED,evidence=CONFIG_SETTING" in result)
        assertEquals("true", status["adapter/grapheneos/hardware_eligible"])
        assertEquals("NOT_REQUESTED", status["adapter/grapheneos/battery_read"])
        assertEquals("false", status["adapter/grapheneos/hardware_considered"])
        assertEquals("false", status["adapter/grapheneos/hardware_fallback_attempted"])
        assertEquals("false", status["adapter/grapheneos/hardware_fallback_used"])
        assertHardware("LONG_LIFE", true)

        val emulator = graphene.copy(device = "generic")
        val failed = detect(reader(profile = emulator), plugged = true, code = 4, profile = emulator)
        assertTrue("detail=ACCESS_DENIED" in failed)
        assertEquals("false", status["adapter/grapheneos/hardware_eligible"])
        assertEquals("NOT_REQUESTED", status["adapter/grapheneos/battery_read"])
        assertEquals("false", status["adapter/grapheneos/hardware_fallback_attempted"])
        assertEquals("false", status["adapter/grapheneos/hardware_fallback_used"])
    }

    private fun direct(value: String) = ReadResult.Value(value, ReadSource.CONTENT_RESOLVER)

    private fun reader(
        reads: Map<String, ReadResult<String>> = emptyMap(),
        profile: DeviceProfile = pixel,
        command: ((String) -> CommandResult?)? = null,
    ) = ChargingSettingDiagnostics(
        profile,
        command != null,
        command ?: {
            error("unexpected command")
        },
    ) { ns, key, fallback ->
        val path = "${ns.commandName}/$key"
        queries.add(path)
        val first = reads[path] ?: denied
        first as? ReadResult.Value ?: fallback(first)
    }

    private fun detect(
        reader: ChargingSettingDiagnostics,
        plugged: Boolean,
        code: Int,
        profile: DeviceProfile = pixel,
    ): String {
        status.putAll(profile.diagnosticAdapterSignals())
        reader.appendTo(settings, status)
        val diagnostics = ChargingLimitDiagnostics(RuntimeEnvironment.getApplication(), { false })
        return diagnostics.collectAdapterStates(
            profile,
            reader,
            ReadResult.Value(BatteryChargingSnapshot(plugged, code), ReadSource.SYSTEM_API),
            status,
        ) { ReadResult.Absent(ReadSource.APP_FILE) }.getValue(status.getValue("selected_adapter"))
    }

    private fun assertHardware(signal: String, considered: Boolean) {
        assertEquals(signal, status["adapter/pixel/hardware_status"])
        assertEquals(considered.toString(), status["adapter/pixel/hardware_considered"])
    }

    private fun assertTrace(path: String, vararg fields: String) {
        val trace = status.getValue("settings/$path")
        fields.forEach { assertTrue("$it missing from $trace", it in trace) }
    }
}
