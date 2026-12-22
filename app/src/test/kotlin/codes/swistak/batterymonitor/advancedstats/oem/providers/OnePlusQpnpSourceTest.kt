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
package codes.swistak.batterymonitor.advancedstats.oem.providers

import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.advancedstats.PowerSupplyReadPolicy
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadTransport
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.diagnostics.appendOemDiagnostics
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsFormat
import codes.swistak.batterymonitor.ui.diagnostics.diagnosticReport
import codes.swistak.batterymonitor.ui.diagnostics.interpretedOemDiagnosticGroups
import codes.swistak.batterymonitor.ui.diagnostics.rawOemDiagnosticGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class OnePlusQpnpSourceTest {
    private val source = OnePlusQpnpSource.LEGACY
    private val phone = OemDevice(brand = "OnePlus", device = "oneplus2")
    private val other = OemDevice(manufacturer = "ONEPLUS", device = "oneplus3")

    private val bms = "/sys/class/power_supply/bms"
    private val format = DiagnosticsFormat(1, false, Locale.US)
    private val time = BatteryMeasurementTime(1_000L)

    // OnePlus 2, LineageOS 20. Simulate independent node access to the observed uevent values.
    private val sample = mapOf(
        "capacity_raw" to "7336",
        "charge_now_raw" to "2547039",
        "charge_now_error" to "-132023",
        "voltage_ocv" to "4018378",
        "resistance" to "255859",
        "esr_count" to "31",
    )

    @Test
    fun onlyReviewedOnePlus2IdentifiersAllowFallbackWithoutDriverMetadata() {
        collect(device = OemDevice(manufacturer = "ONEPLUS", product = "OnePlus2"))
        collect(device = OemDevice(brand = "OnePlus", model = "ONE A2003"))
        collect(device = OemDevice(brand = "OnePlus", device = "oneplus2t", soc = "msm8994"), expectedBatches = 0)
        assertFalse(source.matches(OemDevice(brand = "Sony", model = "ONE A2003")))
        collect(device = OemDevice(brand = "OnePlus", hardware = "oneplus2"), expectedBatches = 0)
        assertFalse(OtherSonyToneSource.matches(phone))
        assertTrue(sample.keys.none { PowerSupplyReadPolicy.allows("bms", it, phone) })
    }

    @Test
    fun otherOnePlusModelsRequireTheExactFuelGaugeDriver() {
        val metadata = "MODALIAS=example\nDRIVER=qcom,qpnp-fg\n"
        val snapshot = collect(device = other, metadata = metadata)
        val readings = snapshot.oemReadings.filter { it.provider == source.id }
        assertEquals(sample.keys, readings.map { it.raw.path.substringAfterLast('/') }.toSet())
        val metrics = readings.flatMap { it.measurements }.associate { it.metric to it.value }
        assertEquals("73.36", metrics["gauge_raw_soc"])
        assertEquals("-132023", metrics["gauge_charge_error"])
        assertFalse("MODALIAS" in buildString { appendOemDiagnostics(listOf(snapshot), includeRaw = true) })
        collect(device = other, expectedBatches = 0)
        collect(device = other, metadata = "MODALIAS=qcom,qpnp-fg", expectedBatches = 0)
    }

    @Test
    fun compatibleMetadataWorksAcrossModelsAndPreservesReportedZeroCycles() {
        val metadata = "OF_COMPATIBLE_0=qcom,qpnp-fg\nOF_COMPATIBLE_N=1"
        for (device in listOf(other, other.copy(device = "bacon"), other.copy(device = "cheeseburger"))) {
            val gauge = collect(device = device, metadata = metadata, cycles = 0)
            assertEquals(0L, gauge.cycleCount)
            assertEquals("$bms/cycle_count", gauge.fieldSources["cycle_count"])
            assertEquals(6, gauge.oemReadings.count { it.provider == source.id })
        }
        assertEquals(0L, collect(cycles = 0).cycleCount)
        assertEquals(42L, collect(device = other, metadata = metadata, cycles = 42).cycleCount)
        assertNull(collect(device = other, cycles = 0, expectedBatches = 0).cycleCount)
        val conflict = "$metadata\nDRIVER=bq27541"
        assertNull(collect(metadata = conflict, cycles = 0, expectedBatches = 0).cycleCount)
        collect(metadata = "OF_COMPATIBLE_0=qcom,fg-gen4", expectedBatches = 0)
    }

    @Test
    fun gen3UsesItsOwnRawScaleAndCombinedResistance() {
        val fields = sample - "charge_now_error" - "esr_count" + ("capacity_raw" to "188")
        val snapshot = collect(
            values = fields,
            device = other.copy(device = "cheeseburger"),
            metadata = "DRIVER=qcom,fg-gen3",
            expectedFields = fields.keys,
        )
        val readings = snapshot.oemReadings.filter { it.provider == OnePlusQpnpSource.GEN3.id }
        assertEquals(fields, readings.associate { it.raw.path.substringAfterLast('/') to it.raw.value?.trim() })
        val metrics = readings.flatMap { it.measurements }.associateBy { it.metric }
        assertEquals("188", metrics.getValue("gauge_raw_soc").value)
        assertEquals(OemUnit.COUNT, metrics.getValue("gauge_raw_soc").unit)
        assertEquals("255859", metrics.getValue("resistance").value)
        assertEquals("2547039", metrics.getValue("gauge_coulomb_counter").value)
        assertEquals("4018378", metrics.getValue("open_circuit_voltage").value)
        assertNull(snapshot.chargeCounterUah)
        assertNull(snapshot.reportedCapacityPercent)
        assertTrue(OnePlusQpnpSource.GEN3.interpret(listOf(OemRaw("$bms/capacity_raw", "256"))).isEmpty())
    }

    @Test
    fun conflictingDriverPreventsGaugeReadsEvenOnOnePlus2() {
        for (driver in listOf("qcom,fg-gen4", "qcom,qpnp-qg", "qcom,qpnp-fg-extra", "bq28z610", "bq27541")) {
            for (device in listOf(phone, other)) {
                collect(device = device, metadata = "DRIVER=$driver", expectedBatches = 0)
            }
        }
    }

    @Test
    fun signedReadingsAndSocBoundsAreIndependentOfTheOtherDriverValues() {
        fun read(field: String, value: String) = source.interpret(listOf(OemRaw("$bms/$field", value))).singleOrNull()
        assertEquals("0.00", read("capacity_raw", "0")?.value)
        assertEquals("100.00", read("capacity_raw", "10000")?.value)
        assertNull(read("capacity_raw", "-1"))
        assertNull(read("capacity_raw", "10001"))
        assertEquals("-7", read("charge_now_raw", "-7")?.value)
        assertEquals("5", read("charge_now_error", "+5")?.value)
        assertEquals("0", read("charge_now_error", "0")?.value)
        assertNull(read("charge_now_error", "2147483648"))
        assertNull(read("charge_now_raw", Int.MIN_VALUE.toString()))
        assertNull(read("resistance_id", "255859"))
        assertNull(read("resistance", "0"))
        assertNull(read("voltage_ocv", "-1"))
        assertNull(read("esr_count", "-1"))
        assertTrue(source.interpret(listOf(OemRaw("$bms/capacity_raw", "100", OemAvailability.STALE))).isEmpty())
    }

    @Test
    fun legacyStartupValuesStayRawAfterAGoodSampleAndRecoverOnTheNextRead() {
        val previous = collect()
        val startup = collect(sample.mapValues { "-22" }, now = BatteryMeasurementTime(2_000L))
            .retainFailedReadingsFrom(previous)
        val readings = startup.oemReadings.filter { it.provider == source.id }
        assertEquals(sample.size, readings.size)
        assertTrue(readings.all { it.latestAvailability == OemAvailability.NOT_READY })
        assertTrue(readings.all { it.measurements.isEmpty() && !it.retained })
        assertTrue(interpretedOemDiagnosticGroups(listOf(startup), format).isEmpty())
        val raw = rawOemDiagnosticGroups(listOf(startup)).single().rows
        assertEquals(sample.size, raw.size)
        assertTrue(raw.all { it.rawValue == "-22\n" && it.observedAtMillis == 2_000L })
        val report = buildString { appendOemDiagnostics(listOf(startup), includeRaw = true) }
        assertTrue("$bms/charge_now_error: not_ready" in report && "-22" in report)
        assertFalse("gauge_charge_error:" in report)

        val recovered = collect(now = BatteryMeasurementTime(3_000L)).retainFailedReadingsFrom(startup)
        val current = recovered.oemReadings.filter { it.provider == source.id }
        assertTrue(current.all { it.latestAvailability == OemAvailability.SUCCESS && !it.retained })
        assertEquals(sample.size, current.flatMap { it.measurements }.size)
    }

    @Test
    fun partiallyInitializedGaugeOnlySuppressesCorroboratedSentinels() {
        val snapshot = collect(
            values = mapOf(
                "capacity_raw" to "-22",
                "charge_now_error" to "-22",
                "charge_now_raw" to "-280",
                "esr_count" to "0",
            ),
            failures = mapOf("voltage_ocv" to "MISSING", "resistance" to "INACCESSIBLE"),
        )
        val rows = snapshot.oemReadings.filter { it.provider == source.id }
            .associateBy { it.raw.path.substringAfterLast('/') }
        assertEquals(OemAvailability.NOT_READY, rows.getValue("capacity_raw").latestAvailability)
        assertEquals(OemAvailability.NOT_READY, rows.getValue("charge_now_error").latestAvailability)
        assertEquals(OemAvailability.MISSING, rows.getValue("voltage_ocv").latestAvailability)
        assertEquals(OemAvailability.INACCESSIBLE, rows.getValue("resistance").latestAvailability)
        assertEquals(
            mapOf("gauge_coulomb_counter" to "-280", "esr_count" to "0"),
            rows.values.flatMap { it.measurements }.associate { it.metric to it.value },
        )
    }

    @Test
    fun signedChargesAloneCannotEstablishAnUninitializedGauge() {
        val signed = mapOf("charge_now_raw" to "-22", "charge_now_error" to "-22")
        for (values in listOf(signed, sample + signed, sample + ("charge_now_error" to "-22"))) {
            val readings = collect(values).oemReadings.filter { it.provider == source.id }
            for (name in signed.keys) {
                val reading = readings.single { it.raw.path == "$bms/$name" }
                assertEquals(OemAvailability.SUCCESS, reading.latestAvailability)
                assertEquals(values.getValue(name), reading.measurements.single().value)
            }
        }

        val fields = (sample - "charge_now_error" - "esr_count").mapValues { "-22" }
        val gen3 = collect(values = fields, metadata = "DRIVER=qcom,fg-gen3", expectedFields = fields.keys)
        val counter = gen3.oemReadings.single { it.raw.path == "$bms/charge_now_raw" }
        assertEquals("-22", counter.measurements.single().value)
    }

    @Test
    fun collectorAndReportsKeepDriverValuesSeparateFromChargeAndCycles() {
        val snapshot = collect()
        val readings = snapshot.oemReadings.filter { it.provider == source.id }
        assertEquals(sample, readings.associate { it.raw.path.substringAfterLast('/') to it.raw.value?.trim() })
        val metrics = readings.map { it.measurements.single() }
        assertTrue(metrics.all { it.batteryStatistic == null })
        assertEquals(
            mapOf(
                "gauge_raw_soc" to ("73.36" to OemUnit.PERCENT),
                "gauge_coulomb_counter" to ("2547039" to OemUnit.UAh),
                "gauge_charge_error" to ("-132023" to OemUnit.UAh),
                "open_circuit_voltage" to ("4018378" to OemUnit.UV),
                "battery_esr" to ("255859" to OemUnit.MICRO_OHM),
                "esr_count" to ("31" to OemUnit.COUNT),
            ),
            metrics.associate { it.metric to (it.value to it.unit) },
        )
        assertNull(snapshot.chargeCounterUah)
        assertNull(snapshot.fullChargeUah)
        assertNull(snapshot.cycleCount)
        assertNull(snapshot.reportedCapacityPercent)
        val groups = interpretedOemDiagnosticGroups(listOf(snapshot), format)
        val rows = groups.single().rows.associateBy { it.source }
        assertEquals("73.36%", rows.getValue("$bms/capacity_raw").value)
        assertEquals("2,547,039\u00A0µAh", rows.getValue("$bms/charge_now_raw").value)
        assertEquals("-132,023\u00A0µAh", rows.getValue("$bms/charge_now_error").value)
        assertEquals("4,018,378\u00A0µV", rows.getValue("$bms/voltage_ocv").value)
        assertEquals("255,859\u00A0µΩ", rows.getValue("$bms/resistance").value)
        assertEquals("-132023", rows.getValue("$bms/charge_now_error").oem?.normalizedValue)
        val summary = diagnosticReport(groups, Int::toString, includeRaw = false, locale = Locale.US)
        assertTrue("unit=µAh" in summary && "normalized=-132023" in summary)
        assertFalse("raw=7336" in summary)
        val raw = buildString { appendOemDiagnostics(listOf(snapshot), includeRaw = true, includeInterpreted = false) }
        assertTrue("$bms/capacity_raw" in raw && "7336" in raw)
        assertTrue("$bms/charge_now_error" in raw && "-132023" in raw)
        assertFalse("2415016" in raw || "2415016" in summary)
    }

    @Test
    fun unavailableAndMalformedFilesDoNotSuppressValidReadingsOrTurnIntoZeros() {
        val unavailable = source.collect(OemReadTransport(null, phone, { time }))
        assertTrue(unavailable.all { it.availability == OemAvailability.UNSUPPORTED })
        val snapshot = collect(
            values = mapOf("capacity_raw" to "10001", "charge_now_raw" to "bad", "esr_count" to "0"),
            failures = mapOf("resistance" to "INACCESSIBLE", "voltage_ocv" to "MISSING"),
        )
        val byField = snapshot.oemReadings.filter { it.provider == source.id }
            .associateBy { it.raw.path.substringAfterLast('/') }
        assertEquals(OemAvailability.MALFORMED, byField.getValue("capacity_raw").latestAvailability)
        assertEquals(OemAvailability.MALFORMED, byField.getValue("charge_now_raw").latestAvailability)
        assertEquals(OemAvailability.INACCESSIBLE, byField.getValue("resistance").latestAvailability)
        assertEquals(OemAvailability.MISSING, byField.getValue("voltage_ocv").latestAvailability)
        val metric = byField.values.flatMap { it.measurements }.single()
        assertEquals("esr_count", metric.metric)
        assertEquals("0", metric.value)
        val raw = rawOemDiagnosticGroups(listOf(snapshot)).single().rows.associateBy { it.source }
        assertEquals("bad\n", raw.getValue("$bms/charge_now_raw").rawValue)
        assertEquals("10001\n", raw.getValue("$bms/capacity_raw").rawValue)
        assertFalse("$bms/resistance" in raw || "$bms/voltage_ocv" in raw)
    }

    @Test
    fun failedRecheckKeepsOriginalTimeAndFlagsRetainedSamples() {
        val previous = collect()
        val retry = collect(values = emptyMap(), now = BatteryMeasurementTime(2_000L))
            .retainFailedReadingsFrom(previous)
        val row = interpretedOemDiagnosticGroups(listOf(retry), format).single()
            .rows.single { it.source == "$bms/charge_now_error" }
        assertTrue(row.retained && row.checkFailed)
        assertEquals(time.wallMillis, row.observedAtMillis)
        assertEquals(2_000L, row.checkedAtMillis)
        assertEquals("-132023\n", row.rawValue)
        assertNull(retry.chargeCounterUah)
    }

    private fun collect(
        values: Map<String, String> = sample,
        failures: Map<String, String> = emptyMap(),
        now: BatteryMeasurementTime = time,
        device: OemDevice = phone,
        metadata: String? = null,
        expectedBatches: Int = 1,
        expectedFields: Set<String> = sample.keys,
        cycles: Int? = null,
    ): AdvancedBatterySnapshot {
        var batches = 0
        var probes = 0
        val fake = object : CommandExecutor {
            override fun run(command: String): String? {
                assertFalse("$bms/uevent" in command)
                if (device == phone || expectedBatches > 0) {
                    assertFalse("battery_sn" in command || "batt_ic_sn" in command)
                }
                if (!command.startsWith("for node in '$bms/")) return when (command) {
                    "ls /sys/class/power_supply 2>/dev/null" -> "bms"
                    "ls $bms 2>/dev/null" -> cycles?.let { "cycle_count" }
                    "head -c 1025 $bms/cycle_count 2>/dev/null" -> cycles?.toString()
                    else -> null
                }
                val fields = command.substringBefore("; do").removePrefix("for node in ")
                    .split(' ').map { it.removeSurrounding("'").removePrefix("$bms/") }
                val driverProbe = fields == listOf("device/uevent")
                if (driverProbe) {
                    probes++
                } else {
                    batches++
                    assertEquals(expectedFields.sorted(), fields.sorted())
                }
                return fields.joinToString("") { name ->
                    val status = if (driverProbe) {
                        metadata?.let { "SUCCESS\n$it" } ?: "INACCESSIBLE"
                    } else {
                        values[name]?.let { "SUCCESS\n$it\n" } ?: failures[name] ?: "FAILED"
                    }
                    listOf("", "__BATTERY_MONITOR_OEM_FILE__$bms/$name", status, "").joinToString("\n")
                }
            }
        }
        return AdvancedBatteryStatsCollector.collect(
            fake,
            AdvancedBatterySnapshot.ACCESS_ROOT,
            0,
            null,
            false,
            now = { now },
            device = device,
        ).also {
            assertEquals(1, probes)
            assertEquals(expectedBatches, batches)
        }
    }
}
