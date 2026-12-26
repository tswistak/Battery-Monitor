/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.analysis

import android.Manifest
import android.app.Application
import android.database.sqlite.SQLiteDatabase
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.logs.BatteryHistorySampler
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.logs.LogResult
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.ui.analysis.EnergyGap
import codes.swistak.batterymonitor.ui.analysis.loadAnalysis
import codes.swistak.batterymonitor.ui.analysis.shouldRefreshSystem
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
@Config(sdk = [35], application = Application::class)
class AnalysisEnergyTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun enable(): Long {
        AppUsage.setEnabled(context, true)
        return AppUsage.consentEpoch(context).also { assertTrue(it > 0) }
    }

    private fun sample(multiplier: Double, epoch: Long = 1L) = PowerReport(
        epoch,
        "Shizuku",
        10 * multiplier,
        mapOf(10012 to UidPower(8 * multiplier, 5 * multiplier, 3 * multiplier)),
        mapOf("cpu" to 4 * multiplier),
    )

    @Test
    fun `withheld consent prevents reading and revocation discards in-flight results`() {
        AnalysisEnergy.collect(context, System.currentTimeMillis()) {
            throw AssertionError("Unexpected privileged read")
        }
        val start = enable()
        AnalysisEnergy.collect(context, start) {
            AppUsage.setEnabled(context, false)
            sample(10.0)
        }
        assertNull(AnalysisEnergy.lastReading(context))
    }

    @Test
    fun `only entering System with a stale reading in an active period requests a new sample`() {
        val start = enable()
        val previous = PrivilegedAccess.settings
        val apps = R.string.analysis_apps
        val system = R.string.analysis_system
        try {
            PrivilegedAccess.setEnabled(PrivilegedAccessSettings(shizuku = true))
            AnalysisEnergy.collect(context, start) { sample(1.0) }
            val now = start + 60_000
            val first = loadAnalysis(context, "1h", null, start, false)
            assertFalse(shouldRefreshSystem(apps, system, first, now - 1))
            assertTrue(shouldRefreshSystem(apps, system, first, now))
            assertFalse(shouldRefreshSystem(system, system, first, now))
            assertFalse(shouldRefreshSystem(system, apps, first, now))
            assertFalse(shouldRefreshSystem(apps, system, loadAnalysis(context, "1h", null, now, true), now))
            val closed = loadAnalysis(context, "custom", HistoryRangeState(start - 100, start), now, false)
            assertFalse(shouldRefreshSystem(apps, system, closed, now))
            assertNull(closed.energyStatus)
            AnalysisEnergy.collect(context, now) { sample(2.0) }
            AnalysisEnergy.collect(context, now + 1) { null }
            val failed = loadAnalysis(context, "1h", null, now + 2, false)
            assertEquals(now, failed.energyStatus?.lastSuccess)
            assertEquals(EnergyGap.UNAVAILABLE, failed.energyGap)
            assertEquals(now, failed.energy?.end)
            assertFalse(shouldRefreshSystem(apps, system, failed, now + 2))
            AppUsage.setEnabled(context, false)
            val disabled = loadAnalysis(context, "1h", null, now + 2, false)
            assertFalse(shouldRefreshSystem(apps, system, disabled, now + 120_000))
        } finally {
            PrivilegedAccess.setEnabled(previous)
        }
    }

    @Test
    fun `unsuccessful attempts preserve the last success but break continuity and reject delayed replies`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { null }
        val first = requireNotNull(AnalysisEnergy.status(context))
        assertEquals(EnergyIssue.UNAVAILABLE, first.issue)
        assertNull(first.lastSuccess)

        AnalysisEnergy.collect(context, start + 10) { sample(1.0) }
        AnalysisEnergy.collect(context, start + 20) { throw SecurityException("Access denied") }
        assertEquals(EnergyIssue.ACCESS, AnalysisEnergy.status(context)?.issue)
        AnalysisEnergy.collect(context, start + 30) { error("Unavailable") }
        AnalysisEnergy.collect(context, start + 25) { sample(2.0) }
        val failure = requireNotNull(AnalysisEnergy.status(context))
        assertEquals(start + 30, failure.time)
        assertEquals(start + 10, failure.lastSuccess)
        assertEquals(EnergyIssue.UNAVAILABLE, failure.issue)
        assertNull(failure.estimate)
        assertNull(AnalysisEnergy.lastReading(context))

        AnalysisEnergy.collect(context, start + 40) { sample(3.0) }
        AnalysisEnergy.collect(context, start + 35) { null }
        val recovered = requireNotNull(AnalysisEnergy.lastReading(context))
        assertEquals(start + 40, recovered.lastSuccess)
        assertNull(recovered.issue)
        assertNull(recovered.estimate)
        assertNull(AnalysisEnergy.report(context, start, start + 40))
    }

    @Test
    fun `source changes and Android resets start fresh baselines with distinct reasons`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { sample(1.0) }
        AnalysisEnergy.collect(context, start + 10) { sample(2.0).copy(source = "ADB") }
        val changed = requireNotNull(AnalysisEnergy.lastReading(context))
        assertEquals(EnergyIssue.SOURCE_CHANGED, changed.issue)
        assertEquals(start + 10, changed.lastSuccess)
        assertNull(changed.estimate)

        AnalysisEnergy.collect(context, start + 20) { sample(1.0, epoch = 5L).copy(source = "ADB") }
        val reset = requireNotNull(AnalysisEnergy.lastReading(context))
        assertEquals(EnergyIssue.RESET, reset.issue)
        assertNull(reset.estimate)
        AnalysisEnergy.collect(context, start + 30) { sample(2.0, epoch = 5L).copy(source = "ADB") }
        val success = requireNotNull(AnalysisEnergy.status(context))
        assertNull(success.issue)
        assertTrue(success.hasBothBreakdowns)
        assertEquals(10L, requireNotNull(AnalysisEnergy.report(context, start, start + 30)).coveredMillis)
    }

    @Test
    fun `new consent cannot inherit an earlier success or a pending failure`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { sample(1.0) }
        AnalysisEnergy.collect(context, start + 10) {
            AppUsage.setEnabled(context, false)
            enable()
            null
        }
        assertNull(AnalysisEnergy.status(context))
        AnalysisEnergy.collect(context, AppUsage.consentEpoch(context) + 20) { null }
        assertNull(requireNotNull(AnalysisEnergy.status(context)).lastSuccess)
        AppUsage.clear(context)
        assertNull(AnalysisEnergy.status(context))
    }

    @Test
    fun `version one keeps the last successful baseline and historical intervals after upgrade`() {
        val start = enable()
        val file = context.noBackupFilesDir.resolve("analysis-energy.db")
        val reading = """{"start":1,"source":"Shizuku","total":10.0,"uids":[],"components":{"cpu":4.0}}"""
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE baseline (id INTEGER PRIMARY KEY, consent INTEGER, time INTEGER, reading TEXT)")
            db.execSQL("CREATE TABLE intervals (start INTEGER NOT NULL, end INTEGER PRIMARY KEY, delta TEXT NOT NULL)")
            db.execSQL("INSERT INTO baseline VALUES (1, ?, ?, ?)", arrayOf<Any>(start, start + 10, reading))
            db.execSQL("INSERT INTO intervals VALUES (?, ?, ?)", arrayOf<Any>(start, start + 10, reading))
            db.version = 1
        }
        val migrated = requireNotNull(AnalysisEnergy.status(context))
        assertEquals(start + 10, migrated.lastSuccess)
        assertNull(migrated.issue)
        assertEquals(10.0, requireNotNull(migrated.estimate?.totalMah), 0.001)
        assertFalse(requireNotNull(migrated.estimate).partial)
        assertTrue(requireNotNull(migrated.estimate).durationsMillis.isEmpty())
        AnalysisEnergy.collect(context, start + 20) { sample(2.0).copy(durationsMillis = mapOf("cpu" to 500L)) }
        assertTrue(requireNotNull(AnalysisEnergy.status(context)?.estimate).durationsMillis.isEmpty())
        val result = requireNotNull(AnalysisEnergy.report(context, start, start + 20))
        assertEquals(20L, result.coveredMillis)
        assertEquals(20.0, requireNotNull(result.totalMah), 0.001)
        AnalysisEnergy.collect(context, start + 30) { sample(3.0).copy(durationsMillis = mapOf("cpu" to 508L)) }
        val recent = requireNotNull(AnalysisEnergy.report(context, start + 20, start + 30))
        assertEquals(mapOf("cpu" to 8L), recent.durationsMillis)
        assertTrue(requireNotNull(AnalysisEnergy.report(context, start, start + 30)).durationsMillis.isEmpty())
    }

    @Test
    fun `only components timed throughout all included intervals show a duration`() {
        val start = enable()
        fun reading(value: Double, vararg times: Pair<String, Long>) = sample(value).copy(
            components = mapOf("cpu" to value, "wifi" to value, "GPU" to value),
            durationsMillis = mapOf(*times),
        )
        AnalysisEnergy.collect(context, start) { reading(1.0, "cpu" to 100L, "wifi" to 50L) }
        AnalysisEnergy.collect(context, start + 100) { reading(2.0, "cpu" to 150L, "wifi" to 60L, "GPU" to 200L) }
        AnalysisEnergy.collect(context, start + 200) { reading(3.0, "cpu" to 250L, "GPU" to 250L) }

        val first = requireNotNull(AnalysisEnergy.report(context, start, start + 100))
        val second = requireNotNull(AnalysisEnergy.report(context, start + 100, start + 200))
        val both = requireNotNull(AnalysisEnergy.report(context, start, start + 200))
        assertEquals(mapOf("cpu" to 50L, "wifi" to 10L), first.durationsMillis)
        assertEquals(mapOf("cpu" to 100L, "GPU" to 50L), second.durationsMillis)
        assertEquals(mapOf("cpu" to 150L), both.durationsMillis)
        assertEquals(mapOf("cpu" to 2.0, "wifi" to 2.0, "GPU" to 2.0), both.components)
    }

    @Test
    fun `a missing system estimate distinguishes permission gaps from missing or incomplete readings`() {
        val beforeConsent = System.currentTimeMillis()
        assertEquals(EnergyGap.RECORDING, loadAnalysis(context, "1h", null, beforeConsent, false).energyGap)
        val start = enable()
        val now = start + 1_000
        val period = HistoryRangeState(start, now)
        fun gap(range: HistoryRangeState = period, refreshing: Boolean = false) =
            loadAnalysis(context, "custom", range, now, refreshing).energyGap

        val grants = shadowOf(context)
        val previous = PrivilegedAccess.settings
        try {
            PrivilegedAccess.setEnabled(PrivilegedAccessSettings(adb = true))
            grants.grantPermissions(Manifest.permission.DUMP)
            grants.denyPermissions(Manifest.permission.PACKAGE_USAGE_STATS)
            assertEquals(EnergyGap.ACCESS, gap())
            grants.grantPermissions(Manifest.permission.PACKAGE_USAGE_STATS)
            assertEquals(EnergyGap.CHECKING, gap(refreshing = true))
            assertEquals(EnergyGap.UNAVAILABLE, gap())
            AnalysisEnergy.collect(context, start) { sample(1.0) }
            assertEquals(EnergyGap.WAITING, gap())
            val first = HistoryRangeState(start - 100, start)
            assertEquals(EnergyGap.WAITING, loadAnalysis(context, "custom", first, start, false).energyGap)
            assertEquals(EnergyGap.PERIOD, gap(first))
            AnalysisEnergy.collect(context, now) { sample(2.0) }
            assertNull(gap())
            AppUsage.setEnabled(context, false)
            assertNull(gap())
        } finally {
            PrivilegedAccess.setEnabled(previous)
        }
    }

    @Test
    fun `only complete intervals count and component totals are separate from assigned drain`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { sample(10.0) }
        val baseline = requireNotNull(AnalysisEnergy.lastReading(context))
        assertEquals(start, baseline.time)
        assertNull(baseline.estimate)
        assertNull(AnalysisEnergy.report(context, start, start + 300))
        AnalysisEnergy.collect(context, start + 100) { sample(11.0) }
        AnalysisEnergy.collect(context, start + 200) { sample(12.0) }

        val latest = requireNotNull(AnalysisEnergy.lastReading(context))
        assertTrue(latest.hasBothBreakdowns)
        assertEquals(sample(1.0), latest.estimate)
        val report = requireNotNull(AnalysisEnergy.report(context, start, start + 200))
        assertFalse(report.partial)
        assertEquals(20.0, requireNotNull(report.totalMah), 0.0001)
        assertEquals(mapOf(10012 to UidPower(16.0, 10.0, 6.0)), report.uids)
        assertEquals(4.0, requireNotNull(report.unattributedMah), 0.0001)
        assertEquals(8.0, report.components.getValue("cpu"), 0.0001)
        val clipped = requireNotNull(AnalysisEnergy.report(context, start + 1, start + 200))
        assertTrue(clipped.partial)
        assertEquals(100L, clipped.coveredMillis)
        assertEquals(start + 100, clipped.start)
        assertEquals(10.0, requireNotNull(clipped.totalMah), 0.0001)
        assertNull(AnalysisEnergy.report(context, start + 1, start + 199))
    }

    @Test
    fun `idle samples preserve state breakdown and an omitted zero baseline allows a new app`() {
        val start = enable()
        val idle = sample(0.0).copy(uids = emptyMap(), components = emptyMap(), omitsZeroRows = true)
        val active = sample(1.0).copy(omitsZeroRows = true)
        AnalysisEnergy.collect(context, start) { idle }
        AnalysisEnergy.collect(context, start + 100) { active }
        AnalysisEnergy.collect(context, start + 200) { active }
        val result = requireNotNull(AnalysisEnergy.report(context, start, start + 200))
        assertEquals(active.uids, result.uids)
        assertEquals(active.components, result.components)
        assertEquals(2.0, requireNotNull(result.unattributedMah), 0.0001)
        assertFalse(result.partial)
    }

    @Test
    fun `missing device totals keep UID estimates but leave unassigned energy unknown`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { sample(1.0) }
        AnalysisEnergy.collect(context, start + 100) { sample(2.0) }
        AnalysisEnergy.collect(context, start + 200) { sample(3.0).copy(totalMah = null) }
        assertFalse(requireNotNull(AnalysisEnergy.lastReading(context)).hasBothBreakdowns)
        val result = requireNotNull(AnalysisEnergy.report(context, start, start + 200))
        assertEquals(16.0, result.uids.getValue(10012).totalMah, 0.0001)
        assertTrue(result.partial)
        assertNull(result.totalMah)
        assertNull(result.unattributedMah)
    }

    @Test
    fun `a stored UID gap affects exactly two adjacent intervals`() {
        val start = enable()
        fun reading(n: Int): PowerReport {
            val base = sample(n.toDouble())
            return base.copy(
                omitsZeroRows = true,
                incompleteUids = n == 2,
                uids = if (n < 3) base.uids else base.uids + (10013 to UidPower(n - 2.0)),
                components = if (n < 3) base.components else base.components + ("wifi" to n - 2.0),
                durationsMillis = mapOf("cpu" to n * 10L),
            )
        }
        AnalysisEnergy.collect(context, start) { reading(1) }
        AnalysisEnergy.collect(context, start + 100) { reading(2) }
        assertTrue(requireNotNull(AnalysisEnergy.status(context)?.estimate).incompleteUids)

        AnalysisEnergy.collect(context, start + 200) { reading(3) }
        val status = requireNotNull(AnalysisEnergy.status(context))
        assertFalse(status.hasBothBreakdowns)
        val delta = requireNotNull(status.estimate)
        assertTrue(delta.incompleteUids)
        assertFalse(delta.incompleteComponents)
        assertEquals(sample(1.0).uids, delta.uids)
        assertEquals(mapOf("cpu" to 4.0, "wifi" to 1.0), delta.components)

        AnalysisEnergy.collect(context, start + 300) { reading(4) }
        assertTrue(requireNotNull(AnalysisEnergy.status(context)).hasBothBreakdowns)
        val recent = requireNotNull(AnalysisEnergy.report(context, start + 200, start + 300))
        assertFalse(recent.partial)
        assertEquals(1.0, recent.uids.getValue(10013).totalMah, 0.001)
        assertEquals(1.0, recent.unattributedMah)
        val all = requireNotNull(AnalysisEnergy.report(context, start, start + 300))
        assertTrue(all.partial)
        assertEquals(300L, all.coveredMillis)
        assertEquals(30.0, all.totalMah)
        assertEquals(mapOf("cpu" to 30L), all.durationsMillis)
        assertNull(all.unattributedMah)
    }

    @Test
    fun `component gaps preserve app estimates and suppress implicit zero component baselines`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) {
            sample(1.0).copy(omitsZeroRows = true, incompleteComponents = true, uids = emptyMap())
        }
        AnalysisEnergy.collect(context, start + 100) {
            sample(2.0).copy(
                omitsZeroRows = true,
                uids = sample(1.0).uids,
                components = mapOf("cpu" to 8.0, "wifi" to 1.0),
            )
        }
        val delta = requireNotNull(AnalysisEnergy.status(context)?.estimate)
        assertTrue(delta.incompleteComponents)
        assertFalse(delta.incompleteUids)
        val report = requireNotNull(AnalysisEnergy.report(context, start, start + 100))
        assertTrue(report.partial)
        assertEquals(mapOf("cpu" to 4.0), report.components)
        assertEquals(sample(1.0).uids, report.uids)
        assertEquals(2.0, report.unattributedMah)
    }

    @Test
    fun `zero total with increasing component counters preserves a partial breakdown`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { sample(1.0).copy(totalMah = 0.0) }
        AnalysisEnergy.collect(context, start + 100) { sample(2.0).copy(totalMah = 0.0) }
        val report = requireNotNull(AnalysisEnergy.report(context, start, start + 100))
        assertTrue(report.partial)
        assertNull(report.totalMah)
        assertNull(report.unattributedMah)
        assertEquals(sample(1.0).components, report.components)
        assertEquals(sample(1.0).uids, report.uids)
    }

    @Test
    fun `disjoint readings without totals establish a new baseline without counting coverage`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { sample(1.0).copy(totalMah = null) }
        fun reading(wifi: Double) = sample(2.0).copy(
            totalMah = null,
            uids = emptyMap(),
            components = mapOf("wifi" to wifi),
        )
        AnalysisEnergy.collect(context, start + 100) { reading(5.0) }
        assertNull(requireNotNull(AnalysisEnergy.status(context)).estimate)
        assertNull(AnalysisEnergy.report(context, start, start + 100))
        AnalysisEnergy.collect(context, start + 200) { reading(7.0) }
        val report = requireNotNull(AnalysisEnergy.report(context, start, start + 200))
        assertEquals(start + 100, report.start)
        assertEquals(100L, report.coveredMillis)
        assertEquals(mapOf("wifi" to 2.0), report.components)
        assertNull(report.totalMah)
    }

    @Test
    fun `loss of access and counter resets break continuity while valid history survives opt-out`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { sample(1.0) }
        AnalysisEnergy.collect(context, start + 100) { sample(2.0) }
        AnalysisEnergy.collect(context, start + 200) { null }
        assertNull(AnalysisEnergy.lastReading(context))
        AnalysisEnergy.collect(context, start + 150) { sample(3.0) } // Late reply from the other process.
        AnalysisEnergy.collect(context, start + 300) { sample(6.0) }
        AnalysisEnergy.collect(context, start + 400) { sample(8.0, epoch = 9000L) }
        AnalysisEnergy.collect(context, start + 500) { sample(9.0, epoch = 9000L) }
        AppUsage.setEnabled(context, false)
        assertNull(AnalysisEnergy.lastReading(context))
        AnalysisEnergy.collect(context, start + 600) { throw AssertionError("Read after opt-out") }
        val result = requireNotNull(AnalysisEnergy.report(context, start, start + 600))
        assertTrue(result.partial)
        assertEquals(200L, result.coveredMillis)
        assertEquals(20.0, requireNotNull(result.totalMah), 0.0001)
        AppUsage.clear(context)
        assertNull(AnalysisEnergy.report(context, start, start + 600))
        assertNull(AnalysisEnergy.lastReading(context))
    }

    @Test
    fun `retention applies after opt-out too`() {
        val start = enable()
        AnalysisEnergy.collect(context, start) { sample(1.0) }
        AnalysisEnergy.collect(context, start + 100) { sample(2.0) }
        AppUsage.setEnabled(context, false)
        AnalysisEnergy.collect(context, start + 31 * 86_400_000L) { throw AssertionError("Read after opt-out") }
        assertNull(AnalysisEnergy.report(context, start, start + 100))
    }

    @Test
    fun `historical channels retain their units and ignore partial samples and imported readings`() {
        val channel = PowerMonitorChannel(PowerMonitorChannel.TYPE_CONSUMER, "cpu")
        val db = LogDatabase(context)
        fun record(time: Long, charge: Int) = LogRecord(
            0,
            charge,
            time,
            null,
            null,
            powerMonitors = listOf(
                PowerMonitorObservation(channel, "sample", 3_600_000L * time / 100, time, time, 100, 3_600_000),
            ),
        )
        try {
            val sampler = BatteryHistorySampler()
            for (i in 1..3) {
                assertEquals(
                    LogResult.Inserted,
                    db.logObservation(record(i * 100L, 80 - i), i * 100L, sampler, loggingEnabled = true),
                )
            }
            db.addLogs(sequenceOf(record(400L, 76)))
        } finally {
            db.close()
        }
        val energy = AnalysisEnergy.monitors(context, 50L, 400L).single()
        assertEquals(channel, energy.channel)
        assertEquals(2.0, energy.energyMwh, 0.0001)
        assertEquals(100L, energy.start)
        assertEquals(300L, energy.end)
        assertEquals(200L, energy.coveredMillis)
    }
}
