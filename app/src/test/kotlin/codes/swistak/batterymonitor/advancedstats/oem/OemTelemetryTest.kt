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
package codes.swistak.batterymonitor.advancedstats.oem

import android.app.Application
import android.os.Parcel
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.advancedstats.PowerSupplyReadPolicy
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherFairphone5Source
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.diagnostics.appendOemDiagnostics
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.ui.diagnostics.rawOemDiagnosticGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class OemTelemetryTest {
    private val measured = BatteryMeasurementTime(1_000_000, 10_000)
    private val attempted = BatteryMeasurementTime(1_002_000, 12_000)
    private val path = "/sys/class/power_supply/battery/safe_field"
    private val reading = OemReading(
        "provider",
        "schema",
        OemRaw(path, "4200", time = measured),
        listOf(
            OemMeasurement(
                "full_charge",
                path,
                "4200",
                OemUnit.MAh,
                batteryStatistic = OemBatteryStatistic.FULL_CHARGE,
            ),
        ),
        "root",
        0,
        measured,
    )

    @Test
    fun `OEM-only snapshot survives transport with original value and the latest failed attempt`() {
        val previous = AdvancedBatterySnapshot().apply {
            oemReadings = listOf(
                reading.copy(
                    raw = reading.raw.copy(
                        sourceTimestampMillis = 100L,
                        sourceClock = OemClock.BOOT,
                        sensitivity = OemSensitivity.IDENTIFIER,
                    ),
                ),
            )
        }
        assertTrue(previous.hasStats())
        previous.fullChargeUah = 4_200_000L
        previous.fieldSources["charge_full"] = path
        previous.sourceReadTimes[path] = measured
        val failure = reading.copy(
            raw = OemRaw(path, time = attempted),
            measurements = emptyList(),
            attempt = attempted,
            latestAvailability = OemAvailability.FAILED,
        )
        val current = AdvancedBatterySnapshot().apply {
            oemReadings =
                listOf(failure, failure.copy(provider = "second"), failure.copy(uid = 2000))
        }.retainFailedReadingsFrom(previous)
        assertTrue(current.hasStats())
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(current.toBundle())
            parcel.setDataPosition(0)
            val restored = AdvancedBatterySnapshot.fromBundle(requireNotNull(parcel.readBundle()))
            assertEquals(current.oemReadings, restored.oemReadings)
            assertEquals(listOf(true, false, false), restored.oemReadings.map { it.retained })
            assertEquals(measured, restored.oemReadings.first().raw.time)
            assertEquals(attempted, restored.oemReadings.first().attempt)
            assertEquals(OemAvailability.FAILED, restored.oemReadings.first().latestAvailability)
            assertEquals(OemClock.BOOT, restored.oemReadings.first().raw.sourceClock)
            assertEquals(4_200_000L, restored.fullChargeUah)
            assertTrue(restored.checks.getValue("charge_full").retained)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun `only fresh compatible whole battery statistical fallbacks fill absent fields`() {
        val estimate = reading.measurements.single().copy(value = "6000", kind = OemKind.ESTIMATE)
        val cell = estimate.copy(kind = OemKind.MEASUREMENT, scope = OemScope.CELL)
        val snapshot = AdvancedBatterySnapshot().apply {
            oemReadings = listOf(
                reading.copy(measurements = listOf(estimate, cell)),
                reading.copy(raw = reading.raw.copy(sourceTimestampMillis = 44)),
                reading.copy(retained = true),
            )
        }
        OemTelemetry.fillBatteryStatistics(snapshot)
        assertNull(snapshot.fullChargeUah)
        snapshot.oemReadings += reading
        OemTelemetry.fillBatteryStatistics(snapshot)
        assertEquals(4_200_000L, snapshot.fullChargeUah)
        assertEquals(path, snapshot.fieldSources["charge_full"])
        assertEquals(measured, snapshot.sourceReadTimes[path])
        snapshot.fullChargeUah = 4_100_000L
        OemTelemetry.fillBatteryStatistics(snapshot)
        assertEquals(4_100_000L, snapshot.fullChargeUah)
    }

        @Test
    fun contradictoryZeroFromKnownChargeNowDriverOnlyAffectsItsOwnEstimate() {
        val supply = "qcom-battmgr-bat"
        val root = "/sys/class/power_supply/$supply"
        val access = OemReadTransport(
            object : CommandExecutor {
                override fun run(command: String) = buildString {
                    for ((key, value) in mapOf("charge_now" to 0, "charge_counter" to 2415000)) {
                        appendLine()
                        appendLine("__BATTERY_MONITOR_OEM_FILE__$root/$key")
                        appendLine("SUCCESS")
                        appendLine(value)
                    }
                }
            },
            OemDevice(brand = "Fairphone", model = "FP5"),
            { measured },
        )
        for (level in listOf("74", "0")) {
            val snapshot = AdvancedBatterySnapshot().apply {
                sysfsLabels += "$supply/capacity"
                sysfsValues += level
            }
            OemTelemetry.collect(snapshot, access, listOf(OtherFairphone5Source))
            val restored = AdvancedBatterySnapshot.fromBundle(snapshot.toBundle())
            val public = buildString { appendOemDiagnostics(listOf(restored), includeRaw = false) }
            assertTrue("charge_remaining: 2415000" in public)
            assertEquals(level == "0", "charge_remaining: 0" in public)
            val row = rawOemDiagnosticGroups(listOf(restored)).flatMap { it.rows }
                .single { it.source.endsWith("/charge_now") }
            assertEquals("0", row.rawValue)
            assertEquals(level == "74", row.validationMessage != 0)
        }
    }

    @Test
    fun capacityFallbackSkipsUnknownAndOutOfRangeUnitsBeforeConverting() {
        fun candidate(unit: OemUnit, value: Long) = reading.copy(
            measurements = listOf(reading.measurements.single().copy(unit = unit, value = value.toString())),
        )
        val snapshot = AdvancedBatterySnapshot().apply {
            oemReadings = listOf(
                candidate(OemUnit.UNKNOWN, 3766),
                candidate(OemUnit.MWATT_HOURS, 3766),
                candidate(OemUnit.MAh, Long.MAX_VALUE),
                candidate(OemUnit.UAh, Long.MAX_VALUE),
            )
        }
        OemTelemetry.fillBatteryStatistics(snapshot)
        assertNull(snapshot.reportedFullChargeUah)
        snapshot.oemReadings += candidate(OemUnit.MAh, 3766)
        OemTelemetry.fillBatteryStatistics(snapshot)
        assertEquals(3_766_000L, snapshot.fullChargeUah)
    }

    @Test
    fun `bounded transport skips excluded and traversal paths and distinguishes reported outcomes`() {
        val forbidden = listOf(
            "/sys/class/power_supply/battery/uevent",
            "/sys/class/power_supply/battery/cisd_data_d_json",
            "/sys/class/power_supply/battery/batt_safety",
            "/sys/class/../proc/sysrq-trigger",
            "/proc/swpm/swpm_sp_ddr_idx",
            "/sys/class/iio:device0/reset",
        )
        val positive = listOf(path, "$path-absent", "$path-denied", "$path-overflow")
        val transport = OemReadTransport(
            object : CommandExecutor {
                override fun run(command: String): String {
                    assertTrue(command.contains("head -c 8193"))
                    assertTrue(positive.all { "'$it'" in command })
                    assertTrue(forbidden.none { it in command })
                    return "\n__BATTERY_MONITOR_OEM_FILE__$path\nSUCCESS\n0, -89\nsecond line\n\n__BATTERY_MONITOR_OEM_FILE__$path-absent\nMISSING\n\n__BATTERY_MONITOR_OEM_FILE__$path-denied\nINACCESSIBLE\n" +
                        "\n__BATTERY_MONITOR_OEM_FILE__$path-overflow\nSUCCESS\n${
                            "1".repeat(
                                8193,
                            )
                        }\n"
                }
            },
            OemDevice(),
            { measured },
        )
        val raw = transport.files(forbidden + positive, multiline = true)
        assertTrue(raw.take(forbidden.size).all { it.availability == OemAvailability.EXCLUDED })
        assertEquals("0, -89\nsecond line", raw[forbidden.size].value)
        assertEquals(
            listOf(
                OemAvailability.MISSING,
                OemAvailability.INACCESSIBLE,
                OemAvailability.TRUNCATED,
            ),
            raw.takeLast(3).map { it.availability },
        )
        assertEquals(8192, raw.last().value?.length)
    }

    @Test
    fun `revoked executor cannot deliver a successful read or later launch a log command`() {
        var revoked = false
        var commands = 0
        val transport = OemReadTransport(
            object : CommandExecutor {
                override val isValid: Boolean get() = !revoked
                override fun run(command: String): String {
                    commands++
                    revoked = true
                    return "\n__BATTERY_MONITOR_OEM_FILE__$path\nSUCCESS\n0\n"
                }
            },
            OemDevice(),
            { measured },
            allowLogs = true,
        )
        val raw = transport.files(listOf(path)).single()
        assertEquals(OemAvailability.FAILED, raw.availability)
        assertEquals(
            OemAvailability.FAILED,
            transport.log(listOf("DeviceStatisticsService")).availability,
        )
        assertEquals(1, commands)
    }

    @Test
    fun `known property aliases and side effects stay out of generic reads`() {
        assertFalse(PowerSupplyReadPolicy.allows("bms", "capacity", OemDevice(brand = "Redmi")))
        assertFalse(
            PowerSupplyReadPolicy.allows(
                "battery",
                "charge_full",
                OemDevice(brand = "Huawei", soc = "kirin980"),
            ),
        )
        assertFalse(PowerSupplyReadPolicy.allows("maxfg", "status", OemDevice(brand = "Google")))
        assertFalse(PowerSupplyReadPolicy.allows("max77705-fuelgauge", "voltage_now", OemDevice()))
        assertFalse(
            PowerSupplyReadPolicy.allows(
                "battery",
                "current_avg",
                OemDevice(brand = "Samsung"),
            ),
        )
        assertTrue(
            PowerSupplyReadPolicy.allows(
                "battery",
                "current_avg",
                OemDevice(brand = "Samsung", device = "gta8wifi"),
            ),
        )
        assertFalse(
            PowerSupplyReadPolicy.allows(
                "mtk-gauge",
                "energy_now",
                OemDevice(brand = "CMF"),
            ),
        )
        assertTrue(PowerSupplyReadPolicy.allows("battery", "status", OemDevice(brand = "Google")))
    }

    @Test
    fun `registered framework provider uses the existing capture and report preserves pack provenance`() {
        var dumps = 0
        val snapshot = AdvancedBatteryStatsCollector.collect(
            object : CommandExecutor {
                override fun run(command: String): String? {
                    if (command != "dumpsys battery") return null
                    dumps++
                    return "Current Battery Service state:\n  mSavedBatteryAsoc: [95, 98]\n"
                }
            },
            "root",
            0,
            null,
            false,
            now = { measured },
            device = OemDevice(brand = "Samsung"),
        )
        val reading =
            snapshot.oemReadings.single { it.raw.path == "dumpsys battery / mSavedBatteryAsoc" }
        assertEquals(listOf("0", "1"), reading.measurements.map { it.channel })
        assertEquals(measured, reading.raw.time)
        val report = buildString { appendOemDiagnostics(listOf(snapshot), includeRaw = false) }
        assertTrue("samsung_saved_asoc [0]: 95" in report)
        assertTrue("uid=0" in report)
        assertFalse("[95, 98]" in report)
        assertEquals(1, dumps)
        assertNull(snapshot.stateOfHealthPercent)
    }
}
