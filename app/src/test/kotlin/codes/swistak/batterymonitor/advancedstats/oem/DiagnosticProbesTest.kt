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

import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.advancedstats.PowerSupplyReadPolicy
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiLegacyGaugeSource
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.diagnostics.appendOemDiagnostics
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsFormat
import codes.swistak.batterymonitor.ui.diagnostics.deviceDiagnosticGroups
import codes.swistak.batterymonitor.ui.diagnostics.gaugeSeconds
import codes.swistak.batterymonitor.ui.diagnostics.interpretedOemDiagnosticGroups
import codes.swistak.batterymonitor.ui.diagnostics.rawOemDiagnosticGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DiagnosticProbesTest {
    private val now = BatteryMeasurementTime(1000L, 500L)
    private val summary = """
        Estimated battery capacity: 5020 mAh
        Last learned battery capacity: 4182 mAh
        Min learned battery capacity: 3900 mAh
        Max learned battery capacity: 4500 mAh
        __SUMMARY_END__
    """.trimIndent()

    @Test
    fun `a failed refresh retains the earlier service value with separate attempt time`() {
        fun read(output: String?, time: BatteryMeasurementTime): AdvancedBatterySnapshot {
            val transport = OemReadTransport(
                Executor { output },
                OemDevice(),
                { time },
                probes = setOf(DiagnosticProbe.ANDROID),
            )
            val snapshot = AdvancedBatterySnapshot().apply {
                accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
                remoteUid = 0
            }
            OemTelemetry.collect(snapshot, transport, listOf(ServiceDiagnosticsSource))
            return snapshot
        }
        val original = read(summary, now)
        val later = BatteryMeasurementTime(3000, 2500)
        val updated = read(null, later).retainFailedReadingsFrom(original)
        val learned = updated.oemReadings.single { it.raw.path.endsWith("Last learned battery capacity") }
        assertTrue(learned.retained)
        assertEquals(now, learned.raw.time)
        assertEquals(later, learned.attempt)
        assertEquals(OemAvailability.FAILED, learned.latestAvailability)
        val report = buildString { appendOemDiagnostics(listOf(updated), includeRaw = true) }
        assertTrue("retained from earlier read" in report)
        assertNull(updated.fullChargeUah)
    }

    private class Executor(val respond: (String) -> String?) : CommandExecutor {
        val commands = mutableListOf<String>()
        override var isValid = true
        override fun run(command: String): String? {
            commands += command
            return respond(command)
        }
    }

    @Test
    fun `capacity summary accepts complete known units only and drops app usage`() {
        val source = DiagnosticProbe.ANDROID
        val rows = source.parse("private.package: 44\nmLearnedCap: 1234\n$summary")
        val results = ServiceDiagnosticsSource.interpret(rows)
        assertEquals(4, results.size)
        assertTrue(results.all { it.kind == OemKind.ESTIMATE && it.unit == OemUnit.MAh && it.batteryStatistic == null })
        assertEquals("4182", results.single { it.metric == "android_learned" }.value)
        assertFalse(rows.toString().contains("private"))
        for (invalid in listOf("0 mAh", "5020 µWh", "5000000 µAh", "-1 mAh", "9223372036854775808 mAh")) {
            val row = source.parse("Learned battery capacity: $invalid\n__SUMMARY_END__").single()
            assertEquals(OemAvailability.MALFORMED, row.availability)
        }
        assertEquals(OemAvailability.TRUNCATED, source.parse(summary.dropLast(2)).single().availability)
        assertEquals(OemAvailability.TRUNCATED, source.parse("x".repeat(4097)).single().availability)
        assertEquals(OemAvailability.INACCESSIBLE, source.parse("Permission Denial").single().availability)
    }

    @Test
    fun `MIUI filters exact counters and rejects partial conflicts and denied results`() {
        val source = DiagnosticProbe.MIUI
        assertEquals(OemAvailability.TRUNCATED, source.commandRows("cycle_count: 7").single().availability)
        val rows = source.parse(
            """
                app_cycle_count: 77
                cycle_count=0
                mf_02: 331
                private=42
            """.trimIndent(),
        )
        assertEquals(2, rows.size)
        assertEquals("0", ServiceDiagnosticsSource.interpret(rows).single().value)
        for (text in listOf(
            "cycle: 1\ncycle_count=2",
            "cycle: 3\ncycle_count=x",
            "cycle: -1",
            "cycle: 12345x",
            "cycle: 2147483648",
            "cycle_count: 3\ncycle_count: 4",
        )) {
            assertTrue(source.parse(text).all { it.availability == OemAvailability.MALFORMED })
        }
        assertEquals(OemAvailability.FAILED, source.parse("cycle=1\nerror reading").single().availability)
        assertEquals(OemAvailability.UNSUPPORTED, source.parse("Can't find service").single().availability)
        assertEquals(OemAvailability.TRUNCATED, source.parse("1".repeat(16385)).single().availability)
        val properties = DiagnosticProbe.PROPERTIES.parse(
            """
                ro.battery.capacity=0
                ro.battery.capacity.other=3
                charge_full_design=9900
                vendor.battery.charge_now=-1
            """.trimIndent(),
        )
        assertEquals(listOf("0", "-1"), properties.map { it.value })
        assertTrue(ServiceDiagnosticsSource.interpret(properties).isEmpty())
    }

    @Test
    fun `Oplus gesture setting is raw diagnostic context`() {
        val executor = Executor { command -> "1".takeIf { command == DiagnosticProbe.GESTURES.command } }
        val access = OemReadTransport(
            executor,
            OemDevice(brand = "OnePlus"),
            { now },
            probes = setOf(DiagnosticProbe.GESTURES),
        )
        val local = AdvancedBatterySnapshot().apply { accessMethod = "App UID" }

        OemTelemetry.collect(local, access, providers = listOf(ServiceDiagnosticsSource))

        assertEquals(listOf(DiagnosticProbe.GESTURES.command), executor.commands)
        val reading = local.oemReadings.single()
        assertEquals("1", reading.raw.value)
        assertTrue(reading.measurements.isEmpty())
        val public = buildString { appendOemDiagnostics(listOf(local), includeRaw = false) }
        assertFalse("Raw (" in public)
    }

    @Test
    fun `manual shell collection retains backend times and units through bundle UI and export`() {
        for ((method, uid) in listOf(
            AdvancedBatterySnapshot.ACCESS_ROOT to 0,
            AdvancedBatterySnapshot.ACCESS_SHIZUKU to 2000,
        )) {
            val executor = Executor { command ->
                when (command) {
                    DiagnosticProbe.ANDROID.command -> summary
                    DiagnosticProbe.MIUI.command -> "cycle_count: 7\nuser_private: 123\n__MIUI_END__"
                    DiagnosticProbe.PROPERTIES.command -> "ro.battery.capacity=5020"
                    else -> null
                }
            }
            val snapshot = AdvancedBatteryStatsCollector.collect(
                executor,
                method,
                uid,
                null,
                false,
                now = { now },
                device = OemDevice(brand = "Redmi"),
                explicitRefresh = true,
            )
            assertEquals(1, executor.commands.count { it == DiagnosticProbe.MIUI.command })
            assertEquals(1, executor.commands.count { it == DiagnosticProbe.ANDROID.command })
            assertFalse(executor.commands.any { it == DiagnosticProbe.GESTURES.command })
            assertNull(snapshot.designChargeUah)
            assertNull(snapshot.fullChargeUah)
            assertNull(snapshot.cycleCount)
            val restored = AdvancedBatterySnapshot.fromBundle(snapshot.toBundle())
            val readings = restored.oemReadings.filter { it.provider == ServiceDiagnosticsSource.id }
            assertEquals(6, readings.size)
            assertTrue(readings.all { it.attempt == now && it.backend == method && it.uid == uid })
            val rows = interpretedOemDiagnosticGroups(listOf(restored), DiagnosticsFormat(1, false, Locale.US))
                .flatMap { it.rows }
            val learned = rows.single { it.source.endsWith("Last learned battery capacity") }
            assertEquals("4182 mAh", learned.rawValue)
            assertEquals("4182", learned.oem?.normalizedValue)
            assertEquals(now.wallMillis, learned.observedAtMillis)
            val raw = rawOemDiagnosticGroups(listOf(restored)).flatMap { it.rows }
            assertTrue(raw.any { it.source.endsWith("ro.battery.capacity") && it.rawValue == "5020" })
            val report = buildString { appendOemDiagnostics(listOf(restored), includeRaw = true) }
            assertTrue("android_min: 3900 mAh" in report)
            assertFalse("user_private" in report)
        }
    }

    @Test
    fun `monitoring and passive diagnostics avoid supplemental commands and revocation discards data`() {
        val executor = Executor { null }
        AdvancedBatteryStatsCollector.collectMonitoring(executor, now = { now })
        AdvancedBatteryStatsCollector.collect(
            executor,
            AdvancedBatterySnapshot.ACCESS_ROOT,
            0,
            null,
            false,
            now = { now },
            device = OemDevice(brand = "POCO"),
        )
        assertFalse(
            executor.commands.any { command ->
                DiagnosticProbe.entries.any { it.command == command } || "/sys/class/wakeup" in command
            },
        )
        lateinit var revoked: Executor
        revoked = Executor {
            revoked.isValid = false
            summary
        }
        val access =
            OemReadTransport(revoked, OemDevice(brand = "POCO"), { now }, probes = DiagnosticProbe.entries.toSet())
        assertTrue(ServiceDiagnosticsSource.collect(access).isEmpty())
        assertEquals(1, revoked.commands.size)
    }

    @Test
    fun `Samsung dates validate independently and preserve all packs in a single dump`() {
        val executor = Executor { command ->
            if (command == "dumpsys battery") {
                """
                Current Battery Service state:
                LLB MAN: 20240229
                LLB CAL: 20230229
                mSavedBatteryAsoc: [95, 98]
                """.trimIndent()
            } else null
        }
        val snapshot = AdvancedBatteryStatsCollector.collect(
            executor,
            "App UID",
            10999,
            null,
            false,
            now = { now },
            device = OemDevice(brand = "Samsung"),
        )
        val rows = snapshot.oemReadings
        val man = rows.single { it.raw.path.endsWith("LLB MAN") }
        val cal = rows.single { it.raw.path.endsWith("LLB CAL") }
        assertEquals("2024-02-29", man.measurements.single().value)
        assertEquals(OemAvailability.MALFORMED, cal.latestAvailability)
        assertEquals("20230229", cal.raw.value)
        assertTrue(cal.measurements.isEmpty())
        assertEquals(
            listOf("0", "1"),
            rows.single {
                it.raw.path.endsWith("mSavedBatteryAsoc")
            }.measurements.map { it.channel },
        )
        assertEquals(1, executor.commands.count { it == "dumpsys battery" })
    }

    @Test
    fun `only reviewed getters run and time estimates stay separate from the predictor`() {
        val pixel = OemDevice(brand = "Google", device = "raven")
        assertTrue(PowerSupplyReadPolicy.allows("battery", "charge_type", pixel))
        assertFalse(PowerSupplyReadPolicy.allows("battery", "charge_type", OemDevice(brand = "Samsung")))
        assertFalse(PowerSupplyReadPolicy.allows("max77705-fuelgauge", "time_to_empty_now", pixel))
        assertTrue(PowerSupplyReadPolicy.allows("max170xx_battery", "time_to_empty_now", OemDevice()))
        assertFalse(PowerSupplyReadPolicy.allows("usb", "time_to_empty_now", pixel))
        assertFalse(PowerSupplyReadPolicy.allows("battery", "power_now", pixel))
        for (text in listOf(
            "0",
            "-1",
            "65535",
            "2147483647",
            Long.MAX_VALUE.toString(),
            "5s",
        )) {
            assertNull(gaugeSeconds(text))
        }
        val snapshot = AdvancedBatterySnapshot().apply {
            sysfsLabels.addAll(
                listOf("max170xx_battery/type", "max170xx_battery/time_to_empty_now", "battery/charge_type"),
            )
            sysfsValues.addAll(listOf("Battery", " 3601\n", "Fast"))
        }
        val time = deviceDiagnosticGroups(listOf(snapshot), false).flatMap { it.rows }.single()
        assertEquals("s", time.unit)
        assertEquals("3601", time.value)
        val charging = deviceDiagnosticGroups(listOf(snapshot), true).flatMap { it.rows }
        assertTrue(charging.any { it.valueLabel != 0 && it.rawKey.endsWith("charge_type") })
        assertNull(snapshot.chargeTimeRemainingMs)
    }

    @Test
    fun `QG discharge capability is an estimate and never a current measurement`() {
        val base = "/sys/class/power_supply/bms"
        val rows = listOf(
            OemRaw("$base/device/uevent", "DRIVER=qcom,qpnp-qg"),
            OemRaw("$base/soc_reporting_ready", "1"),
            OemRaw("$base/power_now", "15000000"),
        )
        val power = XiaomiLegacyGaugeSource.interpret(rows).single()
        assertEquals(OemKind.ESTIMATE, power.kind)
        assertEquals(OemUnit.MICROWATTS, power.unit)
        assertNull(power.batteryStatistic)
        assertTrue(XiaomiLegacyGaugeSource.interpret(rows.drop(1)).isEmpty())
        assertTrue(XiaomiLegacyGaugeSource.interpret(rows.dropLast(1) + OemRaw("$base/power_now", "-22")).isEmpty())
    }
}
