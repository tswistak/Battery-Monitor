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
package codes.swistak.batterymonitor.ui.diagnostics

import android.os.BatteryManager
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.advancedstats.AdbBatteryPermission
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.Locale

class DiagnosticsModelTest {
    @Test
    fun `Android technology is projected without privileged data and preserves its raw provenance`() {
        for (chemistry in listOf("Li-ion", "Li-polymer", "LiFePO4", "123")) {
            val raw = "  $chemistry\n"
            val snapshot = acquiredSnapshot {
                accessMethod = "Android"
                capturedAtMillis = 100
                serviceLabels.add("technology")
                serviceValues.add(raw)
            }
            val groups = DiagnosticsProjectionCache().groups(
                listOf(snapshot),
                DiagnosticsFormat(1, false, Locale.US),
                tab = DiagnosticsTab.BATTERY,
            )
            val row =
                groups.flatMap { it.rows }.single { it.label == R.string.diag_battery_technology }
            assertEquals(chemistry, row.value)
            assertEquals(raw, row.rawValue)
            assertEquals("", row.unit)
            assertEquals("Android", row.accessMethod)
            assertEquals("ACTION_BATTERY_CHANGED / technology", row.source)
            assertEquals(100L, row.observedAtMillis)
            assertEquals(100L, row.observedElapsedMillis)
            assertEquals(raw, rawDiagnosticGroups(snapshot).first().rows.single().rawValue)
            assertFalse(diagnosticReport(groups, { it.toString() }, false).contains("technology:"))
            assertTrue(
                diagnosticReport(
                    groups,
                    { it.toString() },
                    true,
                ).contains("technology: $chemistry"),
            )
        }
    }

