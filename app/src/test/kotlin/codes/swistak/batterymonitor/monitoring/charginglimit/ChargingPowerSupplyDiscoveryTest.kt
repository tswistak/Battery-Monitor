/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.monitoring.charginglimit

import android.app.Application
import android.os.Build
import codes.swistak.batterymonitor.common.PrivilegedShellExecutor
import codes.swistak.batterymonitor.privileged.PrivilegedAccess.Backend
import codes.swistak.batterymonitor.privileged.PrivilegedAccess.CommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChargingPowerSupplyDiscoveryTest {
    @get:Rule val folder = TemporaryFolder()

    private val status = mutableMapOf<String, String>()
    private val readings = mutableMapOf<String, ReadResult<String>>()
    private val battery = "$CHARGING_SUPPLY_ROOT/battery/status"
    private val threshold = "$CHARGING_SUPPLY_ROOT/battery/charge_control_end_threshold"
    private val usb = "$CHARGING_SUPPLY_ROOT/usb/online"

    private val batteryPath = "$CHARGING_SUPPLY_ROOT/battery"
    private val googleFiles = mapOf(
        "charge_details" to "not for export",
        "ttf_stats" to "not for export",
        "charge_deadline" to "not for export",
        "charge_stage" to "Active",
        "charge_limit" to "80",
        "charge_to_limit" to "0",
        "charging_policy" to "5",
        "charging_state" to "5",
        "charging_speed" to "76",
    )

    private fun onPixel(test: () -> Unit) {
        val originalManufacturer = Build.MANUFACTURER
        val originalModel = Build.MODEL
        try {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", "Google")
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", "Pixel")
            test()
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", originalManufacturer)
            ReflectionHelpers.setStaticField(Build::class.java, "MODEL", originalModel)
        }
    }

    @Test
    fun `local Google BMS readings are normalized as context and never shared with adapters`() = onPixel {
        val directory = folder.newFolder("battery")
        for ((key, value) in googleFiles) directory.resolve(key).writeText(value)
        val nodes = collect(requested = false) { error("unexpected command") }
        assertTrue(nodes.isEmpty())
        assertTrue(readings.isEmpty())
        assertGoogleRows("APP_FILE")
        directory.resolve("charging_state").writeText("9876543210")
        directory.resolve("charge_stage").writeText("private-stage")
        collect(requested = false) { error("unexpected command") }
        assertFalse("9876543210" in status.toString() || "private-stage" in status.toString())
        assertTrue("availability=UNSUPPORTED" in status.getValue("google_bms/charging_state"))
        assertFalse("ADAPTIVE" in status.getValue("google_bms/charging_state"))
    }

    @Test
    fun `one privileged listing and bounded batch include only reviewed Google values`() = onPixel {
        val commands = mutableListOf<String>()
        val nodes = collect { command ->
            commands += command
            if ("find -L" in command) {
                assertTrue("-path '$batteryPath/charging_policy'" in command)
                assertFalse("-name 'charging_policy'" in command)
                val paths = googleFiles.keys.map { "$batteryPath/$it" } + listOf(
                    "$CHARGING_SUPPLY_ROOT/usb/charging_policy",
                    "$batteryPath/../battery/charge_limit",
                    "$batteryPath/ttf_details",
                    threshold,
                )
                discovery(paths.joinToString("\n"))
            } else {
                assertFalse("ttf_" in command || "charge_deadline" in command || "charge_details" in command)
                assertFalse("usb/" in command || ".." in command)
                val lines = googleFiles.map { (key, value) -> "$batteryPath/$key\tOK\t$value" }
                batch("$threshold\tOK\t80", *lines.toTypedArray())
            }
        }
        assertEquals(2, commands.size)
        assertEquals(setOf("battery/charge_control_end_threshold"), nodes.keys)
        assertEquals(nodes.keys, readings.keys)
        assertGoogleRows("SHIZUKU")
    }

    private fun assertGoogleRows(access: String) {
        val rows = status.filterKeys { it.startsWith("google_bms/") }
        assertEquals(6, rows.size)
        for ((key, value) in rows) {
            assertTrue(value, "$batteryPath/${key.substringAfter('/')}" in value)
            assertTrue(value, "sampled_at=" in value && "access=$access" in value && "availability=SUCCESS" in value)
        }
        assertTrue("FORCE_FULL" in rows.getValue("google_bms/charging_policy"))
        assertTrue("reason=" in rows.getValue("google_bms/charging_policy"))
        assertTrue("ADAPTIVE" in rows.getValue("google_bms/charging_state"))
        assertFalse("not for export" in rows.toString())
    }

    @Test
    fun `unmatched devices and unrecognized battery directories cannot contribute Google readings`() {
        val paths = googleFiles.keys.joinToString("\n") { "$batteryPath/$it" }
        collect { command ->
            assertTrue("find -L" in command && "charging_policy" !in command)
            discovery(paths)
        }
        assertFalse(status.keys.any { it.startsWith("google_bms/") })
        onPixel {
            val directory = folder.newFolder("battery")
            directory.resolve("charging_policy").writeText("5")
            directory.resolve("charge_stage").writeText("Active")
            directory.resolve("charge_limit").writeText("80")
            collect { command ->
                assertTrue("find -L" in command)
                discovery("$batteryPath/charging_state\n$batteryPath/charge_details\n$batteryPath/ttf_stats")
            }
            assertFalse(status.keys.any { it.startsWith("google_bms/") })
        }
    }

    @Test
    fun `switching access after discovery cannot reuse privileged Google markers`() = onPixel {
        collect { command ->
            if ("find -L" in command) discovery(googleFiles.keys.joinToString("\n") { "$batteryPath/$it" })
            else batch("$batteryPath/charging_policy\tOK\t5").copy(backend = Backend.ROOT)
        }
        val result = status.getValue("google_bms/charging_policy")
        assertTrue("availability=FAILED" in result && "reason=ACCESS_CHANGED" in result)
        assertFalse("FORCE_FULL" in result)
        assertTrue(readings.isEmpty())
    }

    @Test
    fun `nonzero discovery preserves validated paths and counts overlapping app reads just once`() {
        folder.newFolder("battery").resolve("status").writeText("Charging")
        val rejected = listOf(
            "find: private: permission denied", "$battery: denied", " $battery", "$battery ",
            "$CHARGING_SUPPLY_ROOT/../status", "$CHARGING_SUPPLY_ROOT/battery/sub/status",
            "$CHARGING_SUPPLY_ROOT/battery/serial_number", "/other/battery/status", "battery/status",
            "$CHARGING_SUPPLY_ROOT/bad;name/status", "$CHARGING_SUPPLY_ROOT/battery/lrc_socmax",
            "$CHARGING_SUPPLY_ROOT/" + "x".repeat(256) + "/status",
        )
        val nodes = collect { command ->
            if ("find -L" in command) {
                assertTrue("2>/dev/null" in command)
                discovery((rejected + listOf(battery, battery, threshold, usb)).joinToString("\n"), 1)
            } else {
                assertTrue(threshold in command && usb in command)
                assertFalse(battery in command || "private" in command || "bad;name" in command)
                batch("$threshold\tOK\t80", "$usb\tFAILED")
            }
        }
        assertEquals(setOf("battery/status", "battery/charge_control_end_threshold", "usb/online"), nodes.keys)
        assertFalse("private" in (status.toString() + nodes.toString()))
        assertEquals(setOf("battery/status", "battery/charge_control_end_threshold"), readings.keys)
        assertEquals(
            ReadResult.Value("80", ReadSource.PRIVILEGED_SHELL),
            readings["battery/charge_control_end_threshold"],
        )
        assertStatus("privileged_discovery", "PARTIAL [SHIZUKU]")
        assertStatus("privileged_exit_code", "1")
        assertStatus("privileged_failure", "NONZERO_EXIT")
        assertStatus("local_discovered", "1")
        assertStatus("privileged_discovered", "3")
        assertStatus("rejected", rejected.size.toString())
        assertStatus("discovered", "3")
        assertStatus("selected", "3")
        assertStatus("readable", "2")
        assertStatus("unreadable", "1")
    }

    @Test
    fun `successful empty discovery differs from nonzero with no usable output`() {
        assertTrue(collect { discovery("") }.isEmpty())
        assertStatus("privileged_discovery", "OK [SHIZUKU]")
        assertStatus("privileged_exit_code", "0")
        assertStatus("capped", "false")
        assertStatus("discovered", "0")
        assertStatus("readable", "0")
        assertStatus("unreadable", "0")
        folder.newFolder("battery").resolve("status").writeText("Charging")
        assertEquals(setOf("battery/status"), collect { discovery("find: denied", 1) }.keys)
        assertStatus("privileged_discovery", "FAILED [SHIZUKU]")
        assertStatus("rejected", "1")
        assertStatus("readable", "1")
    }

    @Test
    fun `no request and failed transport preserve local data without inventing an exit code`() {
        folder.newFolder("battery").resolve("status").writeText("Charging")
        assertEquals(1, collect(requested = false) { error("unexpected command") }.size)
        assertStatus("privileged_discovery", "NOT_REQUESTED")
        assertEquals(1, collect { null }.size)
        assertStatus("privileged_discovery", "FAILED [PRIVILEGED_SHELL]")
        assertStatus("privileged_failure", "COMMAND_FAILED")
        assertStatus("privileged_exit_code", null)
    }

    @Test
    fun `rejected and duplicate paths do not consume the valid node budget`() {
        val records = ("unrelated\n$battery\n").repeat(250) + usb
        val nodes = collect {
            if ("find -L" in it) discovery(records) else batch("$battery\tOK\t1", "$usb\tOK\t1")
        }
        assertEquals(2, nodes.size)
        assertStatus("privileged_discovery", "OK [SHIZUKU]")
        assertStatus("rejected", "250")
        assertStatus("discovery_capped", "false")
        assertStatus("selection_capped", "false")
        assertStatus("truncated", "false")
        assertStatus("readable", "2")
    }

    @Test
    fun `privileged discovery and combined selection enforce separate caps`() {
        folder.newFolder("battery").resolve("status").writeText("Charging")
        val records = (1..201).joinToString("\n") { "$CHARGING_SUPPLY_ROOT/usb$it/status" }
        val nodes = collect { if ("find -L" in it) discovery(records) else null }
        assertEquals(200, nodes.size)
        assertStatus("privileged_discovered", "200")
        assertStatus("discovered", "201")
        assertStatus("discovery_capped", "true")
        assertStatus("capped", "true")
        assertStatus("selection_capped", "true")
        assertStatus("selected", "200")
        assertStatus("readable", "1")
        assertStatus("unreadable", "199")
    }

    @Test
    fun `byte cap salvages only complete records and never reports success`() {
        val body = "$threshold\n".padEnd(240 * 1024 - usb.length - 1, 'x') + "\n$usb"
        val nodes = collect {
            if ("find -L" in it) CommandResult("__BM_SUPPLIES_START__\n$body\n__BM_SUPPLIES_END__", Backend.ROOT)
            else batch("$threshold\tOK\t80")
        }
        assertEquals(setOf("battery/charge_control_end_threshold"), nodes.keys)
        assertStatus("privileged_discovery", "PARTIAL [ROOT]")
        assertStatus("truncated", "true")
        assertStatus("privileged_failure", "TRUNCATED")
        assertStatus("privileged_exit_code", null)
    }

    @Test
    fun `incomplete transport timeout and interruption are failures`() {
        assertTrue(collect { CommandResult("__BM_SUPPLIES_START__\n$threshold\n", Backend.ROOT) }.isEmpty())
        assertStatus("privileged_discovery", "FAILED [ROOT]")
        assertStatus("privileged_failure", "INCOMPLETE_OUTPUT")
        assertTrue(collect { throw TimeoutException() }.isEmpty())
        assertStatus("privileged_failure", "TIMEOUT")
        try {
            assertTrue(collect { throw InterruptedException() }.isEmpty())
            assertStatus("privileged_failure", "INTERRUPTED")
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `nonzero node read cannot supply a value even after successful discovery`() {
        val nodes = collect { if ("find -L" in it) discovery(threshold) else batch("$threshold\tOK\t80", exit = 1) }
        assertFalse("80" in nodes.values.single())
        assertTrue(readings.isEmpty())
        assertStatus("privileged_discovery", "OK [SHIZUKU]")
        assertStatus("readable", "0")
        assertStatus("unreadable", "1")
    }

    @Test
    fun `contradictory duplicate node responses cannot be reused for corroboration`() {
        collect {
            if ("find -L" in it) discovery(threshold) else batch("$threshold\tOK\t80", "$threshold\tOK\t90")
        }
        assertTrue(readings.isEmpty())
        assertStatus("readable", "0")
        assertStatus("unreadable", "1")
    }

    @Test
    fun `shell wrapper keeps nonzero stdout and excludes stderr before the transport merges streams`() {
        val shell = PrivilegedShellExecutor()
        val fakeFind = "find() { echo '$threshold'; echo '$usb' >&2; return 1; }"
        val nodes = collect { command ->
            if ("find -L" in command) {
                val output = requireNotNull(shell.run("$fakeFind\n$command"))
                CommandResult(output, Backend.SHIZUKU)
            } else {
                batch("$threshold\tOK\t80")
            }
        }
        assertEquals(setOf("battery/charge_control_end_threshold"), nodes.keys)
        assertStatus("privileged_discovery", "PARTIAL [SHIZUKU]")
        assertStatus("privileged_exit_code", "1")
        assertStatus("rejected", "0")
    }

    private fun collect(requested: Boolean = true, command: (String) -> CommandResult?): Map<String, String> {
        status.clear()
        readings.clear()
        val diagnostics = ChargingLimitDiagnostics(RuntimeEnvironment.getApplication(), { requested }, command)
        return diagnostics.collectPowerSupplyNodes(
            DeviceProfile("Google", "Pixel 7a", "lynx", 37),
            status,
            readings,
            folder.root,
        )
    }

    private fun assertStatus(key: String, expected: String?) = assertEquals(key, expected, status["power_supply/$key"])

    private fun discovery(paths: String, exit: Int = 0) = CommandResult(
        listOf(
            "__BM_SUPPLIES_START__",
            paths,
            "__BM_SUPPLIES_EXIT__:$exit",
            "",
            "__BM_SUPPLIES_END__",
        ).joinToString("\n"),
        Backend.SHIZUKU,
    )

    private fun batch(vararg lines: String, exit: Int = 0) =
        CommandResult("${lines.joinToString("\n")}\n__BATTERY_MONITOR_EXIT_CODE__:$exit", Backend.SHIZUKU)
}
