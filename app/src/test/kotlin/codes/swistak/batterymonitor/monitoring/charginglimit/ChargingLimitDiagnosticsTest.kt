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
                signalSnapshot(ChargingDiagnosticCondition.Adaptive, "85", "1", "1", "2550402"),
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
