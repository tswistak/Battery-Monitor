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
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter
import codes.swistak.batterymonitor.devicebackup.GeneralBackup
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.settings.SettingsContract
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class CsvLogAppendTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val context get() = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("content://csv-append/document/history")
    private val legacyHeader = "Date,Time,Status,Charge,Temperature,Temperature F,Voltage"
    private val measurementHeader = "$legacyHeader,Current (µA),Remaining charge (µAh),Power (W)"

    private val modernHeader = "$measurementHeader,power_monitors_v1,remaining_charge_reliability_v1\r\n"

    private val oldRow = "8/10/26,12:34:56,Discharging,50,30,86,4.0"

    private val original = "$legacyHeader\r\n$oldRow"
    private val reading = PowerMonitorObservation(
        channel = PowerMonitorChannel(
            PowerMonitorChannel.TYPE_MEASUREMENT,
            "DISPLAY, rail \"A\"\naux",
        ),
        segment = "test-segment",
        energyMicroJoules = 9_223_372_036_854_775_000,
        sourceElapsedMillis = 4_000,
        sourceTimeMillis = 200,
        intervalMillis = 2_000,
        intervalMicroJoules = 240_000,
    )
    private val sample = LogRecord(
        200,
        51,
        200,
        300,
        4100,
        -165_000,
        3_060_000,
        powerMonitors = listOf(reading),
    )

    private lateinit var file: File
    private lateinit var provider: ExportProvider

    @Before
    fun setUp() {
        file = temporary.newFile("history").apply { writeText(original) }
        provider = ExportProvider(temporary.root)
        provider.attachInfo(context, ProviderInfo().apply { authority = "csv-append" })
        ShadowContentResolver.registerProviderInternal("csv-append", provider)
    }

    @Test
    fun invalid_source_and_failed_open_leave_the_original_unmodified() {
        val invalidTargets = listOf(
            "$legacyHeader\r\ninsufficient,columns",
            "$legacyHeader\r\ndate,time,Discharging,50,30,86,4.0",
            "a,b,c,d,e,f,g\r\n$oldRow",
            "$measurementHeader,power_monitors_v2\r\n",
            "$modernHeader$oldRow,,,,invalid",
        )
        for (invalid in invalidTargets) {
            file.writeText(invalid)
            assertThrows(IllegalArgumentException::class.java) { append() }
            assertEquals(invalid, file.readText())
            assertEquals(0, provider.writes)
        }

        file.writeText(original)
        provider.writeOverride = { throw FileNotFoundException("Storage unavailable") }
        assertThrows(Exception::class.java) { append() }
        assertEquals(original, file.readText())
        assertEquals(1, provider.writes)
        assertTrue(recoveryCopies().isEmpty())
    }

    @Test
    fun failed_write_and_silently_truncated_replacement_are_rolled_back() {
        val discarded = temporary.newFile("discarded")
        for (mode in listOf(
            ParcelFileDescriptor.MODE_READ_ONLY,
            ParcelFileDescriptor.MODE_WRITE_ONLY,
        )) {
            provider.writeOverride = {
                file.writeText(modernHeader)
                provider.writeOverride = null
                ParcelFileDescriptor.open(discarded, mode)
            }
            assertThrows(Exception::class.java) { append() }
            assertEquals(original, file.readText())
            assertTrue(recoveryCopies().isEmpty())
        }
        assertUpgradedAndAppended()
    }

    @Test
    fun interrupted_replacement_is_recovered_before_checking_the_same_document_header() {
        provider.writeOverride = {
            file.writeText(modernHeader)
            throw SimulatedProcessDeath()
        }
        assertThrows(SimulatedProcessDeath::class.java) { append() }
        assertEquals(modernHeader, file.readText())
        assertEquals(original, recoveryCopies().single().readText())

        provider.writeOverride = null
        val latest = modernHeader.trimEnd() +
            ",current_source_v1,current_multiplier_v1,corrected_current_ua_v1\r\n"
        val other = temporary.newFile("other").apply { writeText(latest) }
        LogExport.appendCsv(
            context,
            Uri.parse("content://csv-append/document/other"),
            emptySequence(),
        )
        assertEquals(latest, other.readText())
        assertEquals(modernHeader, file.readText())
        assertEquals(1, recoveryCopies().size)

        val treeUri = Uri.parse("content://csv-append/tree/root/document/history")
        val writes = provider.writes
        val failure = assertThrows(LogExportRecoveryException::class.java) {
            CsvLogImporter.withCsvReader(context, treeUri) { it.readText() }
        }
        assertTrue(failure.message.orEmpty().contains(recoveryCopies().single().name))
        assertEquals(writes, provider.writes)
        assertEquals(modernHeader, file.readText())

        assertUpgradedAndAppended(treeUri)
        assertEquals(file.readText(), CsvLogImporter.withCsvReader(context, treeUri) { it.readText() })
    }

    @Test
    fun unavailable_recovery_preserves_the_original_for_a_later_retry() {
        val discarded = temporary.newFile("discarded")
        provider.writeOverride = {
            file.writeText(modernHeader)
            ParcelFileDescriptor.open(discarded, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val failure = assertThrows(LogExportRecoveryException::class.java) { append() }
        val copy = recoveryCopies().single()
        assertTrue(failure.message.orEmpty().contains(copy.name))
        assertEquals(original, copy.readText())

        provider.writeOverride = null
        assertUpgradedAndAppended()
    }

    @Test
    fun append_that_would_exceed_the_import_limit_leaves_destination_unchanged() {
        file.writeText(modernHeader)
        val size = GeneralBackup.MAX_ENTRY_BYTES.toLong()
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        assertThrows(Exception::class.java) { append() }
        assertEquals(size, file.length())
        assertEquals(0, provider.writes)
    }

    @Test
    fun localized_legacy_history_migrates_once_without_pending_rows_or_watermark_changes() {
        val header =
            "data,godzina,stan,poziom_naładowania,stopnie_celsjusza,stopnie_fahrenheita,wolty"
        val quoted = "10.08.2026,12:34:56.123,\"Ładowanie,\r\nUSB \"\"slow\"\"\",50,30,86,4.0"
        val unquoted = "10.08.2026,12:34:56.124,Ładowanie, AC,75,31,87.8,4.125"
        file.writeText("$header\r\n$quoted\n$unquoted")
        val preferences = context.getSharedPreferences(SettingsContract.SETTINGS_FILE, 0)
        val timeKey = SettingsContract.KEY_LAST_LOG_EXPORT_TIME
        val idKey = SettingsContract.KEY_LAST_LOG_EXPORT_ID
        preferences.edit().putLong(timeKey, 100).putLong(idKey, 29).commit()
        val request = HistoryExportRequest(
            100,
            200,
            LogExportFormat.CSV,
            append = true,
            advanceWatermark = true,
        )

        runBlocking { exportHistory(context, uri, request) }
        val migrated = file.readBytes()
        val rows = CsvLogImporter.parseCsv(migrated.toString(Charsets.UTF_8))
        assertEquals(CsvLogImporter.parseCsv(header).single(), rows[0].take(7))
        assertEquals("power_monitors_v1", rows[0][10])
        assertEquals(
            listOf(
                CsvLogImporter.parseCsv(quoted).single(),
                listOf("10.08.2026", "12:34:56.124", "Ładowanie, AC", "75", "31", "87.8", "4.125"),
            ).map {
                it +
                    List(CsvLogImporter.CORRECTED_COLUMN_COUNT - CsvLogImporter.LEGACY_COLUMN_COUNT) { "" }
            },
            rows.drop(1),
        )
        assertEquals(1, provider.writes)
        runBlocking { exportHistory(context, uri, request) }
        assertEquals(1, provider.writes)
        org.junit.Assert.assertArrayEquals(migrated, file.readBytes())
        assertEquals(100L, preferences.getLong(timeKey, -1))
        assertEquals(29L, preferences.getLong(idKey, -1))
    }

    @Test
    fun measurement_history_preserves_signed_power_and_append_keeps_both_timestamp_ties() {
        file.writeText("$measurementHeader\n$oldRow,-32,45,-0.000128")
        val preferences = context.getSharedPreferences(SettingsContract.SETTINGS_FILE, 0)
        val timeKey = SettingsContract.KEY_LAST_LOG_EXPORT_TIME
        val idKey = SettingsContract.KEY_LAST_LOG_EXPORT_ID
        val tied = sample.copy(charge = 49)
        val database = LogDatabase(context)
        val keys = try {
            database.addLogs(sequenceOf(sample, tied))
            database.readExportRecords(null, 200, null) { rows -> rows.map { it.key }.toList() }
        } finally {
            database.close()
        }
        val request = HistoryExportRequest(
            null,
            200,
            LogExportFormat.CSV,
            append = true,
            advanceWatermark = true,
        )
        provider.writeOverride = { throw FileNotFoundException("Cannot replace destination") }
        assertThrows(Exception::class.java) { runBlocking { exportHistory(context, uri, request) } }
        assertEquals(-1L, preferences.getLong(timeKey, -1))
        assertEquals(-1L, preferences.getLong(idKey, -1))
        assertEquals("$measurementHeader\n$oldRow,-32,45,-0.000128", file.readText())

        provider.writeOverride = null
        runBlocking { exportHistory(context, uri, request) }
        val appended = file.readText()
        val rows = CsvLogImporter.parseCsv(appended)
        assertEquals(CsvLogImporter.parseCsv(measurementHeader).single(), rows[0].take(10))
        assertEquals(CsvLogImporter.parseCsv("$oldRow,-32,45,-0.000128").single() + List(5) { "" }, rows[1])
        assertEquals(
            listOf(sample, tied),
            CsvLogImporter.decodeRecords(rows.asSequence(), { 100 }, { _, _ -> 200 }).toList()
                .drop(1),
        )
        assertEquals(200L, preferences.getLong(timeKey, -1))
        assertEquals(keys.last().id, preferences.getLong(idKey, -1))
        runBlocking { exportHistory(context, uri, request.copy(after = 200)) }
        assertEquals(appended, file.readText())
    }

    @Test
    fun escaped_component_cell_round_trips_above_old_csv_record_limit() {
        val readings = List(48) { index ->
            reading.copy(channel = reading.channel.copy(name = "$index " + "\"".repeat(512)))
        }
        val record = sample.copy(powerMonitors = readings)
        val output = java.io.ByteArrayOutputStream()
        LogExport.writeCsv(context, output, sequenceOf(record), includeHeader = true)
        val csv = output.toString(Charsets.UTF_8.name())
        assertTrue(csv.length > 64 * 1024)
        val restored = CsvLogImporter.decodeRecords(
            CsvLogImporter.readCsvRows(csv.reader()),
            { null },
            { _, _ -> 200 },
        ).single()
        assertEquals(record, restored)
    }

    @Test
    fun csv_applies_one_export_multiplier_across_sources_and_leaves_prior_exports_intact() {
        file.writeText("$modernHeader$oldRow,-32,45,-0.000128,,suspect")
        val first = sample.copy(
            currentSource = "/sys/class/power_supply/battery/current_now",
            currentMultiplier = -10,
            currentMultiplierAutomatic = true,
        )
        val second = sample.copy(
            currentSource = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW",
            currentMultiplier = 1,
            currentMultiplierAutomatic = false,
        )
        val preferences = context.getSharedPreferences(SettingsContract.SETTINGS_FILE, 0)
        val key = SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER
        preferences.edit().putString(key, "-100").apply()
        LogExport.appendCsv(context, uri, sequenceOf(first, second, sample))
        preferences.edit().putString(key, "1").apply()
        LogExport.appendCsv(context, uri, sequenceOf(first))
        val rows = CsvLogImporter.parseCsv(file.readText())
        val header = rows.first()
        assertEquals("suspect", rows[1][header.indexOf("remaining_charge_reliability_v1")])
        assertEquals(listOf("current_source_v1", "current_multiplier_v1", "corrected_current_ua_v1"), header.drop(12))
        val exported = rows.drop(2)
        assertEquals(List(4) { "-165000" }, exported.map { it[7] })
        assertEquals(listOf("-100", "-100", "-100", "1"), exported.map { it[13] })
        assertEquals(listOf("16500000", "16500000", "16500000", "-165000"), exported.map { it[14] })
        for (row in exported.take(3)) assertEquals(67.65, row[9].toDouble(), 0.000001)
        assertEquals(-0.6765, exported.last()[9].toDouble(), 0.000001)
        val records = CsvLogImporter.decodeRecords(rows.asSequence(), { 100 }, { _, _ -> sample.time }).drop(1).toList()
        assertEquals(
            listOf(first, second, sample, first).map { sample.copy(currentSource = it.currentSource) },
            records,
        )
    }

    @Test
    fun import_and_append_reject_inconsistent_corrected_current() {
        val header = modernHeader.trimEnd() + ",current_source_v1,current_multiplier_v1,corrected_current_ua_v1"
        for (invalid in listOf("0,0", "-10,-320", ",320", "-10,")) {
            file.writeText("$header\r\n$oldRow,-32,45,0.00128,,,sysfs,$invalid")
            assertThrows(IllegalArgumentException::class.java) {
                CsvLogImporter.decodeRecords(
                    CsvLogImporter.readCsvRows(file.readText().reader()),
                    { 100 },
                    { _, _ -> 200 },
                ).forEach { throw AssertionError("Invalid corrected current was imported") }
            }
            assertThrows(IllegalArgumentException::class.java) { append() }
        }
    }

    private fun append(target: Uri = uri) = LogExport.appendCsv(context, target, sequenceOf(sample))

    private fun assertUpgradedAndAppended(target: Uri = uri) {
        append(target)
        val csv = file.readText()
        val rows = CsvLogImporter.parseCsv(csv)
        assertTrue(LogExport.hasMeasurementCsvHeader(rows.first()))
        assertEquals(CsvLogImporter.CORRECTED_COLUMN_COUNT, rows.first().size)
        assertEquals("$oldRow,,,,,,,,", rows[1].joinToString(","))
        assertEquals(
            sample,
            CsvLogImporter.decodeRecords(rows.asSequence(), { 100 }, { _, _ -> sample.time }).last(),
        )
        assertEquals(3, rows.size)
        assertTrue(recoveryCopies().isEmpty())
    }

    private fun recoveryCopies(): List<File> = File(context.filesDir, "export-recovery").listFiles().orEmpty()
        .filter { it.extension == "csv-original" }

    private class SimulatedProcessDeath : Error()

    private class ExportProvider(private val directory: File) : ContentProvider() {
        var writeOverride: (() -> ParcelFileDescriptor)? = null
        var writes = 0

        override fun onCreate() = true
        override fun getType(uri: Uri) = "text/csv"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val target = File(directory, requireNotNull(uri.lastPathSegment))
            if (mode == "r") return ParcelFileDescriptor.open(
                target,
                ParcelFileDescriptor.MODE_READ_ONLY,
            )
            writes++
            return writeOverride?.invoke() ?: ParcelFileDescriptor.open(
                target,
                ParcelFileDescriptor.parseMode(mode),
            )
        }
    }
}
