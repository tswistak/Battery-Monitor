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

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorSample
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class PowerMonitorHistoryInstrumentedTest {
    private lateinit var directory: File
    private lateinit var context: Context
    private val rail = PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "CPU")
    private val subsystem = PowerMonitorChannel(PowerMonitorChannel.TYPE_CONSUMER, "CPU")
    private val battery = LogRecord(200, 50, 1_000, 300, 4000, -100_000, 2_500_000)

    @Before
    fun setUp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        directory =
            File(target.cacheDir, "power-monitor-history-${System.nanoTime()}").apply { mkdirs() }
        context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String) = File(directory, name)
            override fun sendBroadcast(intent: Intent) = Unit

            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?
            ) = SQLiteDatabase.openOrCreateDatabase(
                getDatabasePath(name).path, factory, errorHandler
            )

            override fun openOrCreateDatabase(
                name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?
            ) = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun migration_preserves_populated_v7_rows_revisions_and_same_timestamp_order() =
        withDatabase(setup = {
            SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("logs.db"), null)
                .use { db ->
                    db.execSQL(
                        "CREATE TABLE logs (_id INTEGER PRIMARY KEY, status INTEGER, charge INTEGER, " + "time INTEGER, temperature INTEGER, voltage INTEGER, current INTEGER, remaining_charge_uah INTEGER)"
                    )
                    db.execSQL("CREATE INDEX logs_time_id ON logs(time, _id)")
                    db.execSQL("CREATE TABLE history_changes (revision INTEGER PRIMARY KEY, first_time INTEGER NOT NULL, last_time INTEGER NOT NULL)")
                    db.execSQL("INSERT INTO logs VALUES (17,200,50,1000,300,4000,-100000,2500000)")
                    db.execSQL("INSERT INTO logs VALUES (18,-1,NULL,1000,NULL,NULL,NULL,NULL)")
                    db.execSQL("INSERT INTO history_changes VALUES (31,1000,1000)")
                    db.version = 7
                }
        }) { db ->
            val records = db.readExportRecords(null, null, null) { it.toList() }
            assertEquals(listOf(17L, 18L), records.map { it.id })
            assertEquals(battery, records.first().record)
            assertEquals(LogDatabase.STATUS_BOOT_COMPLETED, records.last().record.status)
            assertEquals(
                listOf(18L),
                db.readExportRecords(1_000, 1_000, 17) { it.map { row -> row.id }.toList() })
            assertEquals(31L, db.historyChanges(null, null).revision)
            assertEquals(8, rawVersion())
            assertEquals(0, rawChildCount())
        }

    @Test
    fun reads_selected_channel_by_source_time_and_links_its_parent_and_boot_marker() =
        withDatabase { db ->
            val first = PowerMonitorObservation(rail, "boot:first", 9_007_199_254_740_001, 10, 900)
            val other = PowerMonitorObservation(subsystem, "boot:subsystem", 0, 20, 950)
            val second = first.copy(
                energyMicroJoules = first.energyMicroJoules + 240_000,
                sourceElapsedMillis = 2_010,
                sourceTimeMillis = 2_900,
                intervalMillis = 2_000,
                intervalMicroJoules = 240_000
            )
            val reset = PowerMonitorObservation(rail, "next:reset", 0, 0, 3_900)
            db.addLogs(
                sequenceOf(
                    battery.copy(powerMonitors = listOf(first, other)),
                    battery.copy(time = 3_000, powerMonitors = listOf(second)),
                    LogRecord(LogDatabase.STATUS_BOOT_COMPLETED, null, 3_500, null, null),
                    battery.copy(time = 4_000, powerMonitors = listOf(reset))
                )
            )

            val range = HistoryRangeState(800, 4_500)
            val page =
                db.readHistory(historyQuery(range), includeComponentCounts = true) { it.toList() }
            assertEquals(listOf(2, 1, 0, 1), page.map { it.componentCount })
            assertTrue(page.all { it.record.powerMonitors.isEmpty() })
            assertEquals(listOf(first, other), db.readPowerMonitorDetails(listOf(1, 2)).getValue(1))
            assertEquals(second, db.readPowerMonitorDetails(listOf(1, 2)).getValue(2).single())
            assertEquals(
                mapOf(rail to true, subsystem to false),
                db.powerMonitorChannels(range).associate { it.channel to it.hasAveragePower })
            val samples = db.readPowerMonitorSeries(
                range, rail, HistoryRangeState(2_900, 3_000)
            ) { it.toList() }
            assertEquals(
                listOf(900L, 2_900L, 3_900L), samples.map { it.observation.sourceTimeMillis })
            assertEquals(listOf(1L, 2L, 4L), samples.map { it.parent.id })
            assertEquals(HistoryKey(3_000, 2), samples[1].parent)
            assertEquals(120.0, samples[1].observation.averagePowerMilliwatts!!, 0.0)
            assertEquals(listOf(null, null, 3L), samples.map { it.bootId })
            assertEquals(
                listOf("boot:first", "boot:first", "next:reset"),
                samples.map { it.observation.segment })
            assertNull(samples.last().observation.averagePowerMilliwatts)

            val average = historyComponentPoints(
                HistoryComponentSeries(rail, HistoryComponentQuantity.AVERAGE_POWER),
                samples.asSequence(),
                null
            ).single { it.value != null }
            assertEquals(120.0, average.value!!, 0.0)
            assertEquals(2_900L, average.sampleTime)
            assertEquals(HistoryKey(3_000, 2), average.key)

            val energy = historyComponentPoints(
                HistoryComponentSeries(rail, HistoryComponentQuantity.CUMULATIVE_ENERGY),
                samples.asSequence(),
                null
            ).toList()
            assertEquals(energy[0].segment, energy[1].segment)
            assertTrue(energy[1].segment < energy[2].segment)
            assertEquals(0.0, energy.last().value!!, 0.0)
        }

    @Test
    fun source_sample_before_midnight_is_available_and_invalidated_in_its_own_day() =
        withDatabase { db ->
            val midnight = 86_400_000L
            val day = HistoryRangeState(0, midnight)
            val parentTime = midnight + 2
            val sourceTime = midnight - 1
            val reading = PowerMonitorObservation(
                rail, "boot:one", 240_000, 2_000, sourceTime, 2_000, 240_000
            )
            val beforeWrite = db.historyChanges(null, null).revision
            assertEquals(
                LogResult.Inserted, db.logObservation(
                    battery.copy(time = parentTime, powerMonitors = listOf(reading)),
                    2_100,
                    BatteryHistorySampler(),
                    true
                )
            )

            assertTrue(db.historyChanges(beforeWrite, day).affectsRange)
            assertEquals(HistoryRangeState(sourceTime, parentTime + 1), db.retainedHistoryRange())
            assertEquals(
                HistoryRangeState(parentTime, parentTime + 1),
                db.retainedHistoryRange(includeComponents = false)
            )
            assertEquals(
                listOf(HistoryPowerMonitorChannel(rail, true)), db.powerMonitorChannels(day)
            )
            val sample = db.readPowerMonitorSeries(day, rail) { it.single() }
            assertEquals(HistoryKey(parentTime, 1), sample.parent)
            assertEquals(sourceTime, sample.observation.sourceTimeMillis)
            assertTrue(
                db.powerMonitorChannels(HistoryRangeState(midnight, parentTime + 1)).isEmpty()
            )

            val beforeDelete = db.historyChanges(null, null).revision
            db.deleteHistory(HistoryRangeState(parentTime, parentTime + 1))
            assertTrue(db.historyChanges(beforeDelete, day).affectsRange)
            assertTrue(db.powerMonitorChannels(day).isEmpty())
        }

    @Test
    fun adding_older_restored_rows_keeps_the_local_sampling_baseline() = withDatabase { db ->
        val sampler = BatteryHistorySampler()
        val first = PowerMonitorObservation(rail, "boot:known:first", 1_000, 1_000, 1_000)
        val latest = first.copy(
            energyMicroJoules = 4_000,
            sourceElapsedMillis = 2_000,
            sourceTimeMillis = 2_000,
            intervalMillis = 1_000,
            intervalMicroJoules = 3_000
        )
        val firstBattery = battery.copy(powerMonitors = listOf(first))
        assertEquals(LogResult.Inserted, db.logObservation(firstBattery, 1_000, sampler, true))
        assertEquals(
            LogResult.Inserted, db.logObservation(
                battery.copy(charge = 49, time = 2_000, powerMonitors = listOf(latest)),
                2_000,
                sampler,
                true
            )
        )
        db.addLogs(sequenceOf(firstBattery))

        assertEquals(listOf(latest), db.readLatestPowerMonitorBaselines("boot:", listOf(rail)))
        val cached = PowerMonitorBatch(listOf(PowerMonitorSample(rail, 4_000, 2_000)), 2_100, 2_100)
        assertTrue(
            sampler.powerMonitorReadings(
                cached, "boot:", db::readLatestPowerMonitorBaselines
            ).isEmpty()
        )
        val fresh = PowerMonitorBatch(listOf(PowerMonitorSample(rail, 6_000, 2_500)), 2_600, 2_600)
        val interval =
            sampler.powerMonitorReadings(fresh, "boot:", db::readLatestPowerMonitorBaselines)
                .single()
        assertEquals(500L, interval.intervalMillis)
        assertEquals(2_000L, interval.intervalMicroJoules)
    }

    @Test
    fun range_deletion_prune_clear_and_replace_remove_children() = withDatabase { db ->
        val now = System.currentTimeMillis()
        val readings = listOf(now - 7_200_000, now - 5_400_000, now - 600_000).map { time ->
            battery.copy(
                time = time,
                powerMonitors = listOf(PowerMonitorObservation(rail, "boot:one", 0, 0, time))
            )
        }
        db.addLogs(readings.asSequence())
        assertEquals(3, rawChildCount())
        db.deleteHistory(HistoryRangeState(readings.first().time, readings.first().time + 1))
        assertEquals(2, rawChildCount())
        db.prune(1)
        assertEquals(1, rawChildCount())
        assertEquals(readings.last(), db.readLogRecords { it.single() })
        db.replaceAllLogs(listOf(battery))
        assertEquals(0, rawChildCount())
        db.addLogs(readings.asSequence())
        db.deleteHistory(null)
        assertEquals(0, rawChildCount())
    }

    @Test
    fun failed_component_insert_rolls_back_parent_and_keeps_sampler_eligible() =
        withDatabase { db ->
            val first = PowerMonitorObservation(rail, "boot:one", 0, 0, 800)
            val sampler = BatteryHistorySampler()
            val duplicates = battery.copy(powerMonitors = listOf(first, first))
            assertFalse(
                db.shouldCollectPowerMonitors(
                    duplicates, 1_000, sampler, loggingEnabled = false
                )
            )
            assertTrue(
                db.shouldCollectPowerMonitors(
                    duplicates, 1_000, sampler, loggingEnabled = true
                )
            )
            assertTrue(db.logObservation(duplicates, 1_000, sampler, true) is LogResult.Failed)
            assertEquals(0, rawChildCount())
            assertTrue(db.readLogRecords { it.none() })
            assertEquals(0L, db.historyChanges(null, null).revision)
            assertNull(sampler.lastRecordedElapsed)

            val valid = battery.copy(powerMonitors = listOf(first))
            assertEquals(LogResult.Inserted, db.logObservation(valid, 1_000, sampler, true))
            assertEquals(1, rawChildCount())
            assertFalse(db.shouldCollectPowerMonitors(valid, 1_001, sampler, loggingEnabled = true))
        }

    private fun withDatabase(setup: () -> Unit = {}, verify: (LogDatabase) -> Unit) {
        setup()
        val db = LogDatabase(context)
        try {
            verify(db)
        } finally {
            db.close()
        }
    }

    private fun rawVersion(): Int = SQLiteDatabase.openDatabase(
        context.getDatabasePath("logs.db").path, null, SQLiteDatabase.OPEN_READONLY
    ).use { it.version }

    private fun rawChildCount(): Int = SQLiteDatabase.openDatabase(
        context.getDatabasePath("logs.db").path, null, SQLiteDatabase.OPEN_READONLY
    ).use { db ->
        db.rawQuery("SELECT COUNT(*) FROM power_monitor_observations", null).use {
            it.moveToFirst()
            it.getInt(0)
        }
    }
}
