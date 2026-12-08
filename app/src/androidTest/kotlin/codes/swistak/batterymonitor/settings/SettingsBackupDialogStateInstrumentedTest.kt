/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.settings

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentHostCallback
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.AlarmDatabase
import codes.swistak.batterymonitor.alarms.AlarmRecord
import codes.swistak.batterymonitor.alarms.backup.AlarmBackup
import codes.swistak.batterymonitor.devicebackup.GeneralBackup
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.settings.backup.SettingsBackup
import codes.swistak.batterymonitor.ui.settings.SettingsDialog
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SettingsBackupDialogStateInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var directory: File
    private lateinit var context: Context
    private lateinit var application: Application
    private val store = ViewModelStore()
    private val models = mutableMapOf<SettingsFragment, SettingsOperationViewModel>()

    @Before
    fun setUp() {
        val target = instrumentation.targetContext
        directory =
            File(target.cacheDir, "backup-dialog-test-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = directory
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                target.getSharedPreferences("${directory.name}-$name", mode)

            override fun deleteSharedPreferences(name: String): Boolean =
                target.deleteSharedPreferences("${directory.name}-$name")

            override fun getDatabasePath(name: String) = File(directory, name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)

            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?,
            ) = SQLiteDatabase.openOrCreateDatabase(
                getDatabasePath(name).path,
                factory,
                errorHandler,
            )

            override fun sendBroadcast(intent: Intent) = Unit
        }
        application = object : Application() {
            init {
                attachBaseContext(context)
            }
        }
    }

    @After
    fun tearDown() {
        main { store.clear() }
        for (name in listOf(SettingsContract.SETTINGS_FILE, directory.name, "picker-result-test")) {
            context.deleteSharedPreferences(name)
        }
        directory.deleteRecursively()
    }

    @Test
    fun preview_reparses_cached_data_after_restoration_without_large_bundle_payloads() {
        val original =
            """{"version":2,"logs":[],"predictor":{"stateVersion":2}}""" + " ".repeat(200_000)
        val source = File(directory, "source.json").apply { writeText(original) }
        val first = fragment()
        read(first, request(6), Uri.fromFile(source))
        complete(first)
        assertEquals(context.getString(R.string.pref_import_device_data), choices(first).title)
        val saved = save(first)
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(saved)
            assertTrue("Backup payload must not enter the saved Bundle", parcel.dataSize() < 4096)
        } finally {
            parcel.recycle()
        }
        source.writeText("invalid document changed after preview")
        val restored = restore(saved)
        complete(restored)
        assertEquals(choices(first).options, choices(restored).options)
        cancel(restored)
        assertNull(save(restored).getBundle("settings_backup_dialog"))
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("settings-import-") })
    }

    @Test
    fun oversized_standalone_source_rolls_back_the_preview_cache() {
        val source = File(directory, "oversized-source")
        RandomAccessFile(source, "rw").use {
            it.setLength(GeneralBackup.MAX_ENTRY_BYTES.toLong() + 1)
        }
        val fragment = fragment()
        val request = request(6)
        read(fragment, request, Uri.fromFile(source))
        complete(fragment)
        assertTrue(dialog(fragment) is SettingsDialog.Message)
        assertNull(save(fragment).getBundle("settings_backup_dialog"))
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("settings-import-") })
    }

    @Test
    fun settings_and_alarm_limits_apply_during_cache_copy_and_again_after_recreation() {
        val settings =
            context.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
        assertTrue(settings.edit().putBoolean(SettingsContract.KEY_ENABLE_LOGGING, true).commit())
        val oldAlarm = AlarmRecord(true, "charge_rises", "83")
        val database = AlarmDatabase(context)
        try {
            assertTrue(database.replaceAllAlarms(listOf(oldAlarm)))
            val entries = listOf(
                Triple(
                    2,
                    SettingsBackup.MAX_IMPORT_BYTES,
                    R.string.invalid_settings_file,
                ) to """{"version":${SettingsBackup.SCHEMA_VERSION + 1},"settings":{"enable_logging":false}}""",
                Triple(
                    4,
                    AlarmBackup.MAX_IMPORT_BYTES,
                    R.string.invalid_alarms_file,
                ) to """{"version":${AlarmBackup.SCHEMA_VERSION + 1},"alarms":[]}""",
            )
            for ((entry, json) in entries) {
                val (code, limit, error) = entry
                val exact = json + " ".repeat(limit - json.toByteArray().size)
                val source =
                    File(directory, "bounded-source-$code").apply { writeText("$exact ") }
                val rejected = fragment()
                read(rejected, request(code), Uri.fromFile(source))
                val outcome = complete(rejected)
                assertEquals(
                    "Backup source is too large",
                    outcome.result.exceptionOrNull()?.message,
                )
                assertEquals(
                    context.getString(error),
                    (dialog(rejected) as SettingsDialog.Message).message,
                )
                assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("settings-import-") })

                source.writeText(exact)
                val first = fragment()
                read(first, request(code), Uri.fromFile(source))
                complete(first)
                assertTrue(dialog(first) is SettingsDialog.Confirm)
                val saved = save(first)
                val cache = File(
                    directory,
                    saved.getBundle("settings_backup_dialog")!!.getString("cache")!!,
                )
                val reopened = restore(saved)
                complete(reopened)
                assertTrue(dialog(reopened) is SettingsDialog.Confirm)

                cache.appendText(" ")
                val rejectedAfterRecreation = restore(saved)
                complete(rejectedAfterRecreation)
                assertEquals(
                    context.getString(error),
                    (dialog(rejectedAfterRecreation) as SettingsDialog.Message).message,
                )
                assertFalse(cache.exists())
            }
            assertTrue(settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, false))
            assertEquals(listOf(oldAlarm), database.getAllAlarmRecords())
        } finally {
            database.close()
        }
    }

    @Test
    fun device_log_mode_restores_selected_data_and_cancellation_performs_no_import() {
        val source = File(directory, "source.json").apply {
            writeText("""{"version":2,"logs":[],"predictor":{"stateVersion":2}}""")
        }
        val first = fragment()
        read(first, request(6), Uri.fromFile(source))
        complete(first)
        val preview = choices(first)
        main {
            closeForConfirmation(first)
            preview.onConfirm(setOf(0))
        }
        val saved = save(first)
        assertEquals(
            listOf("LOGS"),
            saved.getBundle("settings_backup_dialog")!!.getStringArrayList("selected"),
        )
        val restored = restore(saved)
        complete(restored)
        assertEquals(context.getString(R.string.log_import_mode_title), choices(restored).title)
        assertEquals(
            listOf("LOGS"),
            save(restored).getBundle("settings_backup_dialog")!!.getStringArrayList("selected"),
        )
        cancel(restored)
        assertNull(models.getValue(restored).outcome)
        assertFalse(models.getValue(restored).busy)
    }

    @Test
    fun confirmed_device_history_survives_dialog_close_and_releases_the_cache_after_restore() {
        val source = File(directory, "history.json").apply {
            writeText("""{"version":1,"logs":[{"status":3,"charge":72,"time":1700000000000}]}""")
        }
        val fragment = fragment()
        main {
            SettingsFragment::class.java.getDeclaredField("mSharedPreferences")
                .apply { isAccessible = true }
                .set(fragment, context.getSharedPreferences(directory.name, Context.MODE_PRIVATE))
        }
        val request = request(6)
        read(fragment, request, Uri.fromFile(source))
        complete(fragment)
        val preview = choices(fragment)
        main {
            closeForConfirmation(fragment)
            preview.onConfirm(setOf(0))
        }
        val mode = choices(fragment)
        main {
            closeForConfirmation(fragment)
            mode.onConfirm(setOf(1))
        }
        complete(fragment)
        assertEquals(
            context.getString(R.string.device_data_imported_dialog),
            (dialog(fragment) as SettingsDialog.Message).message,
        )
        val database = LogDatabase(context)
        try {
            assertEquals(
                listOf(LogRecord(3, 72, 1_700_000_000_000L, null, null)),
                database.readLogRecords { it.toList() },
            )
        } finally {
            database.close()
        }
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("settings-import-") })
    }

    @Test
    fun general_backup_log_mode_restores_selection_from_the_cached_archive() {
        val source = File(directory, "source.zip")
        ZipOutputStream(source.outputStream()).use { output ->
            for ((name, body) in mapOf(
                "metadata.json" to """{"version":1,"files":["device-specific.json"]}""",
                "device-specific.json" to """{"version":2,"logs":[],"predictor":{"stateVersion":2}}""",
            )) {
                output.putNextEntry(ZipEntry(name))
                output.write(body.toByteArray(Charsets.UTF_8))
                output.closeEntry()
            }
        }
        val first = fragment()
        read(first, request(9), Uri.fromFile(source))
        complete(first)
        val preview = choices(first)
        main {
            closeForConfirmation(first)
            preview.onConfirm(setOf(0))
        }
        val restored = restore(save(first))
        complete(restored)
        assertEquals(context.getString(R.string.log_import_mode_title), choices(restored).title)
        assertEquals(
            listOf("LOGS"),
            save(restored).getBundle("settings_backup_dialog")!!.getStringArrayList("selected"),
        )
        cancel(restored)
    }

    @Test
    fun general_backup_preview_restores_valid_sections_independently_after_recreation() {
        val settings =
            context.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
        val oldAlarm = AlarmRecord(true, "charge_rises", "81")
        val importedAlarm = AlarmRecord(false, "charge_drops", "17")
        fun alarms(): List<AlarmRecord> {
            val database = AlarmDatabase(context)
            return try {
                database.getAllAlarmRecords()
            } finally {
                database.close()
            }
        }
        for (brokenIndex in listOf(0, 1)) {
            assertTrue(
                settings.edit().putString(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER, "1")
                    .putBoolean(SettingsContract.KEY_ENABLE_LOGGING, true).commit(),
            )
            val database = AlarmDatabase(context)
            try {
                assertTrue(database.replaceAllAlarms(listOf(oldAlarm)))
            } finally {
                database.close()
            }
            val source = generalBackupSource(
                settings = if (brokenIndex ==
                    0
                ) "invalid JSON"
                else """{"version":${SettingsBackup.SCHEMA_VERSION + 1},"settings":{"enable_logging":false}}""",
                alarms = if (brokenIndex ==
                    1
                ) "invalid JSON"
                else """{"version":${AlarmBackup.SCHEMA_VERSION + 1},"alarms":[{"enabled":false,"type":"charge_drops","threshold":"17"}]}""",
            )

            val invalidSelection = fragment()
            read(invalidSelection, request(9), Uri.fromFile(source))
            complete(invalidSelection)
            val invalidPreview = choices(invalidSelection)
            assertEquals(
                listOf(
                    context.getString(R.string.settings_activity_subtitle),
                    context.getString(R.string.alarm_settings),
                ),
                invalidPreview.options,
            )
            assertTrue(
                invalidPreview.message.orEmpty()
                    .contains(context.getString(R.string.settings_file_version_warning)),
            )
            main {
                closeForConfirmation(invalidSelection)
                invalidPreview.onConfirm(setOf(0, 1))
            }
            complete(invalidSelection)
            assertEquals(
                context.getString(R.string.invalid_general_backup_file),
                (dialog(invalidSelection) as SettingsDialog.Message).message,
            )
            assertTrue(settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, false))
            assertEquals(listOf(oldAlarm), alarms())
            assertNoImportCache()

            val first = fragment()
            read(first, request(9), Uri.fromFile(source))
            complete(first)
            val restored = restore(save(first))
            complete(restored)
            val preview = choices(restored)
            assertEquals(invalidPreview.options, preview.options)
            main {
                closeForConfirmation(restored)
                preview.onConfirm(setOf(1 - brokenIndex))
            }
            complete(restored)
            assertEquals(
                context.getString(R.string.general_backup_imported),
                (dialog(restored) as SettingsDialog.Message).message,
            )
            assertEquals(
                brokenIndex == 0,
                settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true),
            )
            assertEquals(
                listOf(if (brokenIndex == 0) importedAlarm else oldAlarm),
                alarms(),
            )
            assertNoImportCache()
        }
    }

    @Test
    fun general_backup_preview_rejects_incomplete_or_oversized_archives() {
        val validSettings = """{"version":4,"settings":{}}"""
        val validAlarms = """{"version":2,"alarms":[]}"""
        val incomplete = generalBackupSource(validSettings, validAlarms)
        RandomAccessFile(incomplete, "rw").use { it.setLength(it.length() - 22L) }
        val oversized = generalBackupSource(
            validSettings + " ".repeat(SettingsBackup.MAX_IMPORT_BYTES),
            validAlarms,
        )
        for (source in listOf(incomplete, oversized)) {
            val fragment = fragment()
            read(fragment, request(9), Uri.fromFile(source))
            complete(fragment)
            assertEquals(
                context.getString(R.string.invalid_general_backup_file),
                (dialog(fragment) as SettingsDialog.Message).message,
            )
            assertNull(save(fragment).getBundle("settings_backup_dialog"))
            assertNoImportCache()
        }
    }

    private fun generalBackupSource(settings: String, alarms: String): File =
        File.createTempFile("general-backup-", ".zip", directory).also { source ->
            ZipOutputStream(source.outputStream()).use { output ->
                for ((name, body) in mapOf(
                    "metadata.json" to """{"version":1,"files":["settings.json","alarms.json"]}""",
                    "settings.json" to settings,
                    "alarms.json" to alarms,
                )) {
                    output.putNextEntry(ZipEntry(name))
                    output.write(body.toByteArray(Charsets.UTF_8))
                    output.closeEntry()
                }
            }
        }

    private fun assertNoImportCache() {
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("settings-import-") })
    }

    @Test
    fun csv_mode_and_newer_schema_warnings_restore_and_missing_cache_fails_safely() {
        for ((code, body) in listOf(
            7 to
                "Date,Time,Status,Charge,Temperature,Temperature F,Voltage\n" +
                "8/10/26,1:00:00 PM,Discharging,50,30.0,86.0,4.0\n",
            2 to """{"version":${SettingsBackup.SCHEMA_VERSION + 1},"settings":{}}""",
            4 to """{"version":${AlarmBackup.SCHEMA_VERSION + 1},"alarms":[]}""",
        )) {
            val source = File(directory, "source-$code").apply { writeText(body) }
            val first = fragment()
            read(first, request(code), Uri.fromFile(source))
            complete(first)
            val saved = save(first)
            val restored = restore(saved)
            complete(restored)
            if (code == 7) assertEquals(
                context.getString(R.string.log_import_mode_title),
                choices(restored).title,
            )
            else assertTrue(dialog(restored) is SettingsDialog.Confirm)
            val cacheName = saved.getBundle("settings_backup_dialog")!!.getString("cache")!!
            File(directory, cacheName).delete()
            val unavailable = restore(saved)
            complete(unavailable)
            assertTrue(dialog(unavailable) is SettingsDialog.Message)
            assertNull(save(unavailable).getBundle("settings_backup_dialog"))
            cancel(restored)
        }
    }

    @Test
    fun document_result_uses_saved_request_and_cancellation_releases_the_picker() {
        val first = fragment()
        val pending = SettingsFragment::class.java.getDeclaredField("pendingDocumentRequest")
            .apply { isAccessible = true }
        main { pending.setInt(first, 2) }
        val saved = save(first)
        assertEquals(2, saved.getInt("document_request"))
        val restored = fragment()
        main {
            pending.setInt(restored, saved.getInt("document_request"))
            SettingsFragment::class.java.getDeclaredMethod(
                "handleDocumentResult",
                Int::class.javaPrimitiveType,
                Intent::class.java,
            ).apply { isAccessible = true }.invoke(restored, Activity.RESULT_CANCELED, null)
        }
        assertEquals(0, save(restored).getInt("document_request"))
        assertNull(dialog(restored))
        assertFalse(models.getValue(restored).busy)

        val source = File(directory, "picker-settings.json").apply {
            writeText("""{"version":${SettingsBackup.SCHEMA_VERSION + 1},"settings":{}}""")
        }
        main {
            pending.setInt(restored, saved.getInt("document_request"))
            SettingsFragment::class.java.getDeclaredField("mSharedPreferences")
                .apply { isAccessible = true }.set(
                    restored,
                    context.getSharedPreferences("picker-result-test", Context.MODE_PRIVATE),
                )
            SettingsFragment::class.java.getDeclaredMethod(
                "handleDocumentResult",
                Int::class.javaPrimitiveType,
                Intent::class.java,
            ).apply { isAccessible = true }.invoke(
                restored,
                Activity.RESULT_OK,
                Intent().setData(Uri.fromFile(source)),
            )
        }
        complete(restored)
        assertEquals(0, save(restored).getInt("document_request"))
        assertTrue(dialog(restored) is SettingsDialog.Confirm)
        assertEquals(2, save(restored).getBundle("settings_backup_dialog")!!.getInt("request"))
        cancel(restored)
    }

    @Test
    fun malformed_and_unreadable_import_errors_survive_recreation_until_acknowledged() {
        val malformed = File(directory, "malformed-device.json").apply { writeText("invalid JSON") }
        val unreadable = File(directory, "missing-device.json")
        for ((source, expected) in listOf(
            malformed to R.string.invalid_device_data_file,
            unreadable to R.string.history_operation_failed,
        )) {
            val original = fragment()
            read(original, request(6), Uri.fromFile(source))
            complete(original)
            assertEquals(
                context.getString(expected),
                (dialog(original) as SettingsDialog.Message).message,
            )
            assertNull(models.getValue(original).outcome)
            assertNull(save(original).getBundle("settings_backup_dialog"))

            val restored = restore(save(original))
            assertEquals(
                context.getString(expected),
                (dialog(restored) as SettingsDialog.Message).message,
            )
            cancel(restored)
            assertNull(save(restored).getBundle("settings_dialog"))
            val acknowledged = restore(save(restored))
            assertNull(dialog(acknowledged))
            assertNull(models.getValue(acknowledged).outcome)
        }
    }

    @Test
    fun an_empty_device_archive_uses_a_message_and_cancelled_work_has_no_error() {
        val source = File(directory, "empty-device.json").apply { writeText("""{"version":2}""") }
        val empty = fragment()
        read(empty, request(6), Uri.fromFile(source))
        complete(empty)
        assertEquals(
            context.getString(R.string.device_data_file_empty),
            (dialog(empty) as SettingsDialog.Message).message,
        )
        assertNull(save(empty).getBundle("settings_backup_dialog"))

        val cancelled = fragment()
        main {
            models.getValue(cancelled).start(
                SettingsOperationAction.ReadDeviceData,
                R.string.invalid_device_data_file,
            ) { throw CancellationException("Test cancellation") }
        }
        complete(cancelled)
        assertNull(dialog(cancelled))
        assertNull(models.getValue(cancelled).outcome)
        assertNull(save(cancelled).getBundle("settings_dialog"))
    }

    @Test
    fun queued_preference_callback_does_not_touch_detached_settings() {
        val fragment = fragment()
        val name = "detached-settings-callback-${UUID.randomUUID()}"
        val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val deliveries = AtomicInteger()
        val observer = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == SettingsContract.KEY_ENABLE_LOGGING) deliveries.incrementAndGet()
        }
        val added = Fragment::class.java.getDeclaredField("mAdded").apply { isAccessible = true }
        val host = Fragment::class.java.getDeclaredField("mHost").apply { isAccessible = true }
        try {
            main {
                SettingsFragment::class.java.getDeclaredField("mSharedPreferences")
                    .apply { isAccessible = true }.set(fragment, preferences)
                added.setBoolean(fragment, true)
                preferences.registerOnSharedPreferenceChangeListener(fragment)
                preferences.registerOnSharedPreferenceChangeListener(observer)
                var committed = false
                val writer = Thread {
                    committed =
                        preferences.edit().putBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)
                            .commit()
                }
                writer.start()
                writer.join()
                assertTrue(committed)
                // SharedPreferences already queued the original listener snapshot on this main thread.
                preferences.unregisterOnSharedPreferenceChangeListener(fragment)
                preferences.unregisterOnSharedPreferenceChangeListener(observer)
                added.setBoolean(fragment, false)
                host.set(fragment, null)
            }
            instrumentation.waitForIdleSync()
            assertEquals(1, deliveries.get())
            assertNull(dialog(fragment))
            assertFalse(models.getValue(fragment).busy)
            assertNull(models.getValue(fragment).outcome)
        } finally {
            preferences.unregisterOnSharedPreferenceChangeListener(fragment)
            preferences.unregisterOnSharedPreferenceChangeListener(observer)
            context.deleteSharedPreferences(name)
        }
    }

    private fun fragment(): SettingsFragment {
        lateinit var result: SettingsFragment
        main {
            result = SettingsFragment()
            val host = object :
                FragmentHostCallback<Context>(context, Handler(Looper.getMainLooper()), 0) {
                override fun onGetHost(): Context = context
            }
            Fragment::class.java.getDeclaredField("mHost").apply { isAccessible = true }
                .set(result, host)
            val model = SettingsOperationViewModel(application)
            SettingsFragment::class.java.getDeclaredField("applicationContext")
                .apply { isAccessible = true }.set(result, context)
            SettingsFragment::class.java.getDeclaredField("operationModel")
                .apply { isAccessible = true }.set(result, model)
            SettingsFragment::class.java.getDeclaredField("mSharedPreferences")
                .apply { isAccessible = true }.set(
                    result,
                    context.getSharedPreferences(
                        SettingsContract.SETTINGS_FILE,
                        Context.MODE_PRIVATE,
                    ),
                )
            models[result] = model
            store.put("backup-${models.size}", model)
        }
        return result
    }

    private fun request(code: Int) = Bundle().apply {
        putString("action", "backup_import")
        putInt("request", code)
        putString("cache", "settings-import-${UUID.randomUUID()}.backup")
        putString("stage", "preview")
    }

    private fun read(fragment: SettingsFragment, request: Bundle, source: Uri?) {
        main {
            SettingsFragment::class.java.getDeclaredMethod(
                "readBackupImport",
                Bundle::class.java,
                Uri::class.java,
            ).apply { isAccessible = true }.invoke(fragment, request, source)
        }
    }

    private fun complete(fragment: SettingsFragment): SettingsOperationOutcome {
        val model = models.getValue(fragment)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (model.outcome == null && System.nanoTime() < deadline) Thread.sleep(20)
        assertNotNull("Backup read must complete", model.outcome)
        lateinit var outcome: SettingsOperationOutcome
        main {
            outcome = requireNotNull(model.takeOutcome())
            SettingsFragment::class.java.getDeclaredMethod(
                "handleOperationOutcome",
                SettingsOperationOutcome::class.java,
            ).apply { isAccessible = true }.invoke(fragment, outcome)
        }
        return outcome
    }

    private fun save(fragment: SettingsFragment) = Bundle().also {
        main { fragment.onSaveInstanceState(it) }
    }

    private fun restore(saved: Bundle) = fragment().also { fragment ->
        main {
            saved.getBundle("settings_dialog")?.let { request ->
                SettingsFragment::class.java.getDeclaredMethod("restoreDialog", Bundle::class.java)
                    .apply { isAccessible = true }.invoke(fragment, request)
            }
        }
    }

    private fun cancel(fragment: SettingsFragment) {
        main { dismiss(fragment) }
        instrumentation.waitForIdleSync()
    }

    private fun dialog(fragment: SettingsFragment): SettingsDialog? {
        var result: SettingsDialog? = null
        main {
            result = SettingsFragment::class.java.getDeclaredMethod("getDialog")
                .apply { isAccessible = true }.invoke(fragment) as SettingsDialog?
        }
        return result
    }

    private fun choices(fragment: SettingsFragment) = dialog(fragment) as SettingsDialog.Choices

    private fun dismiss(fragment: SettingsFragment) {
        SettingsFragment::class.java.getDeclaredMethod("dismissSettingsDialog")
            .apply { isAccessible = true }.invoke(fragment)
    }

    private fun closeForConfirmation(fragment: SettingsFragment) {
        SettingsFragment::class.java.getDeclaredMethod("closeSettingsDialogForConfirmation")
            .apply { isAccessible = true }.invoke(fragment)
    }

    private fun main(action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                action()
            } catch (caught: Throwable) {
                failure = caught
            }
        }
        failure?.let { throw it }
    }
}
