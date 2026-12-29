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
package codes.swistak.batterymonitor.monitoring.charge

import android.app.Application
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import codes.swistak.batterymonitor.app.StartupDialogViewModel
import codes.swistak.batterymonitor.app.StartupEnvironment
import codes.swistak.batterymonitor.app.StartupPresentation
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter
import codes.swistak.batterymonitor.devicebackup.DeviceDataBackup
import codes.swistak.batterymonitor.devicebackup.DeviceDataType
import codes.swistak.batterymonitor.devicebackup.GeneralBackup
import codes.swistak.batterymonitor.devicebackup.GeneralBackupArchive
import codes.swistak.batterymonitor.devicebackup.GeneralBackupDataType
import codes.swistak.batterymonitor.devicebackup.LogImportMode
import codes.swistak.batterymonitor.logs.AutoLogExportProvider
import codes.swistak.batterymonitor.logs.BatteryHistorySampler
import codes.swistak.batterymonitor.logs.HistoryMetric
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogExport
import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.logs.detailedHistoryCharts
import codes.swistak.batterymonitor.logs.historyChart
import codes.swistak.batterymonitor.logs.historyQuery
import codes.swistak.batterymonitor.settings.backup.SettingsBackup
import codes.swistak.batterymonitor.settings.monitoringSettings
import codes.swistak.batterymonitor.settings.processSettings
import codes.swistak.batterymonitor.ui.components.chargeEvidence
import codes.swistak.batterymonitor.widgets.WidgetTrend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.UUID
import codes.swistak.batterymonitor.settings.SettingsContract as Keys

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChargeIntegrationTest {
    @get:Rule val folder = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = ChargeSettings.preferences(app)
    private val state get() = ChargeSettings.read(prefs)
    private val raw = LogRecord(12, 20, 200, 201, 4000, 1000, 983000)

    @Before
    fun setup() {
        Robolectric.setupContentProvider(AutoLogExportProvider::class.java, "${app.packageName}.log-export")
        prefs.edit().clear().putStringSet(Keys.KEY_CHIP_CONTENT, setOf(Keys.CHIP_CONTENT_CHARGE))
            .putStringSet(Keys.KEY_VITAL_SIGNS_CONTENT, setOf("extra", Keys.VITAL_SIGN_CHARGE)).commit()
    }

    @Test
    fun refreshingTheMonitoringCopyNeverWritesBackToMainSettings() {
        val mirror = app.monitoringSettings()
        val main = app.processSettings()
        finish("bad", charging = true, suspect = true)
        assertTrue(AutoLogExportProvider.refreshMirror(app))
        assertEquals(state, ChargeSettings.read(mirror))
        assertFalse(ChargeSettings.visibility(mirror).current)
        mirror.edit().putBoolean(Keys.KEY_SHOW_REMAINING_CHARGE, true).remove(ChargeSettings.KEY).commit()
        assertFalse(ChargeSettings.visibility(main).current)
        assertTrue(ChargeSettings.read(main).unreliable)
        assertTrue(AutoLogExportProvider.refreshMirror(app))
        assertEquals(state, ChargeSettings.read(mirror))
        assertFalse(ChargeSettings.visibility(mirror).current)
    }

    private fun finish(id: String, charging: Boolean, suspect: Boolean = false) {
        val session = ChargeTrendEvaluator.evaluate(
            id,
            "counter",
            charging,
            (0..10).map {
                val p = if (charging) 20 + it else 30 - it
                ChargePoint(p, (if (suspect) 100 - p else p) * 30_000L, it + 1L)
            },
        )
        ChargeSettings.transition(
            app,
            Bundle().apply {
                putString("source", "counter")
                putString("generation", prefs.getString(ChargeSettings.GENERATION, null))
                putString("session", ChargeCodec.session(session).toString())
                putIntArray("widgets", intArrayOf(123))
            },
        )
    }

    @Test
    fun initialConsistentAssessmentAndChangesOfSourceDoNotInventRecovery() {
        finish("first", false)
        assertTrue(state.consistent)
        assertNull(state.notice)
        assertTrue(ChargeSettings.visibility(prefs).current)
        finish("second", charging = true, suspect = true)
        assertFalse(state.consistent)
        assertTrue(state.unreliable)
        assertFalse(state.changeSource("other").consistent)
    }

    @Test
    fun servicePipelineStillEvaluatesWhenHistoryIsDisabled() {
        val monitor = ChargeMonitor(app) { error("No history write") }
        prefs.edit().putBoolean(Keys.KEY_ENABLE_LOGGING, false).commit()
        for ((i, percent) in ((20..33).toList() + listOf(32, 31)).withIndex()) {
            val up = i < 14
            val row = raw.copy(
                status = if (up) 12 else 0,
                charge = percent,
                time = i + 1L,
                remainingChargeMicroampHours =
                (80 - percent) * 30_000L,
            )
            val assessed = monitor.observe(
                row,
                "counter",
                i + 1L,
                i + 1L,
                false,
            )
            assertEquals(row.remainingChargeMicroampHours, assessed.remainingChargeMicroampHours)
        }
        assertTrue(state.unreliable)
        assertFalse(ChargeSettings.visibility(prefs).current)
        val evidence = requireNotNull(state.evidence)
        assertEquals(3, evidence.representatives.size)
        assertTrue(
            chargeEvidence(app.resources, evidence) != chargeEvidence(
                app.resources,
                evidence.copy(representatives = evidence.representatives.map { it.copy(uah = it.uah + 20000) }),
            ),
        )
    }

    @Test
    fun twoFlatLegsFlagBothRawHistorySessionsAndRecoveryRequiresFourNewLegs() {
        val marks = mutableListOf<String>()
        val monitor = ChargeMonitor(app) { marks.add(it) }
        val levels = (61..74).toList() + (73 downTo 61) + listOf(62, 63)
        val observations = levels.mapIndexed { i, p ->
            val time = i * 60_000L + 1
            val row = raw.copy(
                status = if (i < 14 || i >= 27) 12 else 0,
                charge = p,
                time = time,
                remainingChargeMicroampHours = 2_200_000,
            )
            val result = monitor.observe(row, "counter", time, time, true)
            assertEquals(row.remainingChargeMicroampHours, result.remainingChargeMicroampHours)
            if (i == 15) {
                assertTrue(state.firstFrozen != null)
                assertTrue(ChargeSettings.visibility(prefs).current)
                assertTrue(marks.isEmpty())
            }
            result
        }
        assertEquals(ChargeTrend.FROZEN, state.evidence?.trend)
        assertEquals(listOf(observations.first().chargeSession, observations[15].chargeSession), marks)
        assertTrue(observations.last().chargeWarning)
        assertFalse(ChargeSettings.visibility(prefs).current)
        val exported = ChargeCodec.encode(state, backup = true)
        val imported = ChargeCodec.decode(exported, backup = true)
        assertEquals(state.evidence, imported.evidence)
        assertNull(imported.firstFrozen)
        for (i in 1..4) {
            finish("recovery$i", i % 2 == 0)
            assertEquals(i < 4, state.unreliable)
        }
        assertEquals(ChargeNotice.RECOVERED, state.notice)
    }

    @Test
    fun pendingZeroCounterSurvivesProcessRestartWithHistoryDisabled() {
        prefs.edit().putBoolean(Keys.KEY_ENABLE_LOGGING, false).commit()
        repeat(2) { run ->
            val monitor = ChargeMonitor(app) { error("History disabled") }
            val levels = (20..32).toList() + listOf(31, 30)
            levels.forEachIndexed { i, p ->
                val time = (run * 20L + i) * 60_000L + 1
                val row = raw.copy(
                    status = if (i < 13) 12 else 0,
                    charge = p,
                    time = time,
                    remainingChargeMicroampHours = 0,
                )
                monitor.observe(row, "counter", time, time, false)
            }
            assertEquals(run == 1, state.unreliable)
        }
        assertEquals(ChargeTrend.FROZEN, state.evidence?.trend)
        assertFalse(ChargeSettings.visibility(prefs).current)
    }

    @Test
    fun monitoringRetriesAFailedHistoryUpdateWithoutRecountingTheSession() {
        val attempts = mutableListOf<String>()
        val monitor = ChargeMonitor(app) {
            attempts += it
            attempts.size > 1
        }
        val readings = ((20..33).toList() + listOf(32, 31, 30, 29)).mapIndexed { i, p ->
            val up = i < 14
            val row = raw.copy(
                status = if (up) 12 else 0,
                charge = p,
                time = i + 1L,
                remainingChargeMicroampHours =
                (80 - p) * 30_000L,
            )
            monitor.observe(row, "counter", i + 1L, i + 1L, true)
        }
        val id = requireNotNull(readings.first().chargeSession)
        assertEquals(listOf(id, id), attempts)
        assertEquals(id, state.evidence?.id)
        assertTrue(readings.last().chargeWarning)
    }

    @Test
    fun staleEditorsAndSnapshotsRespectTheOwnerAndFallbackChanges() {
        val original = ChargeSettings.visibility(prefs)
        finish("bad", charging = true, suspect = true)
        ChargeSettings.ordered(
            app,
            Keys.KEY_VITAL_SIGNS_ORDER,
            "b,a",
            original.vitals,
            original.vitals + "other",
        )
        ChargeSettings.ordered(app, Keys.KEY_CHIP_CONTENT_ORDER, null, original.chip, original.chip)
        assertEquals(setOf("extra", "other"), ChargeSettings.visibility(prefs).vitals)
        assertEquals(ChargeDisplay.entries.toSet(), state.hidden)
        assertTrue(state.fallback)
        ChargeSettings.ordered(
            app,
            Keys.KEY_CHIP_CONTENT_ORDER,
            "b,a",
            Keys.DEFAULT_CHIP_CONTENT,
            Keys.DEFAULT_CHIP_CONTENT,
        )
        assertFalse(state.fallback)
        assertTrue(ChargeSettings.current(app, true))
        val mirror = app.getSharedPreferences("copy", 0)
        val stale = Bundle().apply { putBoolean(Keys.KEY_SHOW_REMAINING_CHARGE, false) }
        assertTrue(AutoLogExportProvider.applyMonitoringSnapshot(app, mirror, stale))
        assertEquals(state, ChargeSettings.read(mirror))
        assertTrue(ChargeSettings.visibility(mirror).current)
        finish("new", charging = false, suspect = true)
        assertEquals(setOf(ChargeDisplay.CURRENT), state.forced)
        assertTrue(ChargeSettings.current(app, false))
        assertTrue(state.forced.isEmpty())
        finish("1", true)
        finish("2", false)
        finish("3", true)
        finish("4", false)
        assertTrue(ChargeSettings.answer(app, state, true))
        assertFalse(ChargeSettings.visibility(prefs).current)
        assertEquals(Keys.DEFAULT_CHIP_CONTENT + Keys.CHIP_CONTENT_CHARGE, ChargeSettings.visibility(prefs).chip)
    }

    @Test
    fun backupCategoriesSeparateDeviceEvidenceFromPortableVisibilityAndWidgets() {
        finish("bad", charging = false, suspect = true)
        ChargeSettings.current(app, true)
        finish("good", true)
        val portable = SettingsBackup.exportToJson(prefs)
        assertFalse(portable.toString().contains(ChargeSettings.KEY))
        val output = ByteArrayOutputStream()
        DeviceDataBackup.writeBackup(app, output, setOf(DeviceDataType.CHARGE_ASSESSMENT))
        val data = DeviceDataBackup.read(output.toByteArray().inputStream(), folder.newFile())
        val imported = requireNotNull(data.assessment).getOrThrow()
        assertTrue(imported.widgets.isEmpty())
        assertEquals(state.evidence, imported.evidence)
        assertEquals(1, imported.charging)
        val archive = GeneralBackupArchive(1, Result.success(portable), null, data)
        fun restore(vararg categories: GeneralBackupDataType) =
            GeneralBackup.restore(app, prefs, archive, categories.toSet(), LogImportMode.REPLACE)
        restore(GeneralBackupDataType.SETTINGS)
        assertTrue(state.hidden.isEmpty() && state.forced.isEmpty())
        assertFalse(ChargeSettings.visibility(prefs).enabled(ChargeDisplay.CHIP))
        assertTrue(ChargeSettings.current(app, false))
        restore(GeneralBackupDataType.CHARGE_ASSESSMENT)
        assertFalse(ChargeSettings.visibility(prefs).current)
        assertTrue(state.hidden.isEmpty())
        restore(GeneralBackupDataType.SETTINGS, GeneralBackupDataType.CHARGE_ASSESSMENT)
        assertEquals(setOf(ChargeDisplay.CURRENT), state.forced)
        assertEquals(setOf(ChargeDisplay.CHIP, ChargeDisplay.VITALS), state.hidden)
        assertEquals(1, state.charging)
        assertTrue(state.suppressWidget(123))
    }

    @Test
    fun startupSerializesAndRevalidatesOneTimeOffers() {
        val env = StartupEnvironment(
            notificationPermissionRequired = false,
            notificationsGranted = true,
            batteryOptimized = true,
        )
        fun controller() = StartupDialogViewModel(app, SavedStateHandle())
        finish("bad", charging = true, suspect = true)
        val first = controller()
        first.advance(env)
        if (first.presentation == StartupPresentation.CHANGELOG) first.acknowledgeChangelog()
        first.advance(env)
        assertEquals(StartupPresentation.BATTERY_OPTIMIZATION, first.presentation)
        assertNull(first.chargeDialog)
        first.dismissBatteryPrompt()
        first.advance(env)
        assertTrue(first.blocksContentDialogs)
        val shown = requireNotNull(first.chargeDialog)
        assertEquals(ChargeNotice.HIDDEN, shown.notice)
        assertTrue(first.answerCharge(shown, false))
        val next = controller()
        next.advance(env.copy(batteryOptimized = false))
        assertNull(next.chargeDialog)
        finish("1", true)
        finish("2", false)
        finish("1", true)
        assertEquals(1, state.charging)
        finish("2", false)
        assertEquals(1, state.discharging)
        finish("3", true)
        finish("4", false)
        next.advance(env.copy(batteryOptimized = false))
        val recovered = requireNotNull(next.chargeDialog)
        assertEquals(ChargeNotice.RECOVERED, recovered.notice)
        assertTrue(next.answerCharge(recovered, false))
        assertNull(state.notice)
        assertFalse(ChargeSettings.visibility(prefs).current)
        assertTrue(state.suppressWidget(123))
    }

    @Test
    fun temporaryReversalRowsStayInTheSessionButInterleavedImportsAreIndependent() {
        val db = LogDatabase(app)
        try {
            val sampler = BatteryHistorySampler()
            val active = raw.copy(chargeSession = UUID.randomUUID().toString())
            db.logObservation(active, 1, sampler, true)
            db.logObservation(active.copy(charge = 19, time = 201, chargeSession = "pause"), 2, sampler, true)
            db.addLogs(sequenceOf(raw.copy(time = 202)))
            db.logObservation(active.copy(charge = 21, time = 203), 3, sampler, true)
            db.logObservation(active.copy(charge = 20, time = 204, chargeSession = "next"), 4, sampler, true)
            db.markSuspect(requireNotNull(active.chargeSession))
            val flags = db.readLogRecords { rows -> rows.map { it.chargeWarning }.toList() }
            assertEquals(listOf(true, true, false, true, false), flags)
        } finally {
            db.close()
        }
    }

    @Test
    fun historyBackfillsOnlyLocalRowsAndCarriesWarningsAcrossExportsAndDeletion() {
        val db = LogDatabase(app)
        try {
            val id = UUID.randomUUID().toString()
            val sampler = BatteryHistorySampler()
            val active = raw.copy(chargeSession = id)
            db.logObservation(active, 1, sampler, true)
            db.addLogs(sequenceOf(raw.copy(time = 201)))
            val csv = folder.newFile()
            val json = folder.newFile()
            LogExport.appendCsv(app, android.net.Uri.fromFile(csv), sequenceOf(active))
            LogExport.appendJson(app, android.net.Uri.fromFile(json), sequenceOf(active))
            db.markSuspect(id)
            val range = HistoryRangeState(100, 300)
            val safe = HistoryRangeState(201, 300)
            val chart = db.readHistory(historyQuery(range)) { historyChart(range, it) }
            val charge = HistoryMetric.REMAINING_CHARGE
            assertTrue(WidgetTrend.fromHistory(chart, charge).chargeWarning)
            assertFalse(WidgetTrend.fromHistory(chart, HistoryMetric.LEVEL).chargeWarning)
            db.readHistory(historyQuery(range)) {
                val detail = detailedHistoryCharts(range, safe, listOf(HistoryMetric.LEVEL, charge), 200, it)
                assertFalse(detail.getValue(charge).chargeWarning)
            }
            LogExport.appendCsv(app, android.net.Uri.fromFile(csv), emptySequence())
            LogExport.appendJson(app, android.net.Uri.fromFile(json), emptySequence())
            val csvRow = CsvLogImporter.decodeRecords(CsvLogImporter.readCsvRows(csv.reader()), {
                12
            }, { _, _ -> 200 }).single()
            assertTrue(csvRow.chargeWarning)
            assertEquals(raw.remainingChargeMicroampHours, csvRow.remainingChargeMicroampHours)
            val restored = DeviceDataBackup.read(json.inputStream(), folder.newFile())
            DeviceDataBackup.restore(app, restored, setOf(DeviceDataType.LOGS), LogImportMode.REPLACE)
            assertTrue(db.readLogRecords { it.single().chargeWarning })
            db.addLogs(sequenceOf(raw.copy(time = 201)))
            db.deleteHistory(HistoryRangeState(100, 201))
            assertFalse(db.readHistory(historyQuery(range)) { historyChart(range, it) }.chargeWarning)
        } finally {
            db.close()
        }
    }
}
