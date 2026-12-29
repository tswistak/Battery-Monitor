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

import android.app.AlarmManager
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import codes.swistak.batterymonitor.devicebackup.DeviceDataBackup
import codes.swistak.batterymonitor.devicebackup.DeviceDataType
import codes.swistak.batterymonitor.devicebackup.LogImportMode
import codes.swistak.batterymonitor.devicebackup.Version2DeviceDataImporter
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.settings.SettingsContract
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class JsonLogAppendTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val context get() = RuntimeEnvironment.getApplication()
    private val preferences
        get() = context.getSharedPreferences(
            SettingsContract.SETTINGS_FILE,
            0,
        )
    private val old = LogRecord(100, 50, 100, null, 4000, null, 3_060_000)
    private val observation = old.copy(
        time = 200,
        charge = null,
        voltage = null,
        currentMicroAmps = -165_000,
        remainingChargeMicroampHours = null,
    )
    private val component = PowerMonitorObservation(
        channel = PowerMonitorChannel(
            PowerMonitorChannel.TYPE_MEASUREMENT,
            "CPU, \"big\"\nrail",
            "local-1",
        ),
        segment = "segment-1",
        energyMicroJoules = 9_007_199_254_740_999,
        sourceElapsedMillis = 50_000,
        sourceTimeMillis = 150,
        intervalMillis = 2_000,
        intervalMicroJoules = 240_000,
    )
    private val uri = Uri.parse("content://json-append/document/history")
    private lateinit var file: File
    private lateinit var provider: ExportProvider

    @Before
    fun setUp() {
        file = temporary.newFile("history.json")
        provider = ExportProvider(file)
        provider.attachInfo(
            context,
            android.content.pm.ProviderInfo().apply {
                authority = "json-append"
            },
        )
        ShadowContentResolver.registerProviderInternal("json-append", provider)
    }

    private fun document(vararg records: LogRecord): String = ByteArrayOutputStream().also {
        DeviceDataBackup.writeHistory(context, it, records.asSequence())
    }.toString("UTF-8")

    private fun decodedLogs(json: String): List<LogRecord> {
        val backup = DeviceDataBackup.read(json.byteInputStream(), temporary.newFile())
        return requireNotNull(backup.logs).getOrThrow().read { it.toList() }
    }

    private fun storedLogs(): List<LogRecord> = LogDatabase(context).let { database ->
        try {
            database.readLogRecords { it.toList() }
        } finally {
            database.close()
        }
    }

    private fun addObservation() {
        val database = LogDatabase(context)
        try {
            database.addLogs(sequenceOf(observation))
        } finally {
            database.close()
        }
    }

    @Test
    fun slow_document_export_does_not_block_monitor_settings_updates() {
        Robolectric.setupContentProvider(
            AutoLogExportProvider::class.java,
            "${context.packageName}.log-export",
        )
        preferences.edit().putBoolean(SettingsContract.KEY_ENABLE_LOGGING, false).commit()
        val monitor = context.getSharedPreferences("monitor-lock", 0)
        val snapshot = Bundle().apply {
            putBoolean(SettingsContract.KEY_ENABLE_LOGGING, false)
        }
        val documentHeld = CountDownLatch(1)
        val releaseDocument = CountDownLatch(1)
        val watermarkHeld = CountDownLatch(1)
        val storage = Thread {
            LogExport.withDocumentLock(context) {
                documentHeld.countDown()
                releaseDocument.await(10, TimeUnit.SECONDS)
            }
        }
        storage.start()
        assertTrue(documentHeld.await(10, TimeUnit.SECONDS))
        val settings = Thread {
            if (AutoLogExportProvider.applyMonitoringSnapshot(context, monitor, snapshot)) {
                watermarkHeld.countDown()
            }
        }
        try {
            settings.start()
            assertTrue(
                "Settings snapshots must not wait for slow document I/O",
                watermarkHeld.await(5, TimeUnit.SECONDS),
            )
            assertFalse(monitor.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true))
        } finally {
            releaseDocument.countDown()
            storage.join(10_000)
            settings.join(10_000)
        }
    }

    private fun verifyRetainedMetadata(result: JSONObject, version: Int) {
        assertEquals(
            "retained record",
            result.getJSONArray("logs").getJSONObject(0).getString("note"),
        )
        assertEquals("old device", result.getJSONObject("metadata").getString("source"))
        val predictor = result.getJSONObject("predictor")
        assertEquals("preserve", predictor.getString("custom"))
        assertEquals(2.5, predictor.getDouble("averageDischarge"), 0.0)
        if (version == 1) assertEquals(1, predictor.getInt("stateVersion"))
        else assertFalse(predictor.has("stateVersion"))
    }

    @Test
    fun current_and_historical_appends_preserve_records_metadata_and_predictor_semantics() {
        for (version in listOf(1, 2)) {
            val original = JSONObject(document(old)).put("version", version)
                .put("metadata", JSONObject().put("source", "old device")).put(
                    "predictor",
                    JSONObject().put("averageDischarge", 2.5).put("custom", "preserve"),
                )
            val oldJson =
                original.getJSONArray("logs").getJSONObject(0).put("note", "retained record")
            if (version == 1) {
                oldJson.remove(Version2DeviceDataImporter.KEY_LOG_CURRENT)
                oldJson.remove(Version2DeviceDataImporter.KEY_LOG_REMAINING_CHARGE)
                original.remove("version")
                original.put("version", version)
            }
            val preservedOld =
                if (version == 1) old.copy(remainingChargeMicroampHours = null) else old
            val componentLog = observation.copy(
                powerMonitors = listOf(component),
                currentSource = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW",
                currentMultiplier = -10,
                currentMultiplierAutomatic = false,
            )
            val tied = observation.copy(charge = 49)
            val expected = listOf(preservedOld, componentLog, tied)
            file.writeText(original.toString())

            LogExport.appendJson(
                context,
                uri,
                sequenceOf(componentLog, tied),
            )

            val result = JSONObject(file.readText())
            assertEquals(5, result.getInt("version"))
            assertEquals(
                component.energyMicroJoules,
                result.getJSONArray("logs").getJSONObject(1).getJSONArray("powerMonitors")
                    .getJSONObject(0).getLong("energyMicroJoules"),
            )
            assertEquals(expected, decodedLogs(file.readText()))
            if (version == 1) {
                val preserved = result.getJSONArray("logs").getJSONObject(0)
                assertFalse(preserved.has(Version2DeviceDataImporter.KEY_LOG_CURRENT))
                assertFalse(preserved.has(Version2DeviceDataImporter.KEY_LOG_REMAINING_CHARGE))
            }
            verifyRetainedMetadata(result, version)
            val backup =
                DeviceDataBackup.readFromUri(context, Uri.fromFile(file), temporary.newFile())
            DeviceDataBackup.restore(
                context,
                backup,
                setOf(DeviceDataType.LOGS),
                LogImportMode.REPLACE,
            )
            assertEquals(expected, storedLogs())
        }
    }

    @Test
    fun old_target_is_migrated_with_no_pending_rows_and_current_noop_keeps_its_bytes() = runBlocking {
        val timeKey = SettingsContract.KEY_LAST_LOG_EXPORT_TIME
        val idKey = SettingsContract.KEY_LAST_LOG_EXPORT_ID
        val request = HistoryExportRequest(
            100,
            200,
            LogExportFormat.JSON,
            append = true,
            advanceWatermark = true,
        )
        preferences.edit().putLong(timeKey, 100).putLong(idKey, 17).commit()
        for (version in listOf(1, 2)) {
            val before = provider.writes
            // The old record is present only in the file. The unknown integer exceeds Long's range.
            file.writeText(
                document(old).replace(
                    "\"version\":5",
                    "\"data\":18446744073709551617,\"version\":$version",
                ),
            )
            exportHistory(context, uri, request)
            val migrated = file.readText()
            assertTrue(migrated.contains("\"data\":18446744073709551617"))
            assertEquals(5, JSONObject(migrated).getInt("version"))
            assertEquals(listOf(old), decodedLogs(migrated))
            exportHistory(context, uri, request)
            assertEquals(migrated, file.readText())
            assertEquals(before + 1, provider.writes)
            assertEquals(100L, preferences.getLong(timeKey, -1))
            assertEquals(17L, preferences.getLong(idKey, -1))
        }
    }

    @Test
    fun component_fields_can_precede_the_parent_and_are_validated_only_for_history_restore() {
        val original = """{"logs":[{"powerMonitors":[{"segment":"s","intervalMicroJoules":0,
            "sourceTimeMillis":9007199254740997,"name":"Custom rail","intervalMillis":12,"type":1,
            "energyMicroJoules":9007199254740999,"sourceElapsedMillis":1000}],"time":100,"status":100}],
            "version":3,"predictor":{"stateVersion":2}}"""
        val restored = decodedLogs(original).single().powerMonitors.single()
        assertEquals(9_007_199_254_740_999L, restored.energyMicroJoules)
        assertEquals(9_007_199_254_740_997L, restored.sourceTimeMillis)
        assertEquals(0.0, requireNotNull(restored.averagePowerMilliwatts), 0.0)
        val invalid = original.replace("\"intervalMillis\":12", "\"intervalMillis\":0")
        val backup = DeviceDataBackup.read(invalid.byteInputStream(), temporary.newFile())
        DeviceDataBackup.validate(backup, setOf(DeviceDataType.PREDICTOR_DATA))
        assertThrows(IllegalArgumentException::class.java) {
            DeviceDataBackup.validate(backup, setOf(DeviceDataType.LOGS))
        }
        val invalidPredictor = original.replace("\"stateVersion\":2", "\"stateVersion\":[]")
        val backupWithLogs =
            DeviceDataBackup.read(invalidPredictor.byteInputStream(), temporary.newFile())
        DeviceDataBackup.validate(backupWithLogs, setOf(DeviceDataType.LOGS))
        assertThrows(IllegalArgumentException::class.java) {
            DeviceDataBackup.validate(backupWithLogs, setOf(DeviceDataType.PREDICTOR_DATA))
        }
    }

    @Test
    fun empty_arrays_and_verified_zero_byte_documents_are_initialized() {
        for (initial in listOf("", document())) {
            file.writeText(initial)
            LogExport.appendJson(context, uri, sequenceOf(observation))
            assertEquals(listOf(observation), decodedLogs(file.readText()))
        }
        file.writeText("")
        LogExport.appendJson(context, uri, emptySequence())
        assertEquals(emptyList<LogRecord>(), decodedLogs(file.readText()))
        file.writeText(JSONObject(document()).put("predictor", JSONObject.NULL).toString())
        LogExport.appendJson(context, uri, sequenceOf(observation))
        assertTrue(JSONObject(file.readText()).isNull("predictor"))
    }

    @Test
    fun large_streamed_history_remains_importable_after_append() {
        val count = 20_000L
        val records = (1L..count).asSequence().map { old.copy(time = it) }
        file.outputStream().use { DeviceDataBackup.writeHistory(context, it, records) }
        val last = observation.copy(time = count + 1)

        LogExport.appendJson(context, uri, sequenceOf(last))

        val backup = DeviceDataBackup.readFromUri(context, Uri.fromFile(file), temporary.newFile())
        requireNotNull(backup.logs).getOrThrow().read { rows ->
            val iterator = rows.iterator()
            for (time in 1L..count) assertEquals(old.copy(time = time), iterator.next())
            assertEquals(last, iterator.next())
            assertFalse(iterator.hasNext())
        }
    }

    @Test
    fun no_new_records_leave_valid_document_bytes_unchanged() {
        val original = " \n" + document(old).replace(",", ", ") + "\n"
        file.writeText(original)
        LogExport.appendJson(context, uri, emptySequence())
        assertEquals(original, file.readText())
        assertEquals(0, provider.writes)
        runBlocking {
            exportHistory(
                context,
                uri,
                HistoryExportRequest(
                    Long.MAX_VALUE,
                    200,
                    LogExportFormat.JSON,
                    append = true,
                ),
            )
        }
        assertEquals(original, file.readText())
        assertEquals(0, provider.writes)
    }

    @Test
    fun invalid_or_lossy_inputs_are_rejected_without_opening_target_for_write() {
        val good = document(old)
        val rejected = listOf(
            "not JSON",
            "[]",
            "{\"version\":2}",
            "{\"version\":2,\"logs\":null}",
            """{"version":6,"logs":[]}""",
            "{\"version\":3,\"logs\":[{\"status\":100,\"time\":1,\"powerMonitors\":[{}]}]}",
            "{\"version\":2.5,\"logs\":[]}",
            "{\"version\":\"2\",\"logs\":[]}",
            "{\"version\":2,\"logs\":[{\"status\":100,\"time\":\"bad\"}]}",
            "$good {}",
            "$good trailing",
            "{version:2,logs:[]}",
            "{\"version\":2,\"logs\":[],\"metadata\":{\"x\":1,\"x\":2}}",
        )
        for (original in rejected) {
            file.writeText(original)
            assertThrows(IllegalArgumentException::class.java) {
                LogExport.appendJson(context, uri, sequenceOf(observation))
            }
            assertEquals(original, file.readText())
            assertEquals(0, provider.writes)
        }
        file.writeBytes(byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(IllegalArgumentException::class.java) {
            LogExport.appendJson(context, uri, sequenceOf(observation))
        }
        assertEquals(0, provider.writes)
    }

    @Test
    fun failed_and_null_reads_are_not_treated_as_empty_destinations() {
        val original = document(old)
        file.writeText(original)
        for (nullRead in listOf(false, true)) {
            provider.unreadable = true
            provider.nullRead = nullRead
            assertThrows(IllegalArgumentException::class.java) {
                LogExport.appendJson(context, uri, sequenceOf(observation))
            }
            assertEquals(original, file.readText())
            assertEquals(0, provider.writes)
        }
    }

    @Test
    fun bounded_input_and_output_fail_before_replacement() {
        val original = document(old)
        java.io.RandomAccessFile(file, "rw")
            .use { it.setLength(JsonLogAppend.MAX_BYTES.toLong() + 1) }
        val length = file.length()
        assertThrows(IllegalArgumentException::class.java) {
            LogExport.appendJson(context, uri, sequenceOf(observation))
        }
        assertEquals(length, file.length())
        assertEquals(0, provider.writes)
        file.writeText(original)
        assertThrows(java.io.IOException::class.java) {
            temporary.newFile().outputStream().use {
                DeviceDataBackup.prepareLogsAppend(
                    file,
                    it,
                    sequenceOf(observation),
                    original.length,
                )
            }
        }
        assertEquals(original, file.readText())
    }

    @Test
    fun failed_replacement_restores_original_and_does_not_advance_manual_watermark() {
        val original = JSONObject(document(old)).put("version", 2).toString()
        file.writeText(original)
        preferences.edit().putLong(SettingsContract.KEY_LAST_LOG_EXPORT_TIME, 100)
            .putLong(SettingsContract.KEY_LAST_LOG_EXPORT_ID, 17).commit()
        addObservation()
        provider.failWrites = 1

        assertThrows(Exception::class.java) {
            runBlocking {
                exportHistory(
                    context,
                    uri,
                    HistoryExportRequest(
                        100,
                        200,
                        LogExportFormat.JSON,
                        append = true,
                        advanceWatermark = true,
                    ),
                )
            }
        }
        assertEquals(original, file.readText())
        assertEquals(100L, preferences.getLong(SettingsContract.KEY_LAST_LOG_EXPORT_TIME, 0))
        assertEquals(17L, preferences.getLong(SettingsContract.KEY_LAST_LOG_EXPORT_ID, -1))
        assertTrue(
            File(context.filesDir, "export-recovery").listFiles().orEmpty()
                .none { it.extension == "original" },
        )
    }

    @Test
    fun interrupted_replacement_recovers_original_and_retries_using_tree_uri() = runBlocking {
        val original = JSONObject(document(old)).put("version", 2).toString()
        val timeKey = SettingsContract.KEY_LAST_LOG_EXPORT_TIME
        val idKey = SettingsContract.KEY_LAST_LOG_EXPORT_ID
        val request = HistoryExportRequest(
            100,
            200,
            LogExportFormat.JSON,
            append = true,
            advanceWatermark = true,
        )
        preferences.edit().putLong(timeKey, 100).putLong(idKey, 17).commit()
        addObservation()
        file.writeText(original)
        provider.failWrites = 2
        assertThrows(LogExportRecoveryException::class.java) {
            runBlocking { exportHistory(context, uri, request) }
        }
        val copies = File(context.filesDir, "export-recovery").listFiles().orEmpty()
            .filter { it.extension == "original" }
        assertEquals(1, copies.size)
        assertEquals(original, copies.single().readText())
        assertEquals("partial replacement", file.readText())
        assertEquals(100L, preferences.getLong(timeKey, -1))
        assertEquals(17L, preferences.getLong(idKey, -1))

        val treeUri = Uri.parse("content://json-append/tree/root/document/history")
        exportHistory(context, treeUri, request)
        assertEquals(5, JSONObject(file.readText()).getInt("version"))
        assertEquals(listOf(old, observation), decodedLogs(file.readText()))
        assertFalse(copies.single().exists())
        assertEquals(200L, preferences.getLong(timeKey, -1))
        assertTrue(preferences.getLong(idKey, -1) != 17L)
    }

    @Test
    fun verified_migration_recovers_failed_watermark_without_reappending_same_rows() = runBlocking {
        val original = JSONObject(document(old)).put("version", 2).toString()
        file.writeText(original)
        val timeKey = SettingsContract.KEY_LAST_LOG_EXPORT_TIME
        val idKey = SettingsContract.KEY_LAST_LOG_EXPORT_ID
        preferences.edit().putLong(timeKey, 100).putLong(idKey, 17).commit()
        addObservation()
        val request = HistoryExportRequest(
            100,
            200,
            LogExportFormat.JSON,
            append = true,
            advanceWatermark = true,
        )
        assertThrows(LogExportRecoveryException::class.java) {
            runBlocking { exportHistory(failedWatermarkContext(), uri, request) }
        }
        val written = file.readText()
        assertEquals(listOf(old, observation), decodedLogs(written))
        assertEquals(100L, preferences.getLong(timeKey, -1))
        assertEquals(17L, preferences.getLong(idKey, -1))
        val copy = File(context.filesDir, "export-recovery/${exportRecoveryKey(uri)}.original")
        assertEquals(original, copy.readText())

        exportHistory(context, uri, request)
        assertEquals(written, file.readText())
        assertEquals(1, provider.writes)
        val database = LogDatabase(context)
        try {
            val key = database.readExportRecords(null, Long.MAX_VALUE, null) { it.single().key }
            assertEquals(key.time, preferences.getLong(timeKey, -1))
            assertEquals(key.id, preferences.getLong(idKey, -1))
        } finally {
            database.close()
        }
        assertFalse(copy.exists())
    }

    @Test
    fun retry_uses_receipts_original_watermark_store_and_preserves_a_newer_watermark() = runBlocking {
        val autoTime = SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME
        val autoId = SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_ID
        val manualTime = SettingsContract.KEY_LAST_LOG_EXPORT_TIME
        val manualId = SettingsContract.KEY_LAST_LOG_EXPORT_ID
        val request = HistoryExportRequest(
            100,
            200,
            LogExportFormat.JSON,
            append = true,
            advanceWatermark = true,
        )
        preferences.edit().putLong(manualTime, 100).putLong(manualId, 17).commit()
        for (latest in listOf(HistoryKey(100, 9), HistoryKey(200, 21))) {
            file.writeText(document(old))
            preferences.edit().putLong(autoTime, 100).putLong(autoId, 9).commit()
            val appended = HistoryKey(200, 20)
            assertThrows(LogExportRecoveryException::class.java) {
                LogExport.appendJson(failedWatermarkContext(), uri, sequenceOf(observation)) {
                    AppendWatermark(AppendWatermarkStore.AUTOMATIC, appended)
                }
            }
            val written = file.readText()
            preferences.edit().putLong(autoTime, latest.time).putLong(autoId, latest.id)
                .commit()
            exportHistory(context, uri, request)
            val expected = if (latest.time < appended.time) appended else latest
            assertEquals(expected.time, preferences.getLong(autoTime, -1))
            assertEquals(expected.id, preferences.getLong(autoId, -1))
            assertEquals(100L, preferences.getLong(manualTime, -1))
            assertEquals(17L, preferences.getLong(manualId, -1))
            assertEquals(written, file.readText())
        }
    }

    @Test
    fun two_manual_appends_prepared_with_the_same_watermark_export_a_row_once() = runBlocking {
        file.writeText(document(old))
        addObservation()
        val request = HistoryExportRequest(
            100,
            200,
            LogExportFormat.JSON,
            append = true,
            advanceWatermark = true,
        )
        exportHistory(context, uri, request)
        val written = file.readText()
        exportHistory(context, uri, request)
        assertEquals(written, file.readText())
        assertEquals(listOf(old, observation), decodedLogs(written))
        assertEquals(1, provider.writes)
    }

    private fun failedWatermarkContext(): ContextWrapper = object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val underlying = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by underlying {
                override fun edit(): SharedPreferences.Editor {
                    val editor = underlying.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                            editor.putLong(key, value)
                        }

                        override fun commit(): Boolean = false
                    }
                }
            }
        }
    }

    @Test
    @Config(sdk = [26, 30, 35, 36])
    fun initial_export_writes_history_without_waiting_for_an_alarm() {
        Robolectric.setupContentProvider(AutoLogExportProvider::class.java, "${context.packageName}.log-export")
        file.writeText(document(old))
        addObservation()
        preferences.edit()
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_FREQUENCY, "24")
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_DIRECTORY, "content://json-append/tree/root")
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_FORMAT, "json")
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_MODE, "append")
            .commit()

        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
        val start = System.currentTimeMillis()
        val worker = AutoLogExportScheduler.startInitialExport(context)
        val scheduled = System.currentTimeMillis()
        worker.join(10_000)

        assertFalse(worker.isAlive)
        assertEquals(listOf(old, observation), decodedLogs(file.readText()))
        val next = alarms.scheduledAlarms.single().triggerAtMs
        assertTrue(next - TimeUnit.DAYS.toMillis(1) in start..scheduled)
        assertEquals(next, preferences.getLong(SettingsContract.KEY_NEXT_AUTO_LOG_EXPORT_TIME, 0))

        AutoLogExportScheduler.cancel(context)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        AutoLogExportScheduler.scheduleAfterRun(context)
        assertEquals(
            preferences.getLong(SettingsContract.KEY_NEXT_AUTO_LOG_EXPORT_TIME, 0),
            alarms.scheduledAlarms.single().triggerAtMs,
        )
    }

    @Test
    fun manual_and_automatic_append_share_json_validation_and_keep_separate_watermarks() {
        file.writeText(document(old))
        addObservation()
        preferences.edit().putLong(SettingsContract.KEY_LAST_LOG_EXPORT_TIME, 100)
            .putLong(SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME, 100)
            .putBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_FREQUENCY, "24").putString(
                SettingsContract.KEY_AUTO_LOG_EXPORT_DIRECTORY,
                "content://json-append/tree/root",
            ).putString(SettingsContract.KEY_AUTO_LOG_EXPORT_FORMAT, "json")
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_MODE, "append").commit()

        runBlocking {
            exportHistory(
                context,
                uri,
                HistoryExportRequest(
                    100,
                    200,
                    LogExportFormat.JSON,
                    append = true,
                    advanceWatermark = true,
                ),
            )
        }
        assertEquals(200L, preferences.getLong(SettingsContract.KEY_LAST_LOG_EXPORT_TIME, 0))
        assertEquals(100L, preferences.getLong(SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME, 0))
        AutoLogExporter.exportInMainProcess(context)
        assertEquals(
            listOf(old, observation, observation),
            decodedLogs(file.readText()),
        )
        assertEquals(200L, preferences.getLong(SettingsContract.KEY_LAST_LOG_EXPORT_TIME, 0))
        val automatic = preferences.getLong(SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME, 0)
        assertTrue(automatic >= 200)
        val successful = file.readText()
        Robolectric.setupContentProvider(
            AutoLogExportProvider::class.java,
            "${context.packageName}.log-export",
        )
        AutoLogExporter.export(context)
        assertEquals(successful, file.readText())
        val repeatedWatermark =
            preferences.getLong(SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME, 0)
        provider.unreadable = true
        assertFalse(AutoLogExporter.exportBeforeAutomaticLogPruning(context))
        assertEquals(
            repeatedWatermark,
            preferences.getLong(SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME, 0),
        )
        assertEquals(successful, file.readText())
        provider.unreadable = false
        val database = LogDatabase(context)
        try {
            assertEquals(listOf(observation), database.readLogRecords { it.toList() })
            assertTrue(database.hasLogsOlderThan(672))
            maintainHistory(
                672,
                database::hasLogsOlderThan,
                { AutoLogExporter.exportBeforeAutomaticLogPruning(context) },
                database::prune,
            )
            assertTrue(database.readLogRecords { it.none() })
            assertEquals(successful, file.readText())
            assertEquals(200L, preferences.getLong(SettingsContract.KEY_LAST_LOG_EXPORT_TIME, 0))
            assertTrue(
                preferences.getLong(
                    SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME,
                    0,
                ) >= repeatedWatermark,
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun automatic_export_retries_rows_committed_after_a_previous_run_including_timestamp_ties() {
        val fileOnly = old.copy(time = 50)
        file.writeText(JSONObject(document(fileOnly)).put("version", 2).toString())
        preferences.edit().putBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_FREQUENCY, "24").putString(
                SettingsContract.KEY_AUTO_LOG_EXPORT_DIRECTORY,
                "content://json-append/tree/root",
            ).putString(SettingsContract.KEY_AUTO_LOG_EXPORT_FORMAT, "json")
            .putString(SettingsContract.KEY_AUTO_LOG_EXPORT_MODE, "append").commit()
        val database = LogDatabase(context)
        try {
            database.addLogs(sequenceOf(old))
            AutoLogExporter.exportInMainProcess(context)
            assertEquals(
                old.time,
                preferences.getLong(SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME, -1),
            )

            val tied = old.copy(charge = 49, powerMonitors = listOf(component))
            database.addLogs(sequenceOf(tied, observation))
            AutoLogExporter.exportInMainProcess(context)
            val exported = file.readText()
            val latest = database.readExportRecords(null, Long.MAX_VALUE, null) { it.last().key }
            assertEquals(
                latest.time,
                preferences.getLong(SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME, -1),
            )
            assertEquals(
                latest.id,
                preferences.getLong(SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_ID, -1),
            )
            AutoLogExporter.exportInMainProcess(context)
            assertEquals(exported, file.readText())
            assertEquals(listOf(fileOnly, old, tied, observation), decodedLogs(file.readText()))
        } finally {
            database.close()
        }
    }

    private class ExportProvider(private val target: File) : ContentProvider() {
        var unreadable = false
        var nullRead = false
        var failWrites = 0
        var writes = 0
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/json"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            ),
        ).apply {
            addRow(arrayOf("history", LogExport.appendFileName(LogExportFormat.JSON)))
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            if (mode == "r") {
                if (unreadable) {
                    if (nullRead) return null
                    throw FileNotFoundException("Storage unavailable")
                }
                return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            writes++
            if (failWrites > 0) {
                failWrites--
                target.writeText("partial replacement")
                return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            return ParcelFileDescriptor.open(
                target,
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            )
        }
    }
}