    @Test
    fun `technology selects the latest identified battery source and ignores blank and charger values`() {
        val broadcast = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            serviceLabels.add("technology")
            serviceValues.add("Li-ion")
        }
        val privileged = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            capturedAtMillis = 200
            serviceLabels.add("technology")
            serviceValues.add("  ")
            sysfsLabels.addAll(listOf("cell/type", "cell/technology", "usb/type", "usb/technology"))
            sysfsValues.addAll(listOf("Battery", " Li-polymer\n", "USB", "charger-only"))
        }

        fun technology() = DiagnosticsProjectionCache().groups(
            listOf(broadcast, privileged),
            DiagnosticsFormat(1, false, Locale.US),
            tab = DiagnosticsTab.BATTERY,
        ).flatMap { it.rows }.single { it.label == R.string.diag_battery_technology }

        val sysfs = technology()
        assertEquals("Li-polymer", sysfs.value)
        assertEquals("/sys/class/power_supply / cell/technology", sysfs.source)
        assertEquals("Shizuku", sysfs.accessMethod)
        assertEquals(200L, sysfs.observedAtMillis)
        assertEquals(200L, sysfs.checkedAtMillis)
        val raw = mergedRawDiagnosticGroups(listOf(broadcast, privileged)).flatMap { it.rows }
        assertEquals(" Li-polymer\n", raw.single { it.rawKey == "cell/technology" }.rawValue)
        assertEquals("charger-only", raw.single { it.rawKey == "usb/technology" }.rawValue)

        privileged.sysfsValues[1] = "\n"
        assertEquals("Li-ion", technology().value)
        assertEquals("Android", technology().accessMethod)
        privileged.serviceValues[0] = "NiMH"
        assertEquals("NiMH", technology().value)
        assertEquals("dumpsys battery / technology", technology().source)
        broadcast.serviceValues[0] = ""
        privileged.serviceValues[0] = ""
        assertNull(technology().value)
        assertEquals("", technology().source)
    }

    @Test
    fun `retained technology keeps acquisition time and records the failed refresh separately`() {
        val previous = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            serviceLabels.add("technology")
            serviceValues.add("Li-polymer")
        }
        val failed = AdvancedBatterySnapshot().apply {
            accessMethod = "Android"
            capturedAtMillis = 300
            recordCheck(
                "ACTION_BATTERY_CHANGED",
                emptyList(),
                BatteryMeasurementTime(200, 200),
                true,
            )
        }.retainFailedReadingsFrom(previous)
        val row = normalizedDiagnosticGroups(failed, 1).flatMap { it.rows }
            .single { it.rawKey == "technology" }
        assertEquals("Li-polymer", row.value)
        assertEquals(100L, row.observedAtMillis)
        assertEquals(200L, row.checkedAtMillis)
        assertTrue(row.checkFailed)
        assertTrue(row.retained)
    }

    @Test
    fun `charge-time display and report share compact units while retaining raw milliseconds`() {
        val snapshot = AdvancedBatterySnapshot().apply { chargeTimeRemainingMs = 3_723_999L }
        val groups = normalizedDiagnosticGroups(snapshot, 1, locale = Locale.ENGLISH)
        val row = groups.flatMap { it.rows }.single { it.rawKey == "charge_time_remaining" }
        val units: (Int) -> String = {
            when (it) {
                R.string.unit_hours -> "%dh"
                R.string.unit_minutes -> "%dm"
                R.string.unit_seconds -> "%ds"
                else -> it.toString()
            }
        }
        assertEquals("3723999", row.rawValue)
        assertEquals("ms", row.unit)
        assertEquals("1h 2m 3s", formattedDiagnosticValue(row, units, Locale.ENGLISH))
        val report = diagnosticReport(groups, units, includeRaw = false, locale = Locale.ENGLISH)
        assertTrue(report.contains("charge_time_remaining: 1h 2m 3s\n"))
        assertFalse(report.contains("raw=3723999"))
        assertTrue(
            diagnosticReport(
                groups,
                units,
                includeRaw = true,
            ).contains("raw=3723999; unit=ms"),
        )
    }

    @Test
    fun `zero system estimate is usable only with a full status and a full level`() {
        val api = "computeChargeTimeRemaining"
        val source = "BatteryManager / $api"
        fun snapshot(level: Int?, status: Int?) = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            reportedCapacityPercent = level
            chargeTimeRemainingMs = 0
            fieldSources["charge_time_remaining"] = source
            metadataLabels.add(api)
            metadataValues.add("0")
            recordCheck(
                source,
                listOf("charge_time_remaining"),
                BatteryMeasurementTime(100, 100),
                false,
            )
            if (status != null) {
                serviceLabels.add("status")
                serviceValues.add(status.toString())
            }
        }

        fun chargeTime(snapshot: AdvancedBatterySnapshot): DiagnosticRow =
            mergedDiagnosticGroups(listOf(snapshot), 1).flatMap { it.rows }
                .single { it.rawKey == "charge_time_remaining" }

        for ((level, status) in listOf(
            80 to BatteryInfo.STATUS_NOT_CHARGING,
            80 to BatteryInfo.STATUS_FULLY_CHARGED,
            100 to BatteryInfo.STATUS_CHARGING,
            100 to null,
            null to BatteryInfo.STATUS_FULLY_CHARGED,
        )) {
            val sample = snapshot(level, status)
            val normalized = chargeTime(sample)
            val rawGroups = mergedRawDiagnosticGroups(listOf(sample))
            val raw = rawGroups.flatMap { it.rows }.single { it.rawKey == api }
            assertNull(formattedDiagnosticValue(normalized, Int::toString, Locale.US))
            assertEquals(0L, normalized.observedAtMillis)
            assertEquals(100L, normalized.checkedAtMillis)
            assertTrue(normalized.checkUnsupported)
            assertFalse(normalized.checkFailed || normalized.retained)
            assertEquals("0", raw.rawValue)
            assertEquals(100L, raw.observedAtMillis)
            assertFalse(raw.checkUnsupported || raw.checkFailed)

            val report = diagnosticReport(
                mergedDiagnosticGroups(listOf(sample), 1) + rawGroups,
                Int::toString,
                includeRaw = true,
                locale = Locale.US,
            )
            assertTrue(report.contains("$api: 0\n"))
            assertFalse(report.contains("charge_time_remaining: 0"))
        }

        val fullyCharged = snapshot(null, BatteryInfo.STATUS_FULLY_CHARGED).apply {
            serviceLabels.addAll(listOf("level", "scale"))
            serviceValues.addAll(listOf("100", "100"))
        }
        assertEquals("0", chargeTime(fullyCharged).rawValue)
        val managerOnly = snapshot(100, null).apply {
            metadataLabels.add("BATTERY_PROPERTY_STATUS")
            metadataValues.add(BatteryInfo.STATUS_FULLY_CHARGED.toString())
        }
        assertEquals("0", chargeTime(managerOnly).rawValue)
    }

    @Test
    fun `newer battery state from another source can disqualify an earlier zero estimate`() {
        val api = "computeChargeTimeRemaining"
        val source = "BatteryManager / $api"
        fun estimate(timeMs: Long) = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            reportedCapacityPercent = 100
            chargeTimeRemainingMs = timeMs
            fieldSources["charge_time_remaining"] = source
            metadataLabels.add(api)
            metadataValues.add(timeMs.toString())
            serviceLabels.add("status")
            serviceValues.add(BatteryInfo.STATUS_FULLY_CHARGED.toString())
        }

        fun chargeTime(vararg samples: AdvancedBatterySnapshot): DiagnosticRow =
            mergedDiagnosticGroups(samples.toList(), 1).flatMap { it.rows }
                .single { it.rawKey == "charge_time_remaining" }

        val newerLevel = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ADB
            capturedAtMillis = 200
            reportedCapacityPercent = 80
            fieldSources["capacity"] = "dumpsys power / mBatteryLevel"
        }
        val newerStatus = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            capturedAtMillis = 200
            metadataLabels.add("BATTERY_PROPERTY_STATUS")
            metadataValues.add(BatteryInfo.STATUS_DISCHARGING.toString())
        }
        val zero = estimate(0)
        for (batteryState in listOf(newerLevel, newerStatus)) {
            val normalized = chargeTime(zero, batteryState)
            assertNull(normalized.rawValue)
            assertTrue(normalized.checkUnsupported)
            assertEquals(0L, normalized.observedAtMillis)
            assertEquals(100L, normalized.checkedAtMillis)
            assertEquals("5000", chargeTime(estimate(5000), batteryState).rawValue)
            val raw = mergedRawDiagnosticGroups(listOf(zero, batteryState)).flatMap { it.rows }
                .single { it.rawKey == api }
            assertEquals("0", raw.rawValue)
            assertEquals(100L, raw.observedAtMillis)
        }
        newerStatus.sourceReadTimes["BatteryManager / BATTERY_PROPERTY_STATUS"] =
            BatteryMeasurementTime(50, 50)
        assertEquals("0", chargeTime(zero, newerStatus).rawValue)

        val laterZero = estimate(0).apply {
            reportedCapacityPercent = 80
            serviceValues[0] = BatteryInfo.STATUS_NOT_CHARGING.toString()
            sourceReadTimes[source] = BatteryMeasurementTime(200, 200)
        }
        val unavailable = chargeTime(estimate(5000), laterZero)
        assertNull(unavailable.rawValue)
        assertEquals(200L, unavailable.checkedAtMillis)
        assertTrue(unavailable.checkUnsupported)
    }

    @Test
    fun `charging source is available from the Android broadcast without privileged access`() {
        for ((plugged, label) in listOf(
            "0" to R.string.diag_charging_source_disconnected,
            "1" to R.string.diag_mains_supply,
            "2" to R.string.diag_usb_supply,
            "4" to R.string.diag_wireless_supply,
        )) {
            val snapshot = acquiredSnapshot {
                accessMethod = "Android"
                capturedAtMillis = 100
                serviceLabels.add("plugged")
                serviceValues.add(plugged)
            }
            val groups = DiagnosticsProjectionCache().groups(
                listOf(snapshot),
                DiagnosticsFormat(1, false, Locale.US),
                tab = DiagnosticsTab.CHARGING,
            )
            val row = groups.flatMap { it.rows }.single { it.rawKey == "plugged" }
            assertEquals(R.string.diag_charging_source, row.label)
            assertEquals(label, row.valueLabel)
            assertEquals(plugged, row.rawValue)
            assertEquals("ACTION_BATTERY_CHANGED / plugged", row.source)
            assertEquals(100L, row.observedAtMillis)
            assertEquals(100L, row.observedElapsedMillis)
            assertEquals("Android", row.accessMethod)
            assertTrue(deviceDiagnosticGroups(listOf(snapshot), charging = true).isEmpty())
            assertTrue(
                diagnosticReport(
                    groups,
                    { it.toString() },
                    false,
                ).contains(label.toString()),
            )
        }
    }

    @Test
    fun `charging source reuses battery service power flags and retains their acquisition time`() {
        val snapshot = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            capturedAtMillis = 200
            serviceLabels.addAll(listOf("AC powered", "USB powered", "Wireless powered"))
            serviceValues.addAll(listOf("true", "false", "false"))
        }
        val row = normalizedDiagnosticGroups(snapshot, 1)[2].rows.single { it.rawKey == "plugged" }
        assertEquals(R.string.diag_mains_supply, row.valueLabel)
        assertEquals("dumpsys battery / AC powered", row.source)
        assertEquals(200L, row.observedAtMillis)
        assertEquals("Shizuku", row.accessMethod)
    }

    @Test
    fun `charging source updates to unplugged without treating missing or invalid data as unplugged`() {
        fun snapshot(value: String?, time: Long) = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = time
            if (value != null) {
                serviceLabels.add("plugged")
                serviceValues.add(value)
            }
        }

        val charging = snapshot("1", 100)
        val unplugged = snapshot("0", 200)
        for (invalid in listOf(null, "-1", "3", "8", "invalid")) {
            val unknown = snapshot(invalid, 300)
            val missing =
                normalizedDiagnosticGroups(unknown, 1)[2].rows.single { it.rawKey == "plugged" }
            assertNull(formattedDiagnosticValue(missing) { it.toString() })
            assertEquals("", missing.source)
            val merged = mergedDiagnosticGroups(listOf(charging, unplugged, unknown), 1)
            val latest = merged[2].rows.single { it.rawKey == "plugged" }
            assertEquals(R.string.diag_charging_source_disconnected, latest.valueLabel)
            assertEquals(200L, latest.observedAtMillis)
        }
    }

    @Test
    fun `Samsung high voltage broadcast confirms active wired fast charging with its original source`() {
        val snapshot = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            serviceLabels.addAll(
                listOf(
                    "hv_charger",
                    "plugged",
                    "status",
                    "charger_type",
                    "online",
                ),
            )
            serviceValues.addAll(listOf("true", "1", "2", "1", "9"))
        }
        val rows = normalizedDiagnosticGroups(snapshot, 1)[2].rows
        val row = rows.single { it.rawKey == "fast_charging" }
        assertEquals(R.string.diag_fast_charging, row.label)
        assertEquals(R.string.yes, row.valueLabel)
        assertEquals("true", row.rawValue)
        assertEquals("ACTION_BATTERY_CHANGED / hv_charger", row.source)
        assertEquals(100L, row.observedAtMillis)
        assertEquals("Android", row.accessMethod)
        assertTrue(deviceDiagnosticGroups(listOf(snapshot), charging = false).isEmpty())
        val older = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            capturedAtMillis = 50
            serviceLabels.add("ChargeFastCharger")
            serviceValues.add("false")
        }
        assertEquals(
            row,
            mergedDiagnosticGroups(
                listOf(older, snapshot),
                1,
            )[2].rows.single { it.rawKey == "fast_charging" },
        )
        val groups = DiagnosticsProjectionCache().groups(
            listOf(older, snapshot),
            DiagnosticsFormat(1, false, Locale.US),
            tab = DiagnosticsTab.CHARGING,
        )
        assertEquals(R.string.diag_section_charging, groups.single().title)
        assertEquals(row, groups.single().rows.single { it.rawKey == "fast_charging" })
        assertTrue(
            diagnosticReport(
                groups,
                { it.toString() },
                false,
            ).contains("fast_charging: ${R.string.yes}"),
        )

        for ((flag, plugged, status) in listOf(
            Triple("false", "1", "2"),
            Triple("unknown", "1", "2"),
            Triple("1", "1", "2"),
            Triple("true", "0", "3"),
            Triple("true", "4", "2"),
            Triple("true", "1", "4"),
        )) {
            snapshot.serviceValues[0] = flag
            snapshot.serviceValues[1] = plugged
            snapshot.serviceValues[2] = status
            val missing = normalizedDiagnosticGroups(
                snapshot,
                1,
            )[2].rows.single { it.rawKey == "fast_charging" }
            assertNull(formattedDiagnosticValue(missing) { it.toString() })
        }
    }

    @Test
    fun `privileged access only reports yes after a successful privileged reading`() {
        val enabled = DiagnosticsState(privilegedEnabled = true)
        assertEquals(R.string.diag_status_no_access, enabled.privilegedAccessStatus)
        assertEquals(
            R.string.diag_status_no_access,
            enabled.copy(loading = true).privilegedAccessStatus,
        )
        val available = enabled.copy(
            advanced = acquiredSnapshot {
                accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
                currentNowUa = -900000
            },
        )
        assertEquals(R.string.yes, available.privilegedAccessStatus)
        assertEquals(
            R.string.diag_status_no_access,
            available.copy(
                status = R.string.diag_status_no_access,
                stale = true,
            ).privilegedAccessStatus,
        )
        assertEquals(
            R.string.currently_disabled,
            available.copy(privilegedEnabled = false).privilegedAccessStatus,
        )
    }

    @Test
    fun `privileged collection requires an active statistics tab and explicit access setting`() {
        val enabled = DiagnosticsState(privilegedEnabled = true)
        assertFalse(enabled.allowsPrivilegedCollection(active = true, statsVisible = false))
        assertFalse(enabled.allowsPrivilegedCollection(active = false, statsVisible = true))
        assertFalse(
            enabled.copy(privilegedEnabled = false).allowsPrivilegedCollection(
                active = true,
                statsVisible = true,
            ),
        )
        assertTrue(enabled.allowsPrivilegedCollection(active = true, statsVisible = true))
    }

    @Test
    fun `overview Android refresh does not report a privileged attempt after access was enabled elsewhere`() {
        val disabled = DiagnosticsState(status = R.string.currently_disabled)
        val access = PrivilegedAccessSettings(root = true)
        val overview = disabled.startingRefresh(access, emptySet(), statsVisible = false)
        assertTrue(overview.loading)
        assertTrue(overview.privilegedEnabled)
        assertEquals(R.string.diag_status_no_access, overview.privilegedAccessStatus)
        val statistics = overview.startingRefresh(access, emptySet(), statsVisible = true)
        assertEquals(R.string.diag_status_loading, statistics.privilegedAccessStatus)
    }

    @Test
    fun `leaving statistics clears pending access status and keeps the last readings stale`() {
        val basic = acquiredSnapshot { reportedCapacityPercent = 72 }
        val advanced = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            currentNowUa = -900000
        }
        for (pending in listOf(
            R.string.diag_status_loading,
            R.string.diag_status_waiting_permission,
        )) {
            val stopped = DiagnosticsState(
                basic = basic,
                advanced = advanced,
                privilegedEnabled = true,
                loading = true,
                rawLoading = true,
                status = pending,
            ).withoutPendingLoad()
            assertFalse(stopped.loading)
            assertFalse(stopped.rawLoading)
            assertTrue(stopped.stale)
            assertEquals(basic, stopped.basic)
            assertEquals(advanced, stopped.advanced)
            assertEquals(R.string.yes, stopped.privilegedAccessStatus)
            assertEquals(
                R.string.diag_status_no_access,
                stopped.copy(advanced = null).privilegedAccessStatus,
            )
        }
    }

    @Test
    fun `overview refresh preserves real access failure while disabling clears privileged readings`() {
        val failed = DiagnosticsState(
            advanced = acquiredSnapshot { currentNowUa = -900000 },
            privilegedEnabled = true,
            status = R.string.diag_timeout,
            stale = true,
        )
        val overview = failed.startingRefresh(
            PrivilegedAccessSettings(root = true),
            emptySet(),
            statsVisible = false,
        )
        assertEquals(R.string.diag_timeout, overview.privilegedAccessStatus)
        assertEquals(R.string.diag_timeout, overview.withoutPendingLoad().privilegedAccessStatus)
        val disabled =
            overview.startingRefresh(PrivilegedAccessSettings(), emptySet(), statsVisible = true)
        assertEquals(R.string.currently_disabled, disabled.privilegedAccessStatus)
        assertNull(disabled.advanced)
        assertFalse(disabled.stale)
    }

    @Test
    fun `revoking a single ADB grant or disabling a shell source discards its cached readings`() {
        val grants = AdbBatteryPermission.entries.toSet()
        val adb = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ADB
            stateOfHealthPercent = 89
        }
        val shizuku = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            fullChargeUah = 4100000
        }
        val state = DiagnosticsState(advanced = shizuku, adb = adb, adbGrants = grants)
        val adbOnly = state.startingRefresh(
            PrivilegedAccessSettings(adb = true),
            grants,
            statsVisible = false,
        )
        assertNull(adbOnly.advanced)
        assertEquals(adb, adbOnly.adb)
        assertEquals(0, adbOnly.statusWithoutShellAccess())
        assertEquals(R.string.yes, adbOnly.privilegedAccessStatus)
        val reduced = adbOnly.startingRefresh(
            PrivilegedAccessSettings(adb = true),
            setOf(AdbBatteryPermission.DUMP),
            statsVisible = false,
        )
        assertNull(reduced.adb)
        assertEquals(R.string.diagnostics_adb, reduced.privilegedAccessStatus)
        assertEquals(R.string.diag_status_no_stats, reduced.statusWithoutShellAccess())
        val shellOnly = state.startingRefresh(
            PrivilegedAccessSettings(shizuku = true),
            emptySet(),
            statsVisible = true,
        )
        assertEquals(shizuku, shellOnly.advanced)
        assertNull(shellOnly.adb)
    }

    @Test
    fun `ADB and Shizuku keep independent reading sources in diagnostics and reports`() {
        val thermalSource = "dumpsys thermalservice / battery / temperature"
        val shizuku = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            fullChargeUah = 4100000
        }
        val adb = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ADB
            stateOfHealthPercent = 89
            metadataLabels.add("dumpsys power / mBatteryLevel")
            metadataValues.add("58")
            sourceReadTimes[metadataLabels.single()] = BatteryMeasurementTime(1234, 789)
            metadataLabels.add("dumpsys power / mPlugType")
            metadataValues.add("2")
            sourceReadTimes["dumpsys power / mPlugType"] = BatteryMeasurementTime(1234, 789)
            metadataLabels.add(thermalSource)
            metadataValues.add("37.2")
            sourceReadTimes[thermalSource] = BatteryMeasurementTime(1250, 805)
        }
        val groups = mergedDiagnosticGroups(listOf(shizuku, adb), 1)
        val rows = groups.flatMap { it.rows }
        assertEquals("ADB", rows.single { it.rawKey == "state_of_health" }.accessMethod)
        assertEquals("Shizuku", rows.single { it.rawKey == "charge_full" }.accessMethod)
        assertEquals("dumpsys power / mPlugType", rows.single { it.rawKey == "plugged" }.source)
        val temperature = rows.single { it.rawKey == "temperature" }
        assertEquals("372", temperature.rawValue)
        assertEquals(thermalSource, temperature.source)
        assertEquals("ADB", temperature.accessMethod)
        assertEquals(1250L, temperature.observedAtMillis)
        assertEquals(805L, temperature.observedElapsedMillis)
        assertTrue(diagnosticReport(groups, { it.toString() }, false).contains("access=ADB"))
        val powerLevel = rawDiagnosticGroups(adb).flatMap { it.rows }
            .single { it.rawKey.endsWith("mBatteryLevel") }
        assertEquals("dumpsys power / mBatteryLevel", powerLevel.source)
        assertEquals(1234L, powerLevel.observedAtMillis)
        val rawTemperature =
            rawDiagnosticGroups(adb).flatMap { it.rows }.single { it.rawKey == thermalSource }
        assertEquals("37.2", rawTemperature.rawValue)
        assertEquals(thermalSource, rawTemperature.source)
        assertEquals(1250L, rawTemperature.observedAtMillis)
    }

    @Test
    fun `raw search matches original keys without formatting values or exposing identifiers by default`() {
        val snapshot = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 42
            currentNowUa = -900000
            sysfsLabels.add("battery/serial_number")
            sysfsValues.add("  private serial\nsecond line\n")
        }
        val raw = rawDiagnosticGroups(snapshot)
        val groups = normalizedDiagnosticGroups(snapshot, 1) + raw
        val result = filterRawGroups(raw, " SERIAL ").single().rows.single()
        assertEquals("battery/serial_number", result.rawKey)
        assertEquals("  private serial\nsecond line\n", result.value)
        assertEquals(result.rawValue, result.value)
        assertEquals(0, result.label)
        assertEquals("", result.unit)
        assertEquals(42L, result.observedAtMillis)
        assertTrue(filterRawGroups(raw, "private").isEmpty())
        assertFalse(diagnosticReport(groups, { it.toString() }, false).contains("private serial"))
        assertTrue(
            diagnosticReport(
                groups,
                { it.toString() },
                true,
            ).contains("  private serial\nsecond line\n"),
        )
    }

    @Test
    fun `BatteryManager attempts distinguish unavailable and failed values from missing checks`() {
        val current = "BATTERY_PROPERTY_CURRENT_AVERAGE"
        val model = "BATTERY_PROPERTY_MODEL_NAME"
        val serial = "BATTERY_PROPERTY_SERIAL_NUMBER"
        val previous = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            metadataLabels.addAll(listOf(model, current))
            metadataValues.addAll(listOf("original-model", "-540000"))
            currentAverageUa = -540000
            fieldSources["current_average"] = "BatteryManager / $current"
        }
        val snapshot = AdvancedBatterySnapshot().apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            val attempt = BatteryMeasurementTime(200, 200)
            val sentinel = Int.MIN_VALUE.toString()
            metadataLabels.add(current)
            metadataValues.add(sentinel)
            sourceReadTimes["BatteryManager / $current"] = attempt
            recordCheck(
                "BatteryManager / $current",
                listOf("current_average"),
                attempt,
                failed = false,
                unsupported = true,
            )
            recordCheck("BatteryManager / $model", emptyList(), attempt, failed = true)
            recordCheck(
                "BatteryManager / $serial",
                emptyList(),
                attempt,
                failed = false,
                unsupported = true,
            )
        }

        assertFalse(snapshot.hasStats())
        val raw = rawDiagnosticGroups(snapshot).flatMap { it.rows }.associateBy { it.rawKey }
        assertEquals(setOf(current, model, serial), raw.keys)
        assertEquals(Int.MIN_VALUE.toString(), raw.getValue(current).rawValue)
        assertTrue(raw.getValue(current).checkUnsupported)
        assertTrue(raw.getValue(model).checkFailed)
        assertTrue(raw.getValue(serial).checkUnsupported)
        for (key in listOf(model, serial)) {
            val row = raw.getValue(key)
            assertNull(row.rawValue)
            assertEquals(0L, row.observedAtMillis)
            assertEquals(200L, row.checkedAtMillis)
            assertFalse(row.retained)
        }
        val skipped = normalizedDiagnosticGroups(snapshot, 1).flatMap { it.rows }
            .single { it.rawKey == "charging_policy" }
        assertEquals(0L, skipped.checkedAtMillis)
        assertFalse(skipped.checkFailed || skipped.checkUnsupported)

        val merged = mergedRawDiagnosticGroups(listOf(previous, snapshot)).flatMap { it.rows }
            .associateBy { it.rawKey }
        assertEquals("original-model", merged.getValue(model).rawValue)
        assertEquals("-540000", merged.getValue(current).rawValue)
        for (key in listOf(model, current)) {
            val fallback = merged.getValue(key)
            assertEquals("Android", fallback.accessMethod)
            assertEquals(100L, fallback.observedAtMillis)
            assertEquals(100L, fallback.checkedAtMillis)
            assertFalse(fallback.checkFailed || fallback.checkUnsupported || fallback.retained)
        }

        val normalizedFallback =
            mergedDiagnosticGroups(listOf(previous, snapshot), 1).flatMap { it.rows }
                .single { it.rawKey == "current_average" }
        assertEquals("-540000", normalizedFallback.rawValue)
        assertEquals(100L, normalizedFallback.observedAtMillis)
        assertFalse(normalizedFallback.checkUnsupported || normalizedFallback.retained)

        val earlierShizuku = previous.apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
        }
        val sameSource =
            mergedRawDiagnosticGroups(listOf(earlierShizuku, snapshot)).flatMap { it.rows }
                .associateBy { it.rawKey }
        val sentinel = sameSource.getValue(current)
        assertEquals(Int.MIN_VALUE.toString(), sentinel.rawValue)
        assertEquals(0L, sentinel.observedAtMillis)
        assertEquals(200L, sentinel.checkedAtMillis)
        assertTrue(sentinel.checkUnsupported)
        assertFalse(sentinel.retained)
        val failed = sameSource.getValue(model)
        assertEquals("original-model", failed.rawValue)
        assertEquals(100L, failed.observedAtMillis)
        assertEquals(200L, failed.checkedAtMillis)
        assertTrue(failed.checkFailed && failed.retained)

        previous.accessMethod = "Android"
        snapshot.accessMethod = "App UID"
        val sameApp = listOf(previous, snapshot)
        val rawApp =
            mergedRawDiagnosticGroups(sameApp).flatMap { it.rows }.single { it.rawKey == current }
        assertEquals(Int.MIN_VALUE.toString(), rawApp.rawValue)
        val normalizedApp = mergedDiagnosticGroups(sameApp, 1).flatMap { it.rows }
            .single { it.rawKey == "current_average" }
        assertNull(normalizedApp.rawValue)
        assertEquals(0L, normalizedApp.observedAtMillis)
        assertEquals(200L, normalizedApp.checkedAtMillis)
        assertTrue(normalizedApp.checkUnsupported)
        assertFalse(normalizedApp.retained)

        val failedAfterUnavailable = AdvancedBatterySnapshot().apply {
            accessMethod = "App UID"
            recordCheck(
                "BatteryManager / $current",
                emptyList(),
                BatteryMeasurementTime(300, 300),
                true,
            )
        }.retainFailedReadingsFrom(snapshot)
        val failedRaw = rawDiagnosticGroups(failedAfterUnavailable).flatMap { it.rows }
            .single { it.rawKey == current }
        assertNull(failedRaw.rawValue)
        assertTrue(failedRaw.checkFailed)
        assertFalse(failedRaw.retained)
    }

    @Test
    fun `Raw omits missing BatteryManager values and keeps returned values and stale readings`() {
        val denied = "BATTERY_PROPERTY_CURRENT_AVERAGE"
        val unavailable = listOf(
            "BATTERY_PROPERTY_SERIAL_NUMBER",
            "BATTERY_PROPERTY_PART_STATUS",
            "BATTERY_PROPERTY_MANUFACTURER",
            "BATTERY_PROPERTY_MODEL_NAME",
            "BATTERY_PROPERTY_VOLTAGE_MIN_DESIGN",
        )
        val attempt = BatteryMeasurementTime(200, 200)
        val snapshot = AdvancedBatterySnapshot().apply {
            accessMethod = "App UID"
            for (property in unavailable) {
                recordCheck(
                    "BatteryManager / $property",
                    emptyList(),
                    attempt,
                    failed = false,
                    unsupported = true,
                )
            }
        }
        AdvancedBatteryStatsCollector.collectBatteryManagerReadings(
            snapshot,
            getIntProperty = { id ->
                when (id) {
                    BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER -> 0
                    BatteryManager.BATTERY_PROPERTY_CURRENT_NOW -> Int.MIN_VALUE
                    BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE -> throw SecurityException()
                    BatteryManager.BATTERY_PROPERTY_STATUS -> throw IllegalStateException("Permission denied")
                    else -> 80
                }
            },
            getLongProperty = { 0L },
            getChargeTimeRemaining = { throw InvocationTargetException(SecurityException()) },
            now = { attempt },
        )
        val groups = mergedRawDiagnosticGroups(listOf(snapshot))
        val raw = filterRawGroups(groups, "").flatMap { it.rows }.associateBy { it.rawKey }
        val report = diagnosticReport(groups, Int::toString, includeRaw = true)
        for (missing in unavailable + listOf(
            denied,
            "computeChargeTimeRemaining",
            "BATTERY_PROPERTY_STATUS",
        )) {
            assertFalse(missing in raw)
            assertFalse(report.contains(missing))
        }
        assertEquals("0", raw.getValue("BATTERY_PROPERTY_CHARGE_COUNTER").rawValue)
        assertEquals(
            Int.MIN_VALUE.toString(),
            raw.getValue("BATTERY_PROPERTY_CURRENT_NOW").rawValue,
        )

        val previous = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            metadataLabels.add(denied)
            metadataValues.add("-390000")
        }
        val stale = mergedRawDiagnosticGroups(listOf(previous, snapshot)).flatMap { it.rows }
            .single { it.rawKey == denied }
        assertEquals("-390000", stale.rawValue)
        assertEquals(100L, stale.observedAtMillis)
        assertEquals(200L, stale.checkedAtMillis)
        assertTrue(stale.checkFailed && stale.retained)
    }

    @Test
    fun `readings use checks from their own source and access in normalized and exported diagnostics`() {
        val source = "BatteryManager / BATTERY_PROPERTY_CURRENT_AVERAGE"
        val time = BatteryMeasurementTime(100, 10)
        val valid = AdvancedBatterySnapshot().apply {
            accessMethod = "Android"
            currentAverageUa = -540000
            fieldSources["current_average"] = source
            metadataLabels.add("BATTERY_PROPERTY_CURRENT_AVERAGE")
            metadataValues.add("-540000")
            sourceReadTimes[source] = time
            recordCheck(
                "/sys/class/power_supply/battery/current_avg",
                listOf("current_average"),
                BatteryMeasurementTime(200, 20),
                failed = true,
            )
        }
        val sameAccessDifferentSource = AdvancedBatterySnapshot().apply {
            accessMethod = "App UID"
            recordCheck(
                "/sys/class/power_supply/battery/current_avg",
                listOf("current_average"),
                BatteryMeasurementTime(300, 30),
                failed = false,
                unsupported = true,
            )
        }
        val sameSourceDifferentAccess = AdvancedBatterySnapshot().apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            recordCheck(source, listOf("current_average"), BatteryMeasurementTime(400, 40), true)
        }
        val snapshots = listOf(valid, sameAccessDifferentSource, sameSourceDifferentAccess)
        val normalized = mergedDiagnosticGroups(snapshots, 1)
        val raw = mergedRawDiagnosticGroups(snapshots)
        val reading = normalized.flatMap { it.rows }.single { it.rawKey == "current_average" }
        val rawReading =
            raw.flatMap { it.rows }.single { it.rawKey == "BATTERY_PROPERTY_CURRENT_AVERAGE" }
        for ((
            _, _, _, rawValue, _, source1, observedAtMillis, accessMethod, _, _, checkedAtMillis,
            checkedElapsedMillis, checkFailed, retained, checkUnsupported,
        ) in listOf(
            reading,
            rawReading,
        )) {
            assertEquals("-540000", rawValue)
            assertEquals(source, source1)
            assertEquals("Android", accessMethod)
            assertEquals(time.wallMillis, observedAtMillis)
            assertEquals(time.wallMillis, checkedAtMillis)
            assertEquals(time.elapsedMillis, checkedElapsedMillis)
            assertFalse(checkFailed || checkUnsupported || retained)
        }
        val report = diagnosticReport(normalized + raw, { it.toString() }, includeRaw = true)
        val metadata = report.lineSequence().filter { it.contains("raw=-540000;") }.toList()
        assertEquals(2, metadata.size)
        assertTrue(metadata.all { "observed_at=100;" in it && "checked_at=100" in it && "check=" !in it })
    }

    @Test
    fun `raw service fallback does not inherit a later failure from another access method`() {
        val android = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            serviceLabels.add("voltage")
            serviceValues.add("4000")
        }
        val previousRoot = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            capturedAtMillis = 50
            serviceLabels.add("voltage")
            serviceValues.add("3900")
        }
        val failedRoot = AdvancedBatterySnapshot().apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            recordCheck(
                "dumpsys battery / voltage",
                emptyList(),
                BatteryMeasurementTime(200, 20),
                true,
            )
        }.retainFailedReadingsFrom(previousRoot)
        val raw =
            mergedRawDiagnosticGroups(listOf(android, failedRoot)).flatMap { it.rows }.single()
        assertEquals("4000", raw.rawValue)
        assertEquals("ACTION_BATTERY_CHANGED / voltage", raw.source)
        assertEquals(100L, raw.observedAtMillis)
        assertEquals(100L, raw.checkedAtMillis)
        assertFalse(raw.checkFailed || raw.retained)
    }

    @Test
    fun `current calibration affects battery current but not the Android charger limit`() {
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            val snapshot = acquiredSnapshot {
                currentNowUa = -900
                maxChargingCurrentUa = 2000000
            }
            val groups = normalizedDiagnosticGroups(snapshot, 1000)
            assertEquals(
                "-900\u00A0mA",
                groups[0].rows.single { it.label == R.string.diag_field_current_now }.value,
            )
            assertEquals(
                "2000\u00A0mA",
                groups[2].rows.single { it.rawKey == "max_charging_current" }.value,
            )
            assertEquals(
                "-900",
                groups[0].rows.single { it.label == R.string.diag_field_current_now }.rawValue,
            )
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun `normalized groups use available readings once and preserve each reading source and time`() {
        val android = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 200
            currentNowUa = -493000
            chargeCounterUah = 2651000
            reportedCapacityPercent = 73
            fieldSources["current_now"] = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW"
            fieldSources["capacity"] = "ACTION_BATTERY_CHANGED / level / scale"
        }
        val shizuku = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            capturedAtMillis = 100
            chargeCounterUah = 2655000
            fullChargeUah = 3000000
            maxChargingCurrentUa = 0
            fieldSources["charge_full"] = "/sys/class/power_supply/battery/charge_full"
        }
        val groups = mergedDiagnosticGroups(listOf(android, shizuku), 1)
        assertEquals(3, groups.size)
        val rows = groups.flatMap { it.rows }
        assertEquals(rows.size, rows.map { it.rawKey }.distinct().size)
        val current = rows.single { it.rawKey == "current_now" }
        assertEquals("-493000", current.rawValue)
        assertEquals("BatteryManager / BATTERY_PROPERTY_CURRENT_NOW", current.source)
        assertEquals("Android", current.accessMethod)
        assertEquals(200L, current.observedAtMillis)
        assertEquals("2651000", rows.single { it.rawKey == "charge_counter" }.rawValue)
        assertEquals(
            "ACTION_BATTERY_CHANGED / level / scale",
            rows.single { it.rawKey == "capacity" }.source,
        )
        val full = rows.single { it.rawKey == "charge_full" }
        assertEquals("3000000", full.rawValue)
        assertEquals("Shizuku", full.accessMethod)
        assertEquals(100L, full.observedAtMillis)
        assertEquals("0", rows.single { it.rawKey == "max_charging_current" }.rawValue)
        assertNull(rows.single { it.rawKey == "estimated_health" }.value)
        assertTrue(diagnosticGroupSources(groups[1]).contains("/sys/class/power_supply (Shizuku)"))
        shizuku.currentNowUa = -600000
        shizuku.capturedAtMillis = 300
        stampAcquisitionTimes(shizuku, 300)
        assertEquals(
            "-600000",
            mergedDiagnosticGroups(
                listOf(android, shizuku),
                1,
            )[0].rows.single { it.rawKey == "current_now" }.rawValue,
        )
        assertTrue(mergedDiagnosticGroups(emptyList(), 1).isEmpty())
    }

    @Test
    fun `estimated health requires positive capacities from the same power supply`() {
        val snapshot = acquiredSnapshot {
            fullChargeUah = 3000000
            designChargeUah = 4000000
        }
        assertNull(capacityHealth(snapshot))
        snapshot.fieldSources["charge_full"] = "/sys/class/power_supply/battery/charge_full"
        snapshot.fieldSources["charge_full_design"] =
            "/sys/class/power_supply/bms/charge_full_design"
        assertNull(capacityHealth(snapshot))
        snapshot.fieldSources["charge_full_design"] =
            "/sys/class/power_supply/battery/charge_full_design"
        assertEquals(75.0, capacityHealth(snapshot)!!, 0.0)
        snapshot.designChargeUah = 0
        assertNull(capacityHealth(snapshot))
    }

    @Test
    fun `source labels deduplicate Android app access while preserving privileged names and raw identities`() {
        assertEquals("Android", diagnosticSourceName("App UID"))
        assertEquals("Android", diagnosticSourceName("Android · App UID"))
        assertEquals(
            "Root · Shizuku · Android",
            diagnosticSourceName("Root · Shizuku · App UID · Android · Root"),
        )
        assertEquals(
            "Root · Shizuku · ADB · Android",
            diagnosticSourceName("root · shizuku · adb · App UID · Shizuku · ADB"),
        )
        val rawValue = " 00012\n"
        val app = acquiredSnapshot {
            accessMethod = "App UID"
            capturedAtMillis = 200
            chargeCounterUah = 12000
            fieldSources["charge_counter"] = "BatteryManager / BATTERY_PROPERTY_CHARGE_COUNTER"
            metadataLabels.add("original_key")
            metadataValues.add(rawValue)
        }
        val groups = normalizedDiagnosticGroups(app, 1)
        val rawGroups = rawDiagnosticGroups(app)
        val appReading = groups[0].rows.single { it.rawKey == "charge_counter" }
        val mixedGroup =
            groups[0].copy(rows = listOf(appReading, appReading.copy(accessMethod = "Android")))
        assertEquals("BatteryManager (Android)", diagnosticGroupSources(mixedGroup))
        val report = diagnosticReport(groups + rawGroups, { it.toString() }, true)
        assertTrue(report.contains("access=Android;"))
        assertFalse(report.contains("App UID"))
        assertTrue(report.contains(rawValue))
        assertEquals("App UID", app.accessMethod)
        assertEquals("App UID", appReading.accessMethod)
        val raw = rawGroups.flatMap { it.rows }.single()
        assertEquals("App UID", raw.accessMethod)
        assertEquals(rawValue, raw.rawValue)
        assertEquals(rawValue, app.metadataValues.single())
    }

    @Test
    fun `unsupported app charge counter suppresses broadcast and dumpsys default zeros without changing raw data`() {
        val broadcast = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 100
            chargeCounterUah = 0
            fieldSources["charge_counter"] = "ACTION_BATTERY_CHANGED / charge_counter"
            serviceLabels.add("charge_counter")
            serviceValues.add("0")
        }
        val root = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            capturedAtMillis = 200
            chargeCounterUah = 0
            fieldSources["charge_counter"] = "dumpsys battery / Charge counter"
            serviceLabels.add("Charge counter")
            serviceValues.add("0")
        }
        for (access in listOf("Android", "App UID")) {
            for (sentinel in listOf(Int.MIN_VALUE.toLong(), Long.MIN_VALUE)) {
                val api = acquiredSnapshot {
                    accessMethod = access
                    capturedAtMillis = 300
                    metadataLabels.add("BATTERY_PROPERTY_CHARGE_COUNTER")
                    metadataValues.add(sentinel.toString())
                }
                val snapshots = listOf(root, broadcast, api)
                val merged = mergedDiagnosticGroups(snapshots, 1)
                val reading = merged[0].rows.single { it.rawKey == "charge_counter" }
                assertNull(reading.value)
                assertNull(reading.rawValue)
                assertEquals("", reading.source)
                assertFalse(
                    diagnosticReport(
                        merged,
                        { it.toString() },
                        false,
                    ).contains("charge_counter:"),
                )
                val raw = snapshots.flatMap(::rawDiagnosticGroups).flatMap { it.rows }
                assertEquals("0", raw.single { it.rawKey == "Charge counter" }.rawValue)
                assertEquals("0", raw.single { it.rawKey == "charge_counter" }.rawValue)
                assertEquals(
                    sentinel.toString(),
                    raw.single { it.rawKey == "BATTERY_PROPERTY_CHARGE_COUNTER" }.rawValue,
                )
                assertEquals(0L, broadcast.chargeCounterUah)
                assertEquals(0L, root.chargeCounterUah)
            }
        }
    }

    @Test
    fun `charge counter keeps verified zeros and positive fallbacks and uses the newest explicit app API result`() {
        val unsupported = acquiredSnapshot {
            accessMethod = "App UID"
            capturedAtMillis = 300
            metadataLabels.add("BATTERY_PROPERTY_CHARGE_COUNTER")
            metadataValues.add(Int.MIN_VALUE.toString())
        }
        val defaultZero = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            capturedAtMillis = 200
            chargeCounterUah = 0
            fieldSources["charge_counter"] = "dumpsys battery / Charge counter"
        }
        val sources = listOf(
            "BatteryManager / BATTERY_PROPERTY_CHARGE_COUNTER" to 0L,
            "cmd battery get charge_counter" to 0L,
            "/sys/class/power_supply/battery/charge_counter" to 0L,
            "ACTION_BATTERY_CHANGED / charge_counter" to 2651000L,
            "dumpsys battery / Charge counter" to 2651000L,
        )
        sources.forEach { (source, value) ->
            val fallback = acquiredSnapshot {
                accessMethod = "Android"
                capturedAtMillis = 100
                chargeCounterUah = value
                fieldSources["charge_counter"] = source
            }
            val reading = mergedDiagnosticGroups(
                listOf(defaultZero, unsupported, fallback),
                1,
            )[0].rows.single { it.rawKey == "charge_counter" }
            assertEquals(value.toString(), reading.rawValue)
            assertEquals(source, reading.source)
            assertEquals(100L, reading.observedAtMillis)
        }
        assertEquals(
            "0",
            mergedDiagnosticGroups(
                listOf(defaultZero),
                1,
            )[0].rows.single { it.rawKey == "charge_counter" }.rawValue,
        )
        for (value in listOf(0L, 2651000L)) {
            val latestApi = acquiredSnapshot {
                accessMethod = "Android"
                capturedAtMillis = 400
                chargeCounterUah = value
                fieldSources["charge_counter"] = "BatteryManager / BATTERY_PROPERTY_CHARGE_COUNTER"
                metadataLabels.add("BATTERY_PROPERTY_CHARGE_COUNTER")
                metadataValues.add(value.toString())
            }
            defaultZero.capturedAtMillis = 500
            stampAcquisitionTimes(defaultZero, 500)
            val reading = mergedDiagnosticGroups(
                listOf(defaultZero, unsupported, latestApi),
                1,
            )[0].rows.single { it.rawKey == "charge_counter" }
            assertEquals("0", reading.rawValue)
            assertEquals("dumpsys battery / Charge counter", reading.source)
            assertEquals(500L, reading.observedAtMillis)
        }
    }

    @Test
    fun `battery voltage temperature and power use standard readings and the current calibration`() {
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            val snapshot = acquiredSnapshot {
                accessMethod = "Android"
                currentNowUa = -900
                energyCounterNwh = 1500000
                fieldSources["current_now"] = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW"
                serviceLabels.addAll(listOf("voltage", "temperature"))
                serviceValues.addAll(listOf("5000", "250"))
            }
            val rows = normalizedDiagnosticGroups(snapshot, 1000).first().rows
            assertEquals("5.000\u00A0V", rows.single { it.rawKey == "voltage" }.value)
            assertEquals("25.0°C", rows.single { it.rawKey == "temperature" }.value)
            val energy = rows.single { it.rawKey == "energy_counter" }
            assertEquals("1.5\u00A0mWh", energy.value)
            assertEquals("1500000", energy.rawValue)
            val power = rows.single { it.rawKey == "battery_power" }
            assertEquals("-4.50\u00A0W", power.value)
            assertEquals(
                "ACTION_BATTERY_CHANGED / voltage × BatteryManager / BATTERY_PROPERTY_CURRENT_NOW",
                power.source,
            )
            assertEquals(
                "77.0°F",
                normalizedDiagnosticGroups(
                    snapshot,
                    1000,
                    fahrenheit = true,
                ).first().rows.single { it.rawKey == "temperature" }.value,
            )
            snapshot.currentNowUa = null
            assertNull(
                normalizedDiagnosticGroups(
                    snapshot,
                    1000,
                ).first().rows.single { it.rawKey == "battery_power" }.value,
            )
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun `invalid service voltage falls back to battery readings with original units and never masks valid merged readings`() {
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            for ((raw, unit) in listOf(" 3900123\n" to "µV", " 3900\n" to "mV")) {
                val snapshot = acquiredSnapshot {
                    accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
                    capturedAtMillis = 300
                    currentNowUa = -500000
                    fieldSources["current_now"] = "/sys/class/power_supply/battery/current_now"
                    serviceLabels.add("voltage")
                    serviceValues.add("0")
                    sysfsLabels.addAll(
                        listOf(
                            "battery/type",
                            "battery/voltage_now",
                            "usb/type",
                            "usb/voltage_now",
                        ),
                    )
                    sysfsValues.addAll(listOf("Battery\n", raw, "USB\n", "5000000\n"))
                }
                val groups = normalizedDiagnosticGroups(snapshot, 1)
                val rawGroups = rawDiagnosticGroups(snapshot)
                val voltage = groups.first().rows.single { it.rawKey == "voltage" }
                assertEquals("3.900\u00A0V", voltage.value)
                assertEquals(raw, voltage.rawValue)
                assertEquals(unit, voltage.unit)
                assertEquals("/sys/class/power_supply/battery/voltage_now", voltage.source)
                assertEquals("Shizuku", voltage.accessMethod)
                assertEquals(300L, voltage.observedAtMillis)
                assertEquals(
                    raw,
                    rawGroups[1].rows.single { it.rawKey == "battery/voltage_now" }.rawValue,
                )
                assertEquals("0", rawGroups[0].rows.single { it.rawKey == "voltage" }.rawValue)
                assertEquals(
                    "-1.95\u00A0W",
                    groups.first().rows.single { it.rawKey == "battery_power" }.value,
                )
                assertEquals(
                    "-1.95\u00A0W",
                    mergedDiagnosticGroups(
                        listOf(snapshot),
                        1,
                    ).first().rows.single { it.rawKey == "battery_power" }.value,
                )
            }
            val android = acquiredSnapshot {
                accessMethod = "Android"
                capturedAtMillis = 200
                currentNowUa = -500000
                serviceLabels.add("voltage")
                serviceValues.add("4000")
            }
            val invalid = acquiredSnapshot {
                accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
                capturedAtMillis = 300
                serviceLabels.add("voltage")
                serviceValues.add("0")
                sysfsLabels.addAll(listOf("usb/type", "usb/voltage_now"))
                sysfsValues.addAll(listOf("USB\n", "5000000\n"))
            }
            assertNull(
                normalizedDiagnosticGroups(
                    invalid,
                    1,
                ).first().rows.single { it.rawKey == "voltage" }.value,
            )
            val rows = mergedDiagnosticGroups(listOf(android, invalid), 1).first().rows
            assertEquals("4.000\u00A0V", rows.single { it.rawKey == "voltage" }.value)
            assertEquals("Android", rows.single { it.rawKey == "voltage" }.accessMethod)
            assertEquals(200L, rows.single { it.rawKey == "voltage" }.observedAtMillis)
            assertEquals("-2.00\u00A0W", rows.single { it.rawKey == "battery_power" }.value)
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun `device tabs use friendly labels and verified units while unknown OEM readings stay raw`() {
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            val older = acquiredSnapshot {
                accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
                capturedAtMillis = 100
                maxChargingVoltageUv = 0
                serviceLabels.addAll(
                    listOf(
                        "Charger voltage",
                        "ChargeFastCharger",
                        "PhoneTemp",
                        "temperature",
                        "ChargerTechnology",
                    ),
                )
                serviceValues.addAll(listOf("4310", "true", "310", "311", "1"))
                serviceLabels.addAll(listOf("status", "AC powered"))
                serviceValues.addAll(listOf("2", "true"))
                sysfsLabels.addAll(
                    listOf(
                        "battery/charge_now",
                        "bms/charge_now",
                        "bms/charge_now_raw",
                        "battery/charge_type",
                        "usb/current_max",
                        "usb/type",
                        "usb/health",
                        "battery/health",
                        "battery/technology",
                        "battery/voltage_max",
                        "battery/voltage_max_design",
                        "usb/voltage_now",
                        "usb/input_voltage_limit",
                        "usb/input_current_limit",
                        "usb/online",
                        "battery/charge_enabled",
                        "battery/input_current_max",
                        "battery/input_current_limit",
                        "battery/input_voltage_limit",
                    ),
                )
                sysfsValues.addAll(
                    listOf(
                        "4974\n",
                        "0\n",
                        "2571662\n",
                        "Fast\n",
                        "500000\n",
                        "USB\n",
                        "Good\n",
                        "Good\n",
                        "Li-ion\n",
                        "4320\n",
                        "4320000\n",
                        "-19\n",
                        "5000000\n",
                        "1500000\n",
                        "2\n",
                        "1\n",
                        "700000\n",
                        "1500000\n",
                        "5000000\n",
                    ),
                )
            }
            val newer = acquiredSnapshot {
                accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
                capturedAtMillis = 200
                sysfsLabels.addAll(listOf("usb/current_max", "usb/type"))
                sysfsValues.addAll(listOf("1000000\n", "USB\n"))
            }
            val snapshots = listOf(older, newer)
            val charging = deviceDiagnosticGroups(snapshots, charging = true).flatMap { it.rows }
            assertTrue(charging.all { it.label != 0 })
            assertTrue(
                charging.none {
                    it.rawKey in setOf(
                        "Charger voltage",
                        "ChargerTechnology",
                        "PhoneTemp",
                        "usb/voltage_now",
                        "battery/charge_enabled",
                    )
                },
            )
            val current = charging.single { it.rawKey == "usb/current_max" }
            assertEquals(R.string.diag_field_max_charging_current, current.label)
            assertEquals("1000\u00A0mA", current.value)
            assertEquals("1000000\n", current.rawValue)
            assertEquals("Root", current.accessMethod)
            assertEquals(200L, current.observedAtMillis)
            assertEquals("/sys/class/power_supply / usb/current_max", current.source)
            assertEquals(
                R.string.yes,
                normalizedDiagnosticGroups(
                    older,
                    1,
                )[2].rows.single { it.rawKey == "fast_charging" }.valueLabel,
            )
            assertEquals(
                R.string.diag_charge_fast,
                charging.single { it.rawKey == "battery/charge_type" }.valueLabel,
            )
            assertEquals(
                R.string.health_good,
                charging.single { it.rawKey == "usb/health" }.valueLabel,
            )
            assertEquals(
                R.string.diag_supply_programmable,
                charging.single { it.rawKey == "usb/online" }.valueLabel,
            )
            assertEquals(
                "5.000\u00A0V",
                charging.single { it.rawKey == "usb/input_voltage_limit" }.value,
            )
            assertEquals(
                "1500\u00A0mA",
                charging.single { it.rawKey == "usb/input_current_limit" }.value,
            )
            assertEquals(
                R.string.diag_settled_input_current,
                charging.single { it.rawKey == "battery/input_current_max" }.label,
            )
            assertEquals(
                "700\u00A0mA",
                charging.single { it.rawKey == "battery/input_current_max" }.value,
            )
            assertEquals(
                "1500\u00A0mA",
                charging.single { it.rawKey == "battery/input_current_limit" }.value,
            )
            assertEquals(
                "5.000\u00A0V",
                charging.single { it.rawKey == "battery/input_voltage_limit" }.value,
            )
            assertTrue(charging.none { it.rawKey == "battery/health" })
            val battery = deviceDiagnosticGroups(snapshots, charging = false).flatMap { it.rows }
            assertTrue(battery.all { it.label != 0 })
            assertTrue(
                battery.none {
                    it.rawKey in setOf(
                        "PhoneTemp",
                        "battery/charge_now",
                        "bms/charge_now",
                        "bms/charge_now_raw",
                        "battery/voltage_max",
                        "usb/health",
                    )
                },
            )
            assertTrue(battery.none { it.label == R.string.diag_battery_technology })
            assertEquals(
                "Li-ion",
                mergedDiagnosticGroups(snapshots, 1).flatMap { it.rows }
                    .single { it.rawKey == "technology" }.value,
            )
            assertEquals(
                "4.320\u00A0V",
                battery.single { it.rawKey == "battery/voltage_max_design" }.value,
            )
            assertEquals(
                R.string.health_good,
                battery.single { it.rawKey == "battery/health" }.valueLabel,
            )
            assertNull(older.chargingPolicy)
            assertNull(older.chargeCounterUah)
            assertEquals(0L, older.maxChargingVoltageUv)
            val raw = rawDiagnosticGroups(older).flatMap { it.rows }
            assertEquals("4310", raw.single { it.rawKey == "Charger voltage" }.value)
            assertEquals("2571662\n", raw.single { it.rawKey == "bms/charge_now_raw" }.value)
            assertEquals("-19\n", raw.single { it.rawKey == "usb/voltage_now" }.value)
            assertTrue(deviceDiagnosticGroups(emptyList(), charging = true).isEmpty())
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun `Android status and profile code five are independent of any vendor vote`() {
        val snapshot = acquiredSnapshot {
            chargingState = "5"
            chargingPolicy = "5"
            fieldSources["charging_state"] = "ACTION_BATTERY_CHANGED / status"
            fieldSources["charging_policy"] = "dumpsys battery / Charging policy"
        }
        fun row(key: String) = normalizedDiagnosticGroups(snapshot, 1).flatMap { it.rows }.single { it.rawKey == key }

        val status = row("charging_state")
        snapshot.fieldSources["charging_state"] = "ACTION_BATTERY_CHANGED / android.os.extra.CHARGING_STATUS"
        val profile = row("charging_state")
        assertTrue(status.valueLabel != 0 && profile.valueLabel != 0 && status.valueLabel != profile.valueLabel)
        assertEquals(0, row("charging_policy").valueLabel)
        assertEquals("5", row("charging_policy").rawValue)
        snapshot.fieldSources["charging_policy"] = "BatteryManager / BATTERY_PROPERTY_CHARGING_POLICY"
        snapshot.chargingPolicy = "force_full_charge"
        val framework = row("charging_policy")
        assertTrue(framework.valueLabel != 0 && framework.valueLabel != profile.valueLabel)
        assertEquals("force_full_charge", framework.rawValue)
    }

    @Test
    fun `charging enums are localized using their original source schema`() {
        val snapshot = acquiredSnapshot {
            chargingState = "2"
            chargingPolicy = "2"
            capacityLevel = "3"
            fieldSources["charging_state"] = "dumpsys battery / Charging state"
            fieldSources["charging_policy"] = "dumpsys battery / Charging policy"
        }

        fun row(key: String) = normalizedDiagnosticGroups(snapshot, 1)[2].rows.single { it.rawKey == key }
        assertEquals(R.string.diag_charging_too_cold, row("charging_state").valueLabel)
        assertEquals(R.string.diag_charge_long_life, row("charging_policy").valueLabel)
        snapshot.chargingPolicy = "4"
        assertEquals(R.string.diag_charge_long_life, row("charging_policy").valueLabel)
        assertEquals(R.string.normal, row("capacity_level").valueLabel)
        assertEquals(
            "Zbyt niska temperatura",
            formattedDiagnosticValue(row("charging_state")) { "Zbyt niska temperatura" },
        )
        assertEquals("2", row("charging_state").rawValue)
        snapshot.fieldSources["charging_state"] =
            "ACTION_BATTERY_CHANGED / android.os.extra.CHARGING_STATUS"
        assertEquals(R.string.diag_charging_too_cold, row("charging_state").valueLabel)
        for (unsupported in listOf("-1", "6", "vendor_code_31")) {
            snapshot.chargingState = unsupported
            assertNull(formattedDiagnosticValue(row("charging_state")) { it.toString() })
            assertEquals(unsupported, row("charging_state").rawValue)
        }
        snapshot.chargingState = "2"
        snapshot.fieldSources["charging_state"] = "ACTION_BATTERY_CHANGED / status"
        assertEquals(R.string.status_charging, row("charging_state").valueLabel)
        snapshot.fieldSources["charging_state"] = "/sys/class/power_supply/battery/status"
        snapshot.chargingState = "Discharging\n"
        assertEquals(R.string.status_discharging, row("charging_state").valueLabel)
        snapshot.fieldSources["charging_policy"] =
            "BatteryManager / BATTERY_PROPERTY_CHARGING_POLICY"
        snapshot.chargingPolicy = "adaptive_aon"
        assertEquals(R.string.diag_policy_fixed_target, row("charging_policy").valueLabel)
        snapshot.chargingState = "vendor_code_31"
        assertNull(formattedDiagnosticValue(row("charging_state")) { it.toString() })
        assertEquals("vendor_code_31", row("charging_state").rawValue)
        val newer = acquiredSnapshot {
            capturedAtMillis = 100
            chargingState = "Full"
            fieldSources["charging_state"] = "/sys/class/power_supply/battery/status"
        }
        val merged = mergedDiagnosticGroups(listOf(snapshot, newer), 1)[2]
        assertEquals(
            R.string.status_fully_charged,
            merged.rows.single { it.rawKey == "charging_state" }.valueLabel,
        )
        assertTrue(diagnosticGroupSources(merged).contains("/sys/class/power_supply"))
    }

    @Test
    fun `inconsistent learned capacity remains visible without a misleading health estimate`() {
        val snapshot = acquiredSnapshot {
            fullChargeUah = 18772000
            designChargeUah = 3292000
            fieldSources["charge_full"] = "/sys/class/power_supply/bms/charge_full"
            fieldSources["charge_full_design"] = "/sys/class/power_supply/bms/charge_full_design"
        }
        assertTrue(inconsistentCapacities(normalizedDiagnosticGroups(snapshot, 1)[1]))
        assertNull(capacityHealth(snapshot))
        val rows = normalizedDiagnosticGroups(snapshot, 1)[1].rows
        assertEquals("18772000", rows.single { it.rawKey == "charge_full" }.rawValue)
        assertEquals("3292000", rows.single { it.rawKey == "charge_full_design" }.rawValue)
        snapshot.fullChargeUah = 3000000
        assertFalse(inconsistentCapacities(normalizedDiagnosticGroups(snapshot, 1)[1]))
        assertEquals(3000000 * 100.0 / 3292000, capacityHealth(snapshot)!!, 0.0)
    }

    @Test
    fun `merged health uses coherent capacities and power follows displayed voltage and current`() {
        val older = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            capturedAtMillis = 100
            fullChargeUah = 3000000
            designChargeUah = 4000000
            currentNowUa = 900000
            serviceLabels.add("voltage")
            serviceValues.add("5000")
            fieldSources["charge_full"] = "/sys/class/power_supply/bms/charge_full"
            fieldSources["charge_full_design"] = "/sys/class/power_supply/bms/charge_full_design"
        }
        val newer = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            capturedAtMillis = 200
            fullChargeUah = 18772000
            designChargeUah = 3292000
            currentNowUa = 500000
            fieldSources.putAll(older.fieldSources)
        }
        val merged = mergedDiagnosticGroups(listOf(older, newer), 1)
        assertNull(merged[1].rows.single { it.rawKey == "estimated_health" }.value)
        assertTrue(inconsistentCapacities(merged[1]))
        assertEquals("500000", merged[0].rows.single { it.rawKey == "current_now" }.rawValue)
        val power = merged[0].rows.single { it.rawKey == "battery_power" }
        assertEquals("2.5", power.rawValue)
        assertEquals(100L, power.observedAtMillis)
        assertTrue(power.source.contains("voltage"))
        assertTrue(power.source.contains("current_now"))
        newer.fullChargeUah = 3000000
        newer.designChargeUah = 4000000
        val corrected = mergedDiagnosticGroups(listOf(older, newer), 1)
        assertFalse(inconsistentCapacities(corrected[1]))
        assertEquals("75.0", corrected[1].rows.single { it.rawKey == "estimated_health" }.rawValue)
        older.accessMethod = "Android"
        val mixedGroup = mergedDiagnosticGroups(listOf(older, newer), 1)[0]
        val mixed = mixedGroup.rows.single { it.rawKey == "battery_power" }
        assertEquals("2.5", mixed.rawValue)
        assertEquals("Android · Root", mixed.accessMethod)
        assertEquals(
            "dumpsys battery (Root) · ACTION_BATTERY_CHANGED (Android)",
            diagnosticGroupSources(mixedGroup),
        )
    }

    @Test
    fun `missing normalized readings explain their requirements while available and raw details stay unchanged`() {
        val row = DiagnosticRow(
            R.string.diag_field_current_average,
            "current_average",
            null,
            null,
            "µA",
            "",
            42L,
            "Android",
        )
        val explanations = mapOf(
            "current_average" to R.string.diag_missing_average,
            "estimated_health" to R.string.diag_missing_estimated_health,
            "charge_time_remaining" to R.string.diag_missing_charge_time,
            "battery_power" to R.string.battery_power_explanation,
        )
        explanations.forEach { (key, expected) ->
            val missing = row.copy(rawKey = key)
            assertEquals(expected, missingDiagnosticExplanation(missing, null))
            assertEquals(0, missingDiagnosticExplanation(missing.copy(value = "0"), "0"))
            assertEquals(0, missingDiagnosticExplanation(missing.copy(label = 0), null))
        }
        assertEquals(0, missingDiagnosticExplanation(row.copy(rawKey = "energy_counter"), null))
    }

    @Test
    fun `completion and cached redisplay do not invent measurement times`() {
        val snapshot = AdvancedBatterySnapshot().apply {
            accessMethod = "Android"
            capturedAtMillis = 900
            currentNowUa = -500000
            fieldSources["current_now"] = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW"
        }

        fun reading() = normalizedDiagnosticGroups(
            snapshot,
            1,
        ).first().rows.single { it.rawKey == "current_now" }
        assertEquals(0L, reading().observedAtMillis)
        assertNull(reading().observedElapsedMillis)
        snapshot.sourceReadTimes[fieldSource(snapshot)] = BatteryMeasurementTime(100, 10)
        assertEquals(100L, reading().observedAtMillis)
        snapshot.capturedAtMillis = 1200
        assertEquals(100L, reading().observedAtMillis)
        snapshot.sourceReadTimes[fieldSource(snapshot)] = BatteryMeasurementTime(80, 20)
        assertEquals(80L, reading().observedAtMillis)
        assertEquals(20L, reading().observedElapsedMillis)
        snapshot.currentNowUa = null
        assertEquals(0L, reading().observedAtMillis)
    }

    @Test
    fun `merged readings use monotonic acquisition ordering across wall clock rollback`() {
        fun observed(current: Long, wall: Long, elapsed: Long) = AdvancedBatterySnapshot().apply {
            accessMethod = "Android"
            capturedAtMillis = wall + 1000
            currentNowUa = current
            fieldSources["current_now"] = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW"
            sourceReadTimes[fieldSource(this)] = BatteryMeasurementTime(wall, elapsed)
        }

        val beforeClockChange = observed(-500000, 500, 10)
        val afterClockChange = observed(-600000, 100, 20)
        val row = mergedDiagnosticGroups(
            listOf(beforeClockChange, afterClockChange),
            1,
        ).first().rows.single { it.rawKey == "current_now" }
        assertEquals("-600000", row.rawValue)
        assertEquals(100L, row.observedAtMillis)
        assertEquals(20L, row.observedElapsedMillis)
    }

    @Test
    fun `power uses the older required acquisition and unknown legacy inputs remain unknown`() {
        val voltage = AdvancedBatterySnapshot().apply {
            accessMethod = "Android"
            capturedAtMillis = 3000
            serviceLabels.add("voltage")
            serviceValues.add("4000")
            sourceReadTimes["ACTION_BATTERY_CHANGED / voltage"] = BatteryMeasurementTime(500, 10)
        }
        val current = AdvancedBatterySnapshot().apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            capturedAtMillis = 4000
            currentNowUa = -500000
            fieldSources["current_now"] = "/sys/class/power_supply/battery/current_now"
            sourceReadTimes[fieldSource(this)] = BatteryMeasurementTime(100, 20)
        }

        fun power() = mergedDiagnosticGroups(
            listOf(voltage, current),
            1,
        ).first().rows.single { it.rawKey == "battery_power" }
        assertEquals("-2.0", power().rawValue)
        assertEquals(500L, power().observedAtMillis)
        assertEquals(10L, power().observedElapsedMillis)
        current.sourceReadTimes[fieldSource(current)] = BatteryMeasurementTime(100, 5)
        assertEquals(100L, power().observedAtMillis)
        assertEquals(5L, power().observedElapsedMillis)
        current.sourceReadTimes[fieldSource(current)] = BatteryMeasurementTime(100)
        assertEquals(0L, power().observedAtMillis)
        assertNull(power().observedElapsedMillis)
        current.sourceReadTimes.clear()
        assertEquals("-2.0", power().rawValue)
        assertEquals(0L, power().observedAtMillis)
    }

    @Test
    fun `raw display separators do not change canonical acquisition lookup`() {
        val snapshot = AdvancedBatterySnapshot().apply {
            capturedAtMillis = 999
            sysfsLabels.add("battery/current_now")
            sysfsValues.add("-500000")
            sourceReadTimes["/sys/class/power_supply/battery/current_now"] =
                BatteryMeasurementTime(50, 5)
        }
        val raw = rawDiagnosticGroups(snapshot).flatMap { it.rows }.single()
        assertEquals("/sys/class/power_supply / battery/current_now", raw.source)
        assertEquals(50L, raw.observedAtMillis)
        assertEquals(5L, raw.observedElapsedMillis)
    }

    @Test
    fun `missing reading keeps completed attempt time without inventing a measurement or source`() {
        val snapshot = AdvancedBatterySnapshot().apply {
            recordCheck(
                "BatteryManager / BATTERY_PROPERTY_CURRENT_AVERAGE",
                listOf("current_average"),
                BatteryMeasurementTime(500, 10),
                failed = false,
            )
        }
        val cache = DiagnosticsProjectionCache()
        val row = cache.groups(
            listOf(snapshot),
            DiagnosticsFormat(1, false, Locale.US),
            DiagnosticsTab.BATTERY,
        ).flatMap { it.rows }.single { it.rawKey == "current_average" }
        assertNull(row.rawValue)
        assertEquals("", row.source)
        assertEquals(0L, row.observedAtMillis)
        assertEquals(500L, row.checkedAtMillis)
        assertEquals(10L, row.checkedElapsedMillis)
        assertFalse(row.checkFailed)
        val untouched = normalizedDiagnosticGroups(AdvancedBatterySnapshot(), 1).flatMap { it.rows }
            .single { it.rawKey == "current_average" }
        assertEquals(0L, untouched.checkedAtMillis)
    }

    @Test
    fun `failed newer attempts preserve older successful measurement time through retention and merging`() {
        val previous = AdvancedBatterySnapshot().apply {
            accessMethod = "Android"
            currentAverageUa = -300000
            fieldSources["current_average"] = "BatteryManager / BATTERY_PROPERTY_CURRENT_AVERAGE"
            sourceReadTimes[fieldSources.getValue("current_average")] =
                BatteryMeasurementTime(500, 10)
            recordCheck(
                fieldSources.getValue("current_average"),
                listOf("current_average"),
                BatteryMeasurementTime(500, 10),
                false,
            )
        }
        val failed = AdvancedBatterySnapshot().apply {
            accessMethod = "Android"
            recordCheck(
                "BatteryManager / BATTERY_PROPERTY_CURRENT_AVERAGE",
                listOf("current_average"),
                BatteryMeasurementTime(100, 20),
                true,
            )
        }
        val groups = mergedDiagnosticGroups(listOf(previous, failed), 1)
        val merged = groups.flatMap { it.rows }.single { it.rawKey == "current_average" }
        val report = diagnosticReport(groups, { it.toString() }, includeRaw = false)
        assertTrue("observed_at=500;" in report)
        assertTrue("checked_at=100; check=failed; retained=true" in report)
        assertEquals("-300000", merged.rawValue)
        assertEquals(500L, merged.observedAtMillis)
        assertEquals(10L, merged.observedElapsedMillis)
        assertEquals(100L, merged.checkedAtMillis)
        assertEquals(20L, merged.checkedElapsedMillis)
        assertTrue(merged.checkFailed)
        assertTrue(merged.retained)
        val retained = failed.retainFailedReadingsFrom(previous)
        val projected = normalizedDiagnosticGroups(retained, 1).flatMap { it.rows }
            .single { it.rawKey == "current_average" }
        assertEquals(merged, projected)
        val unsupported = AdvancedBatterySnapshot().apply {
            recordCheck(
                "BatteryManager / BATTERY_PROPERTY_CURRENT_AVERAGE",
                listOf("current_average"),
                BatteryMeasurementTime(600, 30),
                failed = false,
                unsupported = true,
            )
            recordCheck(
                "/sys/class/power_supply/battery/current_avg",
                listOf("current_average"),
                BatteryMeasurementTime(601, 31),
                failed = true,
            )
        }.retainFailedReadingsFrom(previous)
        assertNull(unsupported.currentAverageUa)
    }

    @Test
    fun `derived values retain coherent measurements while reporting a later failed input check`() {
        val success = AdvancedBatterySnapshot().apply {
            accessMethod = "Android"
            currentNowUa = -500000
            fullChargeUah = 3000000
            designChargeUah = 4000000
            serviceLabels.add("voltage")
            serviceValues.add("4000")
            fieldSources["current_now"] = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW"
            fieldSources["charge_full"] = "/sys/class/power_supply/battery/charge_full"
            fieldSources["charge_full_design"] =
                "/sys/class/power_supply/battery/charge_full_design"
            fieldSources.forEach { (field, source) ->
                sourceReadTimes[source] = BatteryMeasurementTime(100, 10)
                recordCheck(source, listOf(field), BatteryMeasurementTime(100, 10), false)
            }
            sourceReadTimes["ACTION_BATTERY_CHANGED / voltage"] = BatteryMeasurementTime(90, 9)
            recordCheck(
                "ACTION_BATTERY_CHANGED / voltage",
                listOf("voltage"),
                BatteryMeasurementTime(90, 9),
                false,
            )
        }
        val failed = AdvancedBatterySnapshot().apply {
            listOf("current_now", "charge_full").forEach { field ->
                recordCheck(
                    success.fieldSources.getValue(field),
                    listOf(field),
                    BatteryMeasurementTime(200, 20),
                    true,
                )
            }
        }
        val initial = normalizedDiagnosticGroups(success, 1).flatMap { it.rows }
        assertEquals(100L, initial.single { it.rawKey == "battery_power" }.checkedAtMillis)
        assertEquals(100L, initial.single { it.rawKey == "estimated_health" }.checkedAtMillis)
        val rows = mergedDiagnosticGroups(listOf(success, failed), 1).flatMap { it.rows }
        val power = rows.single { it.rawKey == "battery_power" }
        assertEquals("-2.0", power.rawValue)
        assertEquals(90L, power.observedAtMillis)
        val health = rows.single { it.rawKey == "estimated_health" }
        assertEquals("75.0", health.rawValue)
        assertEquals(100L, health.observedAtMillis)
        for ((_, _, _, _, _, _, _, _, _, _, checkedAtMillis, _, checkFailed, retained) in listOf(
            power,
            health,
        )) {
            assertEquals(200L, checkedAtMillis)
            assertTrue(checkFailed)
            assertTrue(retained)
        }
    }

    @Test
    fun `mixed-source power reports a retained input check rather than a different input or source`() {
        val voltage = acquiredSnapshot {
            accessMethod = "Android"
            capturedAtMillis = 300
            serviceLabels.add("voltage")
            serviceValues.add("4000")
        }
        val source = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW"
        val earlierCurrent = acquiredSnapshot {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            capturedAtMillis = 100
            currentNowUa = -500000
            fieldSources["current_now"] = source
        }
        val current = AdvancedBatterySnapshot().apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            recordCheck(source, listOf("current_now"), BatteryMeasurementTime(200, 200), true)
        }.retainFailedReadingsFrom(earlierCurrent)
        val unrelated = AdvancedBatterySnapshot().apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
            recordCheck(source, listOf("current_now"), BatteryMeasurementTime(400, 400), true)
        }
        val rows =
            mergedDiagnosticGroups(listOf(voltage, current, unrelated), 1).flatMap { it.rows }
                .associateBy { it.rawKey }
        val power = rows.getValue("battery_power")
        assertEquals("-2.0", power.rawValue)
        assertEquals("Android · Root", power.accessMethod)
        assertEquals(100L, power.observedAtMillis)
        assertEquals(200L, power.checkedAtMillis)
        assertTrue(power.checkFailed && power.retained)
        assertFalse(rows.getValue("voltage").checkFailed)
    }

    private fun fieldSource(snapshot: AdvancedBatterySnapshot) = snapshot.fieldSources.getValue("current_now")

    private fun acquiredSnapshot(configure: AdvancedBatterySnapshot.() -> Unit): AdvancedBatterySnapshot =
        AdvancedBatterySnapshot().apply(configure)
            .also { stampAcquisitionTimes(it, it.capturedAtMillis) }

    private fun stampAcquisitionTimes(snapshot: AdvancedBatterySnapshot, time: Long) {
        if (time <= 0) return
        val service =
            if (snapshot.accessMethod == "Android") "ACTION_BATTERY_CHANGED" else "dumpsys battery"
        val fields = listOf(
            "charge_counter",
            "current_now",
            "current_average",
            "energy_counter",
            "cycle_count",
            "capacity",
            "state_of_health",
            "charge_full",
            "charge_full_design",
            "charge_time_remaining",
            "max_charging_current",
            "max_charging_voltage",
            "charging_policy",
            "charging_state",
            "capacity_level",
        )
        val fallback =
            if (snapshot.accessMethod == "Android") "BatteryManager" else "dumpsys battery"
        val sources =
            snapshot.fieldSources.values + fields.map { "$fallback / $it" } +
                snapshot.serviceLabels.map { "$service / $it" } +
                snapshot.sysfsLabels.map { "/sys/class/power_supply/$it" } +
                snapshot.metadataLabels.map {
                    if (it.startsWith("cmd battery ")) it else "BatteryManager / $it"
                }
        sources.forEach { source ->
            snapshot.sourceReadTimes[source] = BatteryMeasurementTime(time, time)
        }
    }
}
