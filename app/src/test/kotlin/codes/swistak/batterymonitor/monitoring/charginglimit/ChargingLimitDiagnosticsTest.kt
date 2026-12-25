/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.monitoring.charginglimit

import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargingLimitDiagnosticsTest {
    private val redactionKey = ByteArray(32) { it.toByte() }

    @Test
    fun `charging reports only admit reviewed power supply properties`() {
        val device = OemDevice()
        assertTrue(
            isReviewedChargingReportNode(
                "usb/input_current_limit",
                sony = false,
                device = device,
            ),
        )
        assertTrue(
            isReviewedChargingReportNode(
                "battery/charge_control_end_threshold",
                sony = false,
                device = device,
            ),
        )
        assertTrue(
            isReviewedChargingReportNode(
                "battery_ext/lrc_socmax",
                sony = true,
                device = device,
            ),
        )
        assertFalse(
            isReviewedChargingReportNode(
                "battery_ext/lrc_socmax",
                sony = false,
                device = device,
            ),
        )
        assertFalse(isReviewedChargingReportNode("usb/lrc_socmax", sony = true, device = device))
        assertFalse(
            isReviewedChargingReportNode(
                "maxfg/status",
                sony = false,
                device = OemDevice(brand = "google"),
            ),
        )

        val unsafe = listOf(
            "battery/cisd_data_d_json",
            "battery/batt_safety",
            "bms/uevent",
            "bms/capacity",
            "usb/charge_full",
            "../status",
            "battery/device/status",
            "battery/serial_number",
        )
        val reader = AndroidPowerSupplyReader(privilegedAccessEnabled = { true }) {
            error("Unreviewed property reached shell: $it")
        }
        unsafe.forEach { path ->
            assertFalse(path, isReviewedChargingReportNode(path, sony = true, device = device))
            assertEquals(
                ReadResult.Failed(ReadFailureReason.INVALID_OUTPUT, ReadSource.APP_FILE),
                reader.read(path),
            )
        }
    }

    @Test
    fun `numeric and known mode values remain useful`() {
        assertEquals("80", DiagnosticValueRedactor.sanitizeWithKey("80", redactionKey))
        assertEquals(
            "adaptive",
            DiagnosticValueRedactor.sanitizeWithKey("adaptive", redactionKey),
        )
    }

    @Test
    fun `unexpected strings get stable opaque tokens that preserve changes`() {
        val privateValue = "reader@example.invalid private-location"
        val first = DiagnosticValueRedactor.sanitizeWithKey(privateValue, redactionKey)
        val second = DiagnosticValueRedactor.sanitizeWithKey(privateValue, redactionKey)
        val different = DiagnosticValueRedactor.sanitizeWithKey("different", redactionKey)

        assertEquals(first, second)
        assertFalse(first == different)
        assertFalse(first == "<redacted>")
        assertFalse(first.contains("reader"))
        assertFalse(first.contains("example.invalid"))
        assertFalse(first.contains("private-location"))
    }

    @Test
    fun `dynamic fixed conditions persist and validate percentages`() {
        val condition = ChargingDiagnosticCondition.Fixed(85)

        assertEquals("FIXED:85", condition.toStorageValue())
        assertEquals(ChargingDiagnosticCondition.fromStorageValue("FIXED:85"), condition)
        assertEquals(
            ChargingDiagnosticCondition.fromStorageValue("FIXED_70"),
            ChargingDiagnosticCondition.Fixed(70),
        )
    }

    @Test
    fun `different redacted values remain visible as a candidate change`() {
        val banana = DiagnosticValueRedactor.sanitizeWithKey("banana", redactionKey)
        val pineapple = DiagnosticValueRedactor.sanitizeWithKey("pineapple", redactionKey)

        val section = ChargingDiagnosticReport.createCandidateSection(
            listOf(
                snapshot(ChargingDiagnosticCondition.Off, banana),
                snapshot(ChargingDiagnosticCondition.Fixed(80), pineapple),
            ),
        )

        assertTrue(section.contains("settings/global/some_charge_mode"))
        assertTrue(section.contains("REDACTED_VALUE_CHANGED"))
        assertTrue(section.contains(banana))
        assertTrue(section.contains(pineapple))
    }

    @Test
    fun `candidate ranking separates configuration signals from volatile numbers`() {
        val section = ChargingDiagnosticReport.createCandidateSection(
            listOf(
                signalSnapshot(ChargingDiagnosticCondition.Fixed(80), "80", "1", "3", "2557059"),
                signalSnapshot(ChargingDiagnosticCondition.Fixed(85), "85", "1", "3", "2552497"),
                signalSnapshot(ChargingDiagnosticCondition.Off, "85", "0", "3", "2551461"),
                signalSnapshot(ChargingDiagnosticCondition.Adaptive, "85", "0", "1", "2550402"),
            ),
        )

        assertTrue(section.contains("charging_limit [MATCHES_TARGET_PERCENT]"))
        assertTrue(section.contains("charging_enabled [BOOLEAN_ENABLE_SIGNAL]"))
        assertTrue(section.contains("charging_mode [SMALL_ENUM_SIGNAL]"))
        assertTrue(section.contains("charge_now_raw [NUMERIC_VALUE_CHANGED]"))
        assertTrue(
            section.indexOf("charging_limit") < section.indexOf("Other changing values:"),
        )
        assertTrue(
            section.indexOf("charge_now_raw") > section.indexOf("Other changing values:"),
        )
    }

    @Test
    fun `Pixel 7a plugged report separates fixed and adaptive switches including the global active state`() {
        fun pixel(condition: ChargingDiagnosticCondition, status: Int, fixed: Int, adaptive: Int) =
            snapshot(condition, fixed.toString()).copy(
                plugged = true,
                device = mapOf("manufacturer" to "Google", "model" to "Pixel 7a", "device" to "lynx", "api" to "37"),
                discoveryAccess = mapOf("privileged_backend" to "SHIZUKU"),
                batteryState = mapOf(
                    "level" to "80",
                    "scale" to "100",
                    "plugged" to "1",
                    "status" to "2",
                    "charging_status" to status.toString(),
                ),
                settings = mapOf(
                    "secure/charge_optimization_mode" to "$fixed [SHIZUKU]",
                    "secure/adaptive_charging_enabled" to "$adaptive [SHIZUKU]",
                    "global/adaptive_charging_active_state" to "$adaptive [SHIZUKU]",
                ),
            )
        val report = listOf(
            pixel(ChargingDiagnosticCondition.Fixed(80), 4, 1, 0),
            pixel(ChargingDiagnosticCondition.Adaptive, 5, 0, 1),
            pixel(ChargingDiagnosticCondition.Off, 1, 0, 0),
        )
        for (samples in listOf(report, report.reversed(), report + report)) {
            val section = ChargingDiagnosticReport.createCandidateSection(samples)
            val high = section.substringBefore("Other changing values:")
            assertTrue(high, "secure/charge_optimization_mode [BOOLEAN_ENABLE_SIGNAL]" in high)
            assertTrue(high, "secure/adaptive_charging_enabled [BOOLEAN_ADAPTIVE_SIGNAL]" in high)
            assertTrue(high, "global/adaptive_charging_active_state [BOOLEAN_ADAPTIVE_SIGNAL]" in high)
            assertTrue(high.indexOf("BOOLEAN_ENABLE_SIGNAL") < high.indexOf("BOOLEAN_ADAPTIVE_SIGNAL"))
        }
    }

    @Test
    fun `adaptive switches require consistent observations of fixed adaptive and disabled charging`() {
        val first = snapshot(ChargingDiagnosticCondition.Fixed(70), "false")
        val second = snapshot(ChargingDiagnosticCondition.Fixed(95), "OFF")
        val off = snapshot(ChargingDiagnosticCondition.Off, "disabled")
        val adaptive = snapshot(ChargingDiagnosticCondition.Adaptive, "Enabled")
        val complete = listOf(adaptive, first, off, second, snapshot(ChargingDiagnosticCondition.Adaptive, "1"))
        fun high(samples: List<ChargingDiagnosticSnapshot>) =
            ChargingDiagnosticReport.createCandidateSection(samples).substringBefore("Other changing values:")

        assertTrue("some_charge_mode [BOOLEAN_ADAPTIVE_SIGNAL]" in high(complete))
        for (missing in listOf(listOf(first, adaptive), listOf(adaptive, off), listOf(first, second, off))) {
            assertFalse("some_charge_mode" in high(missing))
        }
        for (sample in complete) {
            val opposite = if (sample.condition == ChargingDiagnosticCondition.Adaptive) "0" else "1"
            for (bad in listOf(opposite, "unknown", "2", "01", "1.0", "<failed:ACCESS_DENIED>", "<absent>")) {
                assertFalse(bad, "some_charge_mode" in high(complete + snapshot(sample.condition, bad)))
            }
            assertFalse("some_charge_mode" in high(complete + sample.copy(settings = emptyMap())))
        }
    }

    @Test
    fun `general enable switches and incomplete adaptive observations cannot masquerade as fixed switches`() {
        val fixed = listOf(
            snapshot(ChargingDiagnosticCondition.Fixed(70), "1"),
            snapshot(ChargingDiagnosticCondition.Fixed(90), "1"),
            snapshot(ChargingDiagnosticCondition.Off, "0"),
        )
        assertTrue("BOOLEAN_ENABLE_SIGNAL" in ChargingDiagnosticReport.createCandidateSection(fixed))
        val adaptive = snapshot(ChargingDiagnosticCondition.Adaptive, "0")
        for (extra in listOf(
            listOf(snapshot(ChargingDiagnosticCondition.Adaptive, "1")),
            listOf(adaptive, snapshot(ChargingDiagnosticCondition.Adaptive, "1")),
            listOf(adaptive.copy(settings = emptyMap())),
            listOf(snapshot(ChargingDiagnosticCondition.Adaptive, "<failed:ACCESS_DENIED>")),
        )) {
            val section = ChargingDiagnosticReport.createCandidateSection(fixed + extra)
            assertFalse(section, "some_charge_mode" in section.substringBefore("Other changing values:"))
        }
    }

    @Test
    fun `boolean telemetry and counters stay out of high confidence even with repeated fixed targets`() {
        fun noise(condition: ChargingDiagnosticCondition, flag: String) = snapshot(condition, flag).copy(
            settings = mapOf(
                "system/charging_counter" to flag,
                "secure/adaptive_charge_timestamp" to flag,
                "global/battery_level" to flag,
                "system/screen_brightness" to flag,
            ),
            powerSupplyNodes = mapOf("battery/online" to flag),
        )
        val samples = listOf(
            noise(ChargingDiagnosticCondition.Fixed(80), "0"),
            noise(ChargingDiagnosticCondition.Adaptive, "1"),
            noise(ChargingDiagnosticCondition.Fixed(90), "0"),
            noise(ChargingDiagnosticCondition.Off, "0"),
        )
        val section = ChargingDiagnosticReport.createCandidateSection(samples)
        assertFalse(section.contains("SIGNAL]"))
        assertTrue("battery/online [NUMERIC_VALUE_CHANGED]" in section.substringAfter("Other changing values:"))
    }

    @Test
    fun `read metadata failures and adapter reasons alone never create configuration candidates`() {
        val first = snapshot(ChargingDiagnosticCondition.Fixed(80), "1").copy(
            settings = mapOf(
                "secure/charge_mode" to "1 [CONTENT_RESOLVER]",
                "global/charging_enabled" to "<failed:ACCESS_DENIED> [CONTENT_RESOLVER]",
                "system/charge_switch" to "<absent> [CONTENT_RESOLVER]",
            ),
            adapterStates = mapOf("test" to "unavailable(reason=READ_FAILED)"),
            sectionStatus = mapOf("settings/secure/charge_mode" to "OK"),
        )
        val second = first.copy(
            condition = ChargingDiagnosticCondition.Adaptive,
            settings = mapOf(
                "secure/charge_mode" to "1 [SHIZUKU]",
                "global/charging_enabled" to "<failed:COMMAND_FAILED> [PRIVILEGED_SHELL]",
                "system/charge_switch" to "0 [CONTENT_RESOLVER]",
            ),
            adapterStates = mapOf("test" to "no_fixed_limit(kind=ADAPTIVE)"),
            sectionStatus = mapOf("settings/secure/charge_mode" to "ACCESS_DENIED"),
        )
        val report = ChargingDiagnosticReport.createCandidateSection(listOf(first, second))
        assertFalse("settings/" in report)
        assertFalse("adapters/" in report)
    }

    private fun metroidSnapshots(): List<ChargingDiagnosticSnapshot> {
        val eightHours = 8 * 60 * 60 * 1000L
        fun metroid(condition: ChargingDiagnosticCondition, mode: String, level: Int, time: Long) =
            snapshot(condition, mode).copy(
                capturedAtEpochMillis = time,
                plugged = false,
                device = mapOf(
                    "manufacturer" to "Nothing",
                    "model" to "A024",
                    "device" to "Metroid",
                    "product" to "MetroidEEA",
                    "android_release" to "17",
                    "api" to "37",
                ),
                discoveryAccess = mapOf("privileged_backend" to "none"),
                properties = mapOf("ro.nothing.version.id" to "5.0 [APP_SHELL]"),
                settings = mapOf("system/nt_battery_health" to "$mode [CONTENT_RESOLVER]"),
                batteryState = mapOf("level" to level.toString(), "plugged" to "0"),
            )
        return listOf(
            metroid(ChargingDiagnosticCondition.Fixed(80), "3", 4, 0),
            metroid(ChargingDiagnosticCondition.Fixed(90), "4", 4, 1_000),
            metroid(ChargingDiagnosticCondition.Off, "0", 4, 2_000),
            metroid(ChargingDiagnosticCondition.Adaptive, "1", 100, eightHours),
            metroid(ChargingDiagnosticCondition.Fixed(70), "2", 100, eightHours + 1_000),
            metroid(ChargingDiagnosticCondition.Off, "0", 100, eightHours + 2_000),
        )
    }

    @Test
    fun `Nothing A024 five distinct modes remain high confidence across both unplugged sessions`() {
        val snapshots = metroidSnapshots()
        val candidate = "settings/system/nt_battery_health [ENUM_ENCODED_TARGET]"
        for (samples in listOf(snapshots, snapshots.reversed())) {
            val section = ChargingDiagnosticReport.createCandidateSection(samples)
            assertTrue(section, candidate in section.substringBefore("Other changing values:"))
        }

        val contradictory = snapshots.dropLast(1) + snapshots.last().copy(settings = snapshots.first().settings)
        assertFalse(candidate in ChargingDiagnosticReport.createCandidateSection(contradictory))
        val counter = snapshots.map {
            it.copy(settings = mapOf("system/charging_limit_count" to it.settings.values.single()))
        }
        assertFalse("ENUM_ENCODED_TARGET" in ChargingDiagnosticReport.createCandidateSection(counter))
    }

    @Test
    fun `Nothing A024 unplugged report ranks the encoded target between direct limits and mode switches`() {
        val snapshots = metroidSnapshots().take(3)
        val section = ChargingDiagnosticReport.createCandidateSection(snapshots)
        val candidate = "settings/system/nt_battery_health [ENUM_ENCODED_TARGET]"
        assertTrue(candidate in section.substringBefore("Other changing values:"))
        assertTrue("Fixed charging target 90% = 4 [CONTENT_RESOLVER]" in section)

        val combined = snapshots.map { sample ->
            val percent = (sample.condition as? ChargingDiagnosticCondition.Fixed)?.percent
            val signals = signalSnapshot(
                sample.condition,
                (percent ?: 90).toString(),
                if (percent == null) "0" else "1",
                if (percent == null) "0" else "2",
                (percent ?: 0).toString(),
            )
            sample.copy(settings = sample.settings + signals.settings)
        }
        val ranked = ChargingDiagnosticReport.createCandidateSection(combined)
        val positions = listOf(
            "MATCHES_TARGET_PERCENT",
            "ENUM_ENCODED_TARGET",
            "BOOLEAN_ENABLE_SIGNAL",
            "SMALL_ENUM_SIGNAL",
            "Other changing values:",
        ).map { ranked.indexOf(it) }
        assertTrue(ranked, positions.all { it >= 0 } && positions == positions.sorted())
    }

    @Test
    fun `encoded settings require corroboration and consistent distinct codes across all snapshots`() {
        val low = snapshot(ChargingDiagnosticCondition.Fixed(70), "2")
        val high = snapshot(ChargingDiagnosticCondition.Fixed(90), "4")
        val off = snapshot(ChargingDiagnosticCondition.Off, "0")
        fun encoded(vararg samples: ChargingDiagnosticSnapshot): Boolean =
            "ENUM_ENCODED_TARGET" in ChargingDiagnosticReport.createCandidateSection(samples.toList())

        assertTrue(encoded(low, high, low, high))
        val zero = snapshot(low.condition, "0")
        val one = snapshot(high.condition, "1")
        assertTrue(encoded(zero, one, zero, one))
        assertTrue(encoded(low, high, off, high, off))
        assertFalse(encoded(low, high))
        assertFalse(encoded(low, low, off))
        assertFalse(encoded(low, high, off, snapshot(low.condition, "3")))
        assertFalse(encoded(low, high, off, snapshot(ChargingDiagnosticCondition.Fixed(85), "4")))
        assertFalse(encoded(low, high, off, snapshot(off.condition, "1")))
        assertFalse(encoded(low, high, snapshot(off.condition, "2")))
        assertFalse(encoded(low, high, off, snapshot(ChargingDiagnosticCondition.Adaptive, "4")))
        for (invalid in listOf("04", "4.0", "33", "1700000000", "<failed:ACCESS_DENIED>", "<absent>")) {
            assertFalse(invalid, encoded(low, snapshot(high.condition, invalid), off))
        }
    }

    @Test
    fun `small counters telemetry and unrelated settings stay out of encoded targets`() {
        fun noisy(condition: ChargingDiagnosticCondition, code: String) = snapshot(condition, code).copy(
            settings = listOf(
                "charge_limit_counter",
                "battery_protection_timestamp",
                "battery_level",
                "charging_current",
                "charging_temperature",
                "screen_brightness",
                "eye_protection_mode",
                "battery_saver_mode",
            ).associate { "system/$it" to code },
            powerSupplyNodes = mapOf("battery/charge_control_limit" to code),
            properties = mapOf("ro.test.charge_mode" to code),
            batteryState = mapOf("level" to code),
        )
        val section = ChargingDiagnosticReport.createCandidateSection(
            listOf(
                noisy(ChargingDiagnosticCondition.Fixed(80), "3"),
                noisy(ChargingDiagnosticCondition.Fixed(90), "4"),
                noisy(ChargingDiagnosticCondition.Off, "0"),
            ),
        )
        assertFalse("ENUM_ENCODED_TARGET" in section)
        assertTrue("charge_limit_counter [NUMERIC_VALUE_CHANGED]" in section.substringAfter("Other changing values:"))
    }

    @Test
    fun `diagnostic signals show the Nothing feature result and winning adapter even for custom ROMs`() {
        val base = DeviceProfile("Nothing", "A024", "Metroid", 37)
        val feature = "feature/com.nothing.feature"
        val missing = base.diagnosticAdapterSignals()
        assertEquals("false", missing[feature])
        assertEquals("none", missing["selected_adapter"])
        assertTrue("nothing_os" in missing)
        val propertyOnly = base.copy(hasNothingFeature = null).withRomVersion { "5.0" }.diagnosticAdapterSignals()
        assertEquals("unavailable", propertyOnly[feature])
        assertEquals("nothing", propertyOnly["selected_adapter"])
        val custom = base.copy(hasNothingFeature = true, hasLineageSettingsProvider = true).diagnosticAdapterSignals()
        assertEquals("true", custom[feature])
        assertEquals("lineageos", custom["selected_adapter"])
        assertFalse(feature in base.copy(manufacturer = "CMF").diagnosticAdapterSignals())
    }

    private fun snapshot(condition: ChargingDiagnosticCondition, value: String): ChargingDiagnosticSnapshot =
        ChargingDiagnosticSnapshot(
            condition = condition,
            capturedAtEpochMillis = 0,
            plugged = false,
            device = emptyMap(),
            discoveryAccess = emptyMap(),
            sectionStatus = emptyMap(),
            settings = mapOf("global/some_charge_mode" to "$value [APP_SHELL]"),
            properties = emptyMap(),
            systemPackages = emptyMap(),
            powerSupplyNodes = emptyMap(),
            batteryState = emptyMap(),
            adapterStates = emptyMap(),
        )

    private fun signalSnapshot(
        condition: ChargingDiagnosticCondition,
        limit: String,
        enabled: String,
        mode: String,
        telemetry: String,
    ): ChargingDiagnosticSnapshot = ChargingDiagnosticSnapshot(
        condition = condition,
        capturedAtEpochMillis = 0,
        plugged = false,
        device = emptyMap(),
        discoveryAccess = emptyMap(),
        sectionStatus = emptyMap(),
        settings = mapOf(
            "global/charging_limit" to "$limit [APP_SHELL]",
            "global/charging_enabled" to "$enabled [APP_SHELL]",
            "global/charging_mode" to "$mode [APP_SHELL]",
        ),
        properties = emptyMap(),
        systemPackages = emptyMap(),
        powerSupplyNodes = mapOf("bms/charge_now_raw" to "$telemetry [APP_FILE]"),
        batteryState = emptyMap(),
        adapterStates = emptyMap(),
    )
}
