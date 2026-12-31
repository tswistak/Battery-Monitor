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
package codes.swistak.batterymonitor.logs

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.batteryHistoryObservation
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.widgets.WidgetSettingsReceiver
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class HistoryConnectionTest {
    private var widgetChanges = 0
    private var historyChanges = 0
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext(): Context = this

        override fun sendBroadcast(intent: Intent) {
            when (intent.action) {
                WidgetSettingsReceiver.ACTION_HISTORY_CHANGED -> widgetChanges++
                LogDatabase.ACTION_HISTORY_CHANGED -> historyChanges++
            }
        }
    }
    private val database = LogDatabase(context)
    private var sampler = BatteryHistorySampler()
    private var previousStatus: Int? = null
    private val range = HistoryRangeState(0, 900_000)

    @After
    fun close() = database.close()

    private fun observe(seconds: Long, status: Int, current: Long?, level: Int = 80, plugged: Int = 1) {
        val fields = mapOf("level" to level, "scale" to 100, "plugged" to plugged, "status" to status)
        val time = seconds * 1000
        val observation = batteryHistoryObservation(fields, time, current, null, level)
        val changed = previousStatus != observation.status
        previousStatus = observation.status
        assertEquals(LogResult.Inserted, database.logObservation(observation, time, sampler, true, changed))
        assertEquals(LogResult.Duplicate, database.logObservation(observation, time, sampler, true))
    }

    private fun rows() = database.readExportRecords(null, null, null) { it.toList() }

    @Test
    fun deletingOneMeasurementRemovesOnlyItsComponentsAndRefreshesBothTimestamps() {
        val channel = PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "CPU")
        val component = PowerMonitorObservation(channel, "session", 500L, 1_000L, 9_000L)
        val sample = LogRecord(200, 80, 10_000L, 298, 4_000, powerMonitors = listOf(component))
        database.addLogs(sequenceOf(sample, sample.copy(charge = 79)))
        database.logBoot(sample.time)
        val (selected, other, boot) = rows()
        val before = database.historyChanges(null, null).revision
        val broadcasts = historyChanges
        val widgets = widgetChanges
        database.deleteEntry(selected.key)
        assertEquals(listOf(other, boot), rows())
        assertTrue(database.readPowerMonitorDetails(listOf(selected.id)).isEmpty())
        assertEquals(before + 1, database.historyChanges(null, null).revision)
        assertTrue(database.historyChanges(before, HistoryRangeState(9_000L, 9_001L)).affectsRange)
        assertTrue(database.historyChanges(before, HistoryRangeState(10_000L, 10_001L)).affectsRange)
        assertEquals(broadcasts + 1, historyChanges)
        assertEquals(widgets + 1, widgetChanges)
    }

    @Test
    fun staleEntryKeysLeaveHistoryAndRevisionUnchanged() {
        database.logBoot(10_000L)
        val original = rows()
        val key = original.single().key
        val revision = database.historyChanges(null, null).revision
        val broadcasts = historyChanges
        assertThrows(IllegalStateException::class.java) { database.deleteEntry(key.copy(time = 1L)) }
        assertThrows(IllegalStateException::class.java) { database.deleteEntry(key.copy(id = Long.MAX_VALUE)) }
        assertEquals(original, rows())
        assertEquals(revision, database.historyChanges(null, null).revision)
        assertEquals(broadcasts, historyChanges)
    }

    @Test
    @Config(sdk = [26, 35])
    fun singleEntryDeletionHonorsExportFailureAndCanRemoveOneOfTwoIdenticalReboots() {
        Robolectric.setupContentProvider(AutoLogExportProvider::class.java, "${context.packageName}.log-export")
        val settings = context.getSharedPreferences(SettingsContract.SETTINGS_FILE, 0)
        val repository = LogsRepository(context)
        database.logBoot(10_000L)
        database.logBoot(10_000L)
        val original = rows()
        val selected = original.last().key
        settings.edit().putString(SettingsContract.KEY_AUTO_LOG_EXPORT_FREQUENCY, "24")
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_DIRECTORY, "content://missing/tree/root").commit()
        assertThrows(IllegalStateException::class.java) { runBlocking { repository.deleteEntry(selected) } }
        assertEquals(original, rows())
        settings.edit().remove(SettingsContract.KEY_AUTO_LOG_EXPORT_DIRECTORY).commit()
        runBlocking { repository.deleteEntry(selected) }
        assertEquals(original.take(1), rows())
    }

    @Test
    fun recoveryReadsTheUnplugTimeAndLevelAcrossSamplerRecreationWithoutChangingHistory() {
        observe(10, BatteryInfo.STATUS_CHARGING, null, level = 87)
        observe(60, BatteryInfo.STATUS_DISCHARGING, null, level = 87, plugged = 0)
        observe(180, BatteryInfo.STATUS_DISCHARGING, null, level = 86, plugged = 0)
        database.close()
        sampler = BatteryHistorySampler(sampler.lastRecordedElapsed)
        observe(300, BatteryInfo.STATUS_DISCHARGING, null, level = 86, plugged = 0)
        val before = rows()
        val broadcasts = historyChanges
        val recovered = database.recoverUnplug(now = 301_000L, bootTime = 1L, lastSampleTime = 300_000L)
        assertEquals(60_000L, recovered?.time)
        assertEquals(87, recovered?.charge)
        assertEquals(before, rows())
        assertEquals(broadcasts, historyChanges)
    }

    @Test
    fun recoveryUsesTheMostRecentPhysicalTransitionEvenWhenTimesTie() {
        observe(10, BatteryInfo.STATUS_CHARGING, null)
        observe(30, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        observe(60, BatteryInfo.STATUS_NOT_CHARGING, null, level = 78)
        assertNull(database.recoverUnplug(61_000L, 1L, 60_000L))
        observe(60, BatteryInfo.STATUS_DISCHARGING, null, level = 78, plugged = 0)
        val latest = database.recoverUnplug(61_000L, 1L, 60_000L)
        assertEquals(60_000L, latest?.time)
        assertEquals(78, latest?.charge)
        observe(90, BatteryInfo.STATUS_UNKNOWN, null, plugged = BatteryInfo.PLUGGED_UNKNOWN)
        assertNull(database.recoverUnplug(91_000L, 1L, 90_000L))
        observe(100, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        assertNull(database.recoverUnplug(101_000L, 1L, 100_000L))
    }

    @Test
    fun firstReadingOrRestartWhileUnpluggedDoesNotProveAnUnplug() {
        observe(10, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        assertNull(database.recoverUnplug(11_000L, 1L, 10_000L))
        observe(20, BatteryInfo.STATUS_CHARGING, null)
        observe(30, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        database.logBoot(40_000L)
        observe(50, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        assertNull(database.recoverUnplug(51_000L, 1L, 50_000L))
    }

    @Test
    fun recoveryDoesNotSkipAnInvalidOrRepeatedUnplugMarker() {
        observe(10, BatteryInfo.STATUS_CHARGING, null)
        observe(20, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        val (connected, unplugged) = rows().map { it.record }
        for (invalidLevel in listOf(null, -1, 101)) {
            database.replaceAllLogs(listOf(connected, unplugged.copy(charge = invalidLevel)))
            assertNull(database.recoverUnplug(21_000L, 1L, 20_000L))
        }
        database.replaceAllLogs(listOf(connected, unplugged, unplugged.copy(time = 30_000L)))
        assertNull(database.recoverUnplug(31_000L, 1L, 30_000L))
    }

    @Test
    fun recoveryRejectsDeletedSamplesAndClockRollbackEvenWhenTheLatestSampleMatches() {
        observe(10, BatteryInfo.STATUS_CHARGING, null)
        observe(30, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        observe(150, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        observe(270, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        val saved = rows().map { it.record }
        database.deleteHistory(HistoryRangeState(150_000L, 151_000L))
        assertNull(database.recoverUnplug(271_000L, 1L, 270_000L))
        database.replaceAllLogs(saved + saved.last().copy(time = 260_000L))
        assertNull(database.recoverUnplug(261_000L, 1L, 260_000L))
    }

    @Test
    fun recoveryRejectsAnotherBootOrInconsistentClocks() {
        observe(10, BatteryInfo.STATUS_CHARGING, null)
        observe(30, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        observe(150, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        assertNull(database.recoverUnplug(151_000L, 45_000L, 150_000L))
        assertNull(database.recoverUnplug(151_000L, 1L, 90_000L))
        assertNull(database.recoverUnplug(120_000L, 1L, 150_000L))
    }

    @Test
    fun longSamplingIntervalsDoNotInvalidateAnUnplugOnTheSameBoot() {
        observe(10, BatteryInfo.STATUS_FULLY_CHARGED, null, level = 87)
        val unplug = 10L + 41 * 60
        observe(unplug, BatteryInfo.STATUS_DISCHARGING, null, level = 87, plugged = 0)
        val wake = unplug + 8 * 60 * 60
        observe(wake, BatteryInfo.STATUS_DISCHARGING, null, level = 82, plugged = 0)
        val recovered = database.recoverUnplug(wake * 1000, 1L, wake * 1000)
        assertEquals(unplug * 1000, recovered?.time)
        assertEquals(87, recovered?.charge)
        observe(wake + 1, BatteryInfo.STATUS_CHARGING, null, level = 82)
        assertNull(database.recoverUnplug((wake + 1) * 1000, 1L, (wake + 1) * 1000))
    }

    private fun assertMarkers(records: List<HistoryRecord>, expected: List<Pair<Long, Int>>) {
        val chart = historyChart(range, records.asSequence())
        val metric = HistoryMetric.LEVEL
        val detail = detailedHistoryCharts(range, range, listOf(metric), 300, records.asSequence()).getValue(metric)
        assertEquals(expected, chart.events.map { it.first to it.code })
        assertEquals(expected, detail.events.map { it.key.time to it.code })
    }

    @Test
    fun rawPausesAndResumesDoNotRestartThePhysicalSession() {
        observe(0, BatteryInfo.STATUS_CHARGING, 320_000, level = 79)
        observe(120, BatteryInfo.STATUS_CHARGING, 7_500)
        observe(180, BatteryInfo.STATUS_NOT_CHARGING, -6_000)
        sampler = BatteryHistorySampler(sampler.lastRecordedElapsed)
        observe(360, BatteryInfo.STATUS_CHARGING, 6_562)
        observe(480, BatteryInfo.STATUS_NOT_CHARGING, 0)
        observe(600, BatteryInfo.STATUS_CHARGING, null)
        assertEquals(1, widgetChanges)
        observe(720, BatteryInfo.STATUS_DISCHARGING, -90_000, plugged = 0)
        observe(780, BatteryInfo.STATUS_NOT_CHARGING, 0)
        assertEquals(3, widgetChanges)

        val records = rows()
        assertEquals(records.size, historyChanges)
        assertEquals(listOf(2, 2, 4, 2, 4, 2, 0, 4), records.map { LogDatabase.decodeStatus(it.record.status)[0] })
        assertEquals(
            listOf(320_000L, 7_500L, -6_000L, 6_562L, 0L, null, -90_000L, 0L),
            records.map { it.record.currentMicroAmps },
        )
        assertEquals(720_000L, database.historyDuration(records[6]))
        for (index in listOf(3, 5)) {
            assertEquals("charging", historyFilterKey(records[index].record.status))
            assertNull(database.historyDuration(records[index]))
        }
        assertMarkers(
            records,
            listOf(
                0L to HistoryEvent.CONNECTED,
                720_000L to HistoryEvent.DISCONNECTED,
                780_000L to HistoryEvent.CONNECTED,
            ),
        )
    }

    @Test
    fun reconnectingWhilePausedStartsANewDurationEvenIfChargingNeverResumes() {
        observe(0, BatteryInfo.STATUS_CHARGING, null)
        observe(60, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        observe(90, BatteryInfo.STATUS_NOT_CHARGING, null)
        observe(180, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        val records = rows()
        assertEquals(90_000L, database.historyDuration(records.last()))
        assertMarkers(records.drop(2), listOf(180_000L to HistoryEvent.DISCONNECTED))

        // A zoomed viewport can still see the preceding unplug inside its retained range.
        assertDetailedMarkers(90_000, listOf(90_000L to HistoryEvent.CONNECTED, 180_000L to HistoryEvent.DISCONNECTED))
    }

    @Test
    fun connectingWhenFullStartsTheDurationBeforeChargingResumes() =
        assertConnectionBeforeCharging(BatteryInfo.STATUS_FULLY_CHARGED)

    @Test
    fun connectingWhileDischargingStartsTheDurationBeforeChargingResumes() =
        assertConnectionBeforeCharging(BatteryInfo.STATUS_DISCHARGING)

    private fun assertConnectionBeforeCharging(firstStatus: Int) {
        observe(0, BatteryInfo.STATUS_DISCHARGING, null, level = 100, plugged = 0)
        observe(30, firstStatus, null, level = 100)
        observe(60, BatteryInfo.STATUS_NOT_CHARGING, null, level = 99)
        observe(90, BatteryInfo.STATUS_CHARGING, null, level = 99)
        observe(150, BatteryInfo.STATUS_DISCHARGING, null, level = 99, plugged = 0)
        val records = rows()
        val expected = listOf(30_000L to HistoryEvent.CONNECTED, 150_000L to HistoryEvent.DISCONNECTED)
        assertEquals(120_000L, database.historyDuration(records.last()))
        assertMarkers(records, listOf(0L to HistoryEvent.DISCONNECTED) + expected)
        assertDetailedMarkers(30_000, expected)
        // Legacy rows recorded a charging resume as NEW even without an intervening unplug.
        val resume = LogDatabase.encodeStatus(BatteryInfo.STATUS_CHARGING, 1, LogDatabase.STATUS_NEW)
        assertNull(historyEventCode(resume, records[1].record.status))
    }

    private fun assertDetailedMarkers(start: Long, expected: List<Pair<Long, Int>>) {
        val component = HistoryComponentSeries(
            PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "CPU"),
            HistoryComponentQuantity.AVERAGE_POWER,
        )
        val charts = runBlocking {
            LogsRepository(context).detailedCharts(
                range,
                listOf(HistoryMetric.LEVEL, component),
                HistoryRangeState(start, range.end),
                pixelWidth = 300,
            )
        }
        for (chart in charts.values) {
            assertEquals(expected, chart.events.map { it.key.time to it.code })
        }
    }

    @Test
    fun chargingAndFullDurationsUseTheLastPhysicalBoundaryEvenWithTiedTimes() {
        observe(0, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        observe(30, BatteryInfo.STATUS_CHARGING, null, level = 99)
        observe(90, BatteryInfo.STATUS_FULLY_CHARGED, null, level = 100)
        observe(90, BatteryInfo.STATUS_DISCHARGING, null, level = 100, plugged = 0)
        assertEquals(listOf(null, 30_000L, 60_000L, 60_000L), rows().map(database::historyDuration))
    }

    @Test
    fun sourceChangesAreRecordedWithoutNewConnectionsAndDurationsNeverCrossBoot() {
        observe(0, BatteryInfo.STATUS_CHARGING, null)
        observe(1, BatteryInfo.STATUS_CHARGING, null, plugged = BatteryInfo.PLUGGED_USB)
        observe(2, BatteryInfo.STATUS_CHARGING, null, plugged = BatteryInfo.PLUGGED_UNKNOWN)
        observe(3, BatteryInfo.STATUS_CHARGING, null)
        val connected = rows()
        assertEquals(listOf(1, 2, 3, 1), connected.map { LogDatabase.decodeStatus(it.record.status)[1] })
        assertMarkers(connected, listOf(0L to HistoryEvent.CONNECTED))
        database.logBoot(4_000)
        observe(5, BatteryInfo.STATUS_DISCHARGING, null, plugged = 0)
        assertNull(database.historyDuration(rows().last()))
    }

    @Test
    fun legacyResumeRowsRemainIntactWithoutSplittingChartOrDuration() {
        val statuses = listOf(12, 14, 12, 0)
        database.addLogs(
            statuses.asSequence().mapIndexed { index, status ->
                LogRecord(status, 80, index * 60_000L, null, null)
            },
        )
        val records = rows()
        assertEquals(statuses, records.map { it.record.status })
        assertMarkers(records, listOf(0L to HistoryEvent.CONNECTED, 180_000L to HistoryEvent.DISCONNECTED))
        assertEquals(180_000L, database.historyDuration(records.last()))
    }
}
