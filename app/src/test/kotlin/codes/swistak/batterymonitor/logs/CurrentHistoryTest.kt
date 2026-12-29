/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.logs

import android.app.Application
import android.content.Context
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.processSettings
import codes.swistak.batterymonitor.ui.components.chartValue
import codes.swistak.batterymonitor.widgets.WidgetUpdateDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class CurrentHistoryTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun upgrade_preserves_raw_history_warning_and_unknown_source() {
        context.openOrCreateDatabase("logs.db", Context.MODE_PRIVATE, null).use {
            it.execSQL(
                """CREATE TABLE logs (_id INTEGER PRIMARY KEY, status INTEGER, charge INTEGER, time INTEGER,
                   temperature INTEGER, voltage INTEGER, current INTEGER, remaining_charge_uah INTEGER,
                   charge_warning INTEGER, charge_session TEXT)""",
            )
            it.execSQL("INSERT INTO logs VALUES (42, 100, 50, 123, 300, 4000, -1800, 0, 1, 'frozen')")
            it.version = 9
        }
        val database = LogDatabase(context)
        try {
            val row = database.readHistory(historyQuery(HistoryRangeState(0, 1000))) { it.single() }
            assertEquals(42L, row.id)
            assertEquals(-1800L, row.record.currentMicroAmps)
            assertTrue(row.record.chargeWarning)
            assertEquals("frozen", row.record.chargeSession)
            assertNull(row.record.currentSource)
            assertNull(row.record.currentMultiplier)
            assertNull(row.record.currentMultiplierAutomatic)
        } finally {
            database.close()
        }
    }

    @Test
    fun upgrade_preserves_stored_multiplier_without_guessing_its_origin() {
        context.openOrCreateDatabase("logs.db", Context.MODE_PRIVATE, null).use {
            it.execSQL(
                """CREATE TABLE logs (_id INTEGER PRIMARY KEY, status INTEGER, charge INTEGER, time INTEGER,
                   temperature INTEGER, voltage INTEGER, current INTEGER, remaining_charge_uah INTEGER,
                   charge_warning INTEGER, charge_session TEXT, current_source TEXT, current_multiplier INTEGER)""",
            )
            it.execSQL("INSERT INTO logs VALUES (42, 100, 50, 123, 300, 4000, -1800, 0, 0, NULL, 'sysfs', -1000)")
            it.version = 10
        }
        val database = LogDatabase(context)
        try {
            val row = database.readHistory(historyQuery(HistoryRangeState(0, 1000))) { it.single() }
            assertEquals("sysfs", row.record.currentSource)
            assertEquals(-1000, row.record.currentMultiplier)
            assertNull(row.record.currentMultiplierAutomatic)
        } finally {
            database.close()
        }
    }

    @Test
    fun current_setting_applies_to_the_entire_chart_and_cached_widget_without_changing_raw_history() = runBlocking {
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        val now = System.currentTimeMillis()
        val legacy = LogRecord(100, 50, now - 60_000, 300, 4000, -100_000)
        val captured = legacy.copy(
            time = now,
            currentSource = "sysfs",
            currentMultiplier = -10,
            currentMultiplierAutomatic = true,
        )
        val database = LogDatabase(context)
        try {
            database.addLogs(sequenceOf(legacy, captured))
            val repository = LogsRepository(context)
            val range = HistoryRangeState(0, now + 1)
            for ((setting, expected) in listOf("1" to -100.0, "-100" to 10_000.0, "1" to -100.0)) {
                context.processSettings().edit()
                    .putString(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER, setting).commit()
                val metric = HistoryMetric.CURRENT
                val multiplier = context.processSettings().historyCurrentMultiplier()
                val chart = repository.chart(range).series.getValue(metric)
                val trend = requireNotNull(WidgetUpdateDispatcher.previewData(context, 24, metric).trend)
                for (values in listOf(chart.points.map { it.value }, trend.points.map { it.value })) {
                    assertEquals(listOf(-100.0, -100.0), values)
                    assertEquals(
                        listOf(expected, expected),
                        values.map { chartValue(requireNotNull(it), metric, false, multiplier) },
                    )
                }
            }
            assertEquals(listOf(legacy, captured), database.readLogRecords { it.toList() })
        } finally {
            database.close()
        }
    }
}
