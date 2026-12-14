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
package codes.swistak.batterymonitor.advancedstats

import android.app.Application
import android.os.BatteryManager
import codes.swistak.batterymonitor.common.CommandExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AdbBatteryCollectorTest {
    @Test
    fun `only explicit DUMP refresh reads the filtered capacity summary and revocation invalidates it`() {
        val app = RuntimeEnvironment.getApplication()
        val dump = AdbBatteryPermission.DUMP
        shadowOf(app).grantPermissions(dump.permissionName)
        var calls = 0
        var revoke = false
        val executor = object : CommandExecutor {
            override fun run(command: String): String = when {
                command == "dumpsys battery" -> "Current Battery Service state:\n  temperature: 235"

                command == "dumpsys thermalservice" -> "HAL Ready: false"

                "batterystats --charged" in command -> {
                    calls++
                    if (revoke) shadowOf(app).denyPermissions(dump.permissionName)
                    "Last learned battery capacity: 4401 mAh\n__SUMMARY_END__"
                }

                else -> error("Unexpected DUMP-only command")
            }
        }
        fun collect(mode: AdvancedBatteryStatsCollector.AdbMode) = AdvancedBatteryStatsCollector.collectAdb(
            app,
            setOf(dump),
            executor,
            mode = mode,
        )
        assertTrue(collect(AdvancedBatteryStatsCollector.AdbMode.MONITORING).oemReadings.isEmpty())
        collect(AdvancedBatteryStatsCollector.AdbMode.DIAGNOSTICS)
        assertEquals(0, calls)
        val refresh = AdvancedBatteryStatsCollector.AdbMode.MANUAL_REFRESH
        val reading = collect(refresh).oemReadings.single { it.raw.path.endsWith("Last learned battery capacity") }
        assertEquals(AdvancedBatterySnapshot.ACCESS_ADB, reading.backend)
        assertEquals("4401", reading.measurements.single().value)
        revoke = true
        assertTrue(collect(refresh).oemReadings.none { it.measurements.any { m -> m.metric == "android_learned" } })
        assertEquals(2, calls)
    }

    @Test
    fun `independent grants expose only protected properties or the service report, and revocation removes their readings`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = shadowOf(app.getSystemService(BatteryManager::class.java))
        manager.setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, 400_000)
        manager.setLongProperty(7, 1_700_000_000L)
        manager.setIntProperty(9, 2)
        val commands = mutableListOf<String>()
        val executor = object : CommandExecutor {
            override fun run(command: String): String {
                commands += command
                if (command == "dumpsys thermalservice") return "HAL Ready: false"
                check(command == "dumpsys battery")
                return "Current Battery Service state:\n  Charge counter: 825000\n  level: 55\n  scale: 100"
            }
        }
        val shadow = shadowOf(app)
        val stats = AdbBatteryPermission.BATTERY_STATS
        val dump = AdbBatteryPermission.DUMP
        fun collect() = AdvancedBatteryStatsCollector.collectAdb(
            app,
            AdbBatteryPermission.granted(app),
            executor,
        )
        shadow.denyPermissions(stats.permissionName, dump.permissionName)
        assertFalse(collect().hasStats())

        shadow.grantPermissions(stats.permissionName)
        val statsOnly = collect()
        assertEquals("adaptive_aon", statsOnly.chargingPolicy)
        assertEquals(
            "1700000000",
            statsOnly.metadataValues[statsOnly.metadataLabels.indexOf("BATTERY_PROPERTY_MANUFACTURING_DATE")],
        )
        assertNull(statsOnly.currentNowUa)
        assertNull(statsOnly.chargeCounterUah)
        assertEquals(emptyList<String>(), commands)

        shadow.grantPermissions(dump.permissionName)
        val both = collect()
        assertEquals(AdvancedBatterySnapshot.ACCESS_ADB, both.accessMethod)
        assertEquals("adaptive_aon", both.chargingPolicy)
        assertEquals(825_000L, both.chargeCounterUah)
        assertEquals("dumpsys battery / Charge counter", both.fieldSources["charge_counter"])
        assertEquals(listOf("dumpsys battery", "dumpsys thermalservice"), commands)

        shadow.denyPermissions(stats.permissionName)
        val dumpOnly = collect()
        assertEquals(55, dumpOnly.reportedCapacityPercent)
        assertEquals(825_000L, dumpOnly.chargeCounterUah)
        assertNull(dumpOnly.chargingPolicy)
        assertFalse(dumpOnly.metadataLabels.contains("BATTERY_PROPERTY_MANUFACTURING_DATE"))
    }

    @Test
    fun `DUMP falls back to battery-specific power data when the app UID cannot discover the battery service`() {
        val app = RuntimeEnvironment.getApplication()
        var powerReport: String? = """
            POWER MANAGER (dumpsys power)
            Power Manager State:
              mBatteryLevel=45
              mBatteryLevelLow=false
              mPlugType=1
              mSettingBatterySaverTriggerThreshold=15
              mLastSleepReason=7
        """.trimIndent()
        var thermalReport: String? = """
            Cached temperatures:
              Temperature{mValue=35.0, mType=2, mName=battery, mStatus=3}
            Current temperatures from HAL:
              Temperature{mValue=58.0, mType=0, mName=CPU, mStatus=4}
              Temperature{mValue=29.5, mType=2, mName=secondary, mStatus=0}
              Temperature{mValue=30.2, mType=2, mName=battery, mStatus=1}
            Current cooling devices from HAL:
        """.trimIndent()
        val executor = object : CommandExecutor {
            override fun run(command: String): String? = when (command) {
                "dumpsys battery" -> "Can't find service: battery"
                "dumpsys power" -> powerReport
                "dumpsys thermalservice" -> thermalReport
                else -> error(command)
            }
        }

        fun collect() = AdvancedBatteryStatsCollector.collectAdb(
            app,
            setOf(AdbBatteryPermission.DUMP),
            executor,
        )

        val snapshot = collect()
        assertEquals(45, snapshot.reportedCapacityPercent)
        assertEquals("dumpsys power / mBatteryLevel", snapshot.fieldSources["capacity"])
        assertTrue(snapshot.metadataLabels.contains("dumpsys power / mSettingBatterySaverTriggerThreshold"))
        assertFalse(snapshot.metadataLabels.any { "mLastSleepReason" in it })
        assertEquals(
            302 to "dumpsys thermalservice / battery / temperature",
            snapshot.thermalBatteryTemperature(),
        )
        assertEquals(
            "1",
            snapshot.metadataValues[
                snapshot.metadataLabels.indexOf(
                    "dumpsys thermalservice / battery / throttling status",
                ),
            ],
        )
        assertFalse(snapshot.metadataLabels.any { "CPU" in it })

        powerReport = null
        thermalReport = null
        val failed = collect()
        assertFalse(failed.hasStats())
        failed.retainFailedReadingsFrom(snapshot)
        assertEquals(45, failed.reportedCapacityPercent)
        assertTrue(failed.checks.getValue("dumpsys power / mPlugType").retained)
        assertTrue(failed.checks.getValue("dumpsys thermalservice / battery / temperature").retained)
    }

    @Test
    fun `app UID probe that skips a protected battery dump does not mark those fields as failed`() {
        val executor = object : CommandExecutor {
            override fun run(command: String): String? {
                check(command != "dumpsys battery")
                return null
            }
        }
        val snapshot = AdvancedBatteryStatsCollector.collect(
            executor,
            "App UID",
            12_345,
            null,
            false,
            readServiceDump = false,
        )
        assertNull(snapshot.checks["dumpsys battery / voltage"])
        assertNull(snapshot.checks["voltage"])
    }

    @Test
    @Config(sdk = [26])
    fun `Oreo keeps real zero current distinct from unavailable capacity`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = shadowOf(app.getSystemService(BatteryManager::class.java))
        // Oreo's getIntProperty casts an unavailable property to zero.
        manager.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 0)
        manager.setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, 0)
        manager.setLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, 0)
        val snapshot = AdvancedBatteryStatsCollector.collect(
            executor = object : CommandExecutor {
                override fun run(command: String): String? = null
            },
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU,
            remoteUid = 2_000,
            context = app,
            allowPrivilegedBatteryApi = true,
            readServiceDump = false,
        )

        assertNull(snapshot.reportedCapacityPercent)
        assertTrue(snapshot.checks.getValue("BatteryManager / BATTERY_PROPERTY_CAPACITY").unsupported)
        assertEquals(0L, snapshot.currentNowUa)
        assertFalse(snapshot.checks.getValue("BatteryManager / BATTERY_PROPERTY_CURRENT_NOW").unsupported)
        assertNull(snapshot.checks["BatteryManager / computeChargeTimeRemaining"])
        val serialCheck =
            snapshot.checks.getValue("BatteryManager / BATTERY_PROPERTY_SERIAL_NUMBER")
        assertTrue(serialCheck.unsupported)
        assertFalse(serialCheck.failed)
    }
}
