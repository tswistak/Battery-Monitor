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
package codes.swistak.batterymonitor.alarms

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.test.platform.app.InstrumentationRegistry
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.backup.AlarmBackup
import codes.swistak.batterymonitor.alarms.backup.Version2AlarmImporter
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels
import codes.swistak.batterymonitor.testsupport.awaitCondition
import codes.swistak.batterymonitor.testsupport.runOnMain
import codes.swistak.batterymonitor.ui.alarms.AlarmChannelSaveAction
import codes.swistak.batterymonitor.ui.alarms.AlarmDraft
import codes.swistak.batterymonitor.ui.alarms.AlarmsState
import codes.swistak.batterymonitor.ui.alarms.AlarmsViewModel
import codes.swistak.batterymonitor.ui.alarms.editThresholdInput
import codes.swistak.batterymonitor.ui.alarms.restoreDraft
import codes.swistak.batterymonitor.ui.alarms.toBundle
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class AlarmDatabaseInstrumentedTest {
    private lateinit var context: Context
    private lateinit var directory: File
    private lateinit var database: AlarmDatabase

    @Before
    fun setUp() {
        val testContext = InstrumentationRegistry.getInstrumentation().targetContext
        directory =
            File(testContext.cacheDir, "grouped-alarms-${System.nanoTime()}").apply { mkdirs() }
        context = object : ContextWrapper(testContext) {
            override fun getDatabasePath(name: String) = File(directory, name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)

            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: android.database.DatabaseErrorHandler?,
            ) = SQLiteDatabase.openOrCreateDatabase(
                getDatabasePath(name).path,
                factory,
                errorHandler,
            )
        }
        database = AlarmDatabase(context)
    }

    @After
    fun tearDown() {
        database.close()
        directory.deleteRecursively()
    }

    private fun rows() = database.getAlarmRules()
    private fun group(type: String, threshold: Int? = null) =
        projectAlarms(rows()).types.single { it.definition.type == type }.alarms.single {
            threshold == null ||
                it.threshold == threshold
        }

    private fun sql(statement: String) {
        SQLiteDatabase.openDatabase(
            context.getDatabasePath("alarms.db").path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { it.execSQL(statement) }
    }

    private fun assumeIsolatedChannels(manager: NotificationManager) {
        assumeFalse(
            "The isolated alarm database requires a clean notification environment",
            manager.notificationChannels.any { it.id.startsWith("alarm_settings_") } ||
                manager.activeNotifications.any {
                    it.id == 7 && (
                        it.tag == null || it.tag.startsWith(
                            "alarm:",
                        )
                        )
                },
        )
    }

    @Test
    fun recovering_a_dedicated_threshold_restores_its_own_tone_and_importance() {
        val manager = context.getSystemService(NotificationManager::class.java)
        assumeIsolatedChannels(manager)
        val type = "charge_drops"
        val parentId = "test-silent-${UUID.randomUUID()}"
        val customId = "alarm_settings_${UUID.randomUUID()}"
        val customSettings = AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS)
        val tone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        try {
            manager.createNotificationChannel(
                NotificationChannel(parentId, "Silent parent", NotificationManager.IMPORTANCE_HIGH)
                    .apply { setSound(null, null) },
            )
            val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            manager.createNotificationChannel(
                NotificationChannel(
                    customId,
                    "Audible threshold",
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                    .apply { setSound(tone, audio) },
            )
            database.saveSharedSettings(type, null, AlarmConfiguration(channelId = parentId))
            val alarmId = database.saveThreshold(type, "17", emptyList())
            database.saveCustomSettings(
                group(type, 17),
                null,
                AlarmConfiguration(customSettings, customId),
            )
            manager.deleteNotificationChannel(customId)
            assertNull(manager.getNotificationChannel(customId))

            assertEquals(customId, NotificationChannels.ensureAlarmChannel(context, type, alarmId))
            val recovered = requireNotNull(manager.getNotificationChannel(customId))
            assertEquals(tone, recovered.sound)
            assertEquals(NotificationManager.IMPORTANCE_DEFAULT, recovered.importance)
            assertNull(manager.getNotificationChannel(parentId).sound)
        } finally {
            manager.deleteNotificationChannel(customId)
            manager.deleteNotificationChannel(parentId)
        }
    }

    @Test
    fun switching_stream_on_a_blocked_silent_channel_preserves_both_settings_in_android() {
        val type = "charge_drops"
        val manager = context.getSystemService(NotificationManager::class.java)
        assumeIsolatedChannels(manager)
        val source = NotificationChannel(
            "test-blocked-${UUID.randomUUID()}",
            "Blocked source",
            NotificationManager.IMPORTANCE_NONE,
        ).apply { setSound(null, null) }
        val original = AlarmConfiguration(channelId = source.id)
        try {
            manager.createNotificationChannel(source)
            database.saveSharedSettings(type, null, original)
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                original,
                AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS),
                replacementConfirmed = true,
            )
            val channelId = requireNotNull(database.getSnapshot().shared.getValue(type).channelId)
            assertFalse(source.id == channelId)
            val registered = requireNotNull(manager.getNotificationChannel(channelId))
            assertEquals(NotificationManager.IMPORTANCE_NONE, registered.importance)
            assertNull(registered.sound)
            assertEquals(AudioAttributes.USAGE_ALARM, registered.audioAttributes.usage)
            assertEquals(
                AudioAttributes.CONTENT_TYPE_SONIFICATION,
                registered.audioAttributes.contentType,
            )
        } finally {
            database.getSnapshot().shared[type]?.channelId?.let(manager::deleteNotificationChannel)
            manager.deleteNotificationChannel(source.id)
        }
    }

    @Test
    fun reads_never_create_events_and_first_on_creates_only_one_persistent_record() {
        assertTrue(rows().isEmpty())
        assertEquals(8, projectAlarms(rows()).types.size)
        assertTrue(rows().isEmpty())
        database.setLogicalEnabled("fully_charged", emptyList(), true)
        val original = group("fully_charged")
        database.setLogicalEnabled(original.type, original.members, false)
        val disabled = group("fully_charged")
        database.setLogicalEnabled(disabled.type, disabled.members, true)
        assertEquals(original.memberIds, group("fully_charged").memberIds)
        assertEquals(1, rows().size)
    }

    @Test
    fun singleton_and_threshold_switches_update_every_legacy_copy_atomically() {
        for (type in listOf("fully_charged", "charge_drops")) {
            database.addAlarm(false, type, if (type == "charge_drops") "020" else "legacy")
            database.addAlarm(true, type, if (type == "charge_drops") "20" else "")
            val original = group(type)
            assertTrue(original.enabled)
            database.setLogicalEnabled(type, original.members, false)
            assertTrue(rows().filter { it.type == type }.none { it.enabled })
            database.setLogicalEnabled(type, group(type).members, true)
            assertTrue(rows().filter { it.type == type }.all { it.enabled })
            assertEquals(original.memberIds, group(type).memberIds)
        }
    }

    @Test
    fun editing_preserves_ids_individual_flags_and_legacy_columns_and_deletion_removes_every_copy() {
        database.addAlarm(
            false,
            "charge_drops",
            "020",
            "content://legacy/a",
            vibrate = true,
            lights = false,
        )
        database.addAlarm(
            true,
            "charge_drops",
            "20",
            "content://legacy/b",
            vibrate = false,
            lights = true,
        )
        database.addAlarm(true, "charge_drops", "15")
        database.addAlarm(false, "charge_rises", "19")
        val original = group("charge_drops", 20)
        val untouched = rows().filter { it.id !in original.memberIds }
        database.saveThreshold("charge_drops", "19", original.members)
        val edited = group("charge_drops", 19)
        assertEquals(original.memberIds, edited.memberIds)
        assertEquals(listOf(false, true), edited.members.map { it.enabled })
        database.getAllAlarms(true)!!.use { cursor ->
            cursor.moveToFirst()
            assertEquals(
                "content://legacy/a",
                cursor.getString(cursor.getColumnIndexOrThrow("ringtone")),
            )
            assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("vibrate")))
            assertEquals(0, cursor.getInt(cursor.getColumnIndexOrThrow("lights")))
        }
        database.deleteLogicalAlarm(edited.members)
        assertEquals(untouched, rows())
    }

    @Test
    fun canonical_collisions_are_checked_in_the_transaction_for_both_new_and_edited_thresholds() {
        database.saveThreshold("charge_drops", "20", emptyList())
        val first = rows()
        assertTrue(first.single().enabled)
        assertThrows(AlarmCollisionException::class.java) {
            database.saveThreshold(
                "charge_drops",
                "020",
                emptyList(),
            )
        }
        database.saveThreshold("charge_drops", "15", emptyList())
        assertThrows(AlarmCollisionException::class.java) {
            database.saveThreshold(
                "charge_drops",
                "20",
                group("charge_drops", 15).members,
            )
        }
        database.saveThreshold("charge_rises", "20", emptyList())
        assertEquals(3, rows().size)
    }

    @Test
    fun partial_SQL_failure_rolls_back_every_member_and_retry_does_not_duplicate_records() {
        database.addAlarm(true, "charge_drops", "20")
        database.addAlarm(false, "charge_drops", "020")
        val before = rows()
        val original = group("charge_drops")
        sql(
            "CREATE TRIGGER fail_second BEFORE UPDATE ON alarms WHEN OLD._id=${before.last().id} BEGIN SELECT RAISE(ABORT, 'injected failure'); END",
        )
        assertThrows(Exception::class.java) {
            database.setLogicalEnabled(
                "charge_drops",
                original.members,
                false,
            )
        }
        assertEquals(before, rows())
        assertThrows(Exception::class.java) {
            database.saveThreshold(
                "charge_drops",
                "19",
                original.members,
            )
        }
        assertEquals(before, rows())
        sql("DROP TRIGGER fail_second")
        database.saveThreshold("charge_drops", "19", original.members)
        assertEquals(before.map { it.copy(threshold = "19") }, rows())
    }

    @Test
    fun stale_drafts_cannot_recreate_deleted_or_imported_members() {
        database.saveThreshold("charge_drops", "20", emptyList())
        val original = group("charge_drops")
        database.deleteLogicalAlarm(original.members)
        assertThrows(AlarmConflictException::class.java) {
            database.saveThreshold(
                "charge_drops",
                "19",
                original.members,
            )
        }
        assertTrue(rows().isEmpty())
        database.addAlarm(true, "charge_drops", "20")
        val beforeImport = group("charge_drops")
        assertTrue(
            database.replaceAllAlarms(
                listOf(
                    AlarmRecord(false, "charge_drops", "20"),
                    AlarmRecord(true, "charge_drops", "020"),
                ),
            ),
        )
        val imported = rows()
        assertThrows(AlarmConflictException::class.java) {
            database.setLogicalEnabled(
                "charge_drops",
                beforeImport.members,
                false,
            )
        }
        assertEquals(imported, rows())
        assertEquals(1, projectAlarms(imported).enabledCount)
    }

    @Test
    fun migrating_a_version_five_database_preserves_all_rows_ids_flags_and_legacy_columns() {
        database.close()
        val databaseFile = context.getDatabasePath("alarms.db")
        assertTrue(databaseFile.delete())
        val before = AlarmDatabase.SUPPORTED_TYPES.mapIndexed { index, type ->
            AlarmRule(
                id = index * 3 + 2,
                enabled = type != "fully_charged",
                type = type,
                threshold = when (type) {
                    "charge_rises", "charge_drops" -> "23"
                    "temp_rises", "temp_drops" -> "451"
                    else -> ""
                },
            )
        } + listOf(
            AlarmRule(31, false, "temp_rises", "451"),
            AlarmRule(32, true, "unknown_type", "invalid"),
        )
        SQLiteDatabase.openOrCreateDatabase(databaseFile, null).use { legacy ->
            legacy.execSQL(
                """CREATE TABLE alarms (_id INTEGER PRIMARY KEY, enabled INTEGER, type STRING,
                    threshold STRING, ringtone STRING, vibrate INTEGER, lights INTEGER)""",
            )
            for ((id, enabled, type, threshold) in before) {
                legacy.execSQL(
                    "INSERT INTO alarms VALUES (?,?,?,?,?,1,0)",
                    arrayOf<Any>(
                        id,
                        if (enabled) 1 else 0,
                        type,
                        threshold,
                        "content://saved/tone",
                    ),
                )
            }
            legacy.version = 5
        }
        database = AlarmDatabase(context)
        assertEquals(AlarmSnapshot(before), database.getSnapshot())
        SQLiteDatabase.openDatabase(
            context.getDatabasePath("alarms.db").path,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use {
            assertEquals(6, it.version)
            it.rawQuery(
                "SELECT ringtone,vibrate,lights FROM alarms",
                null,
            ).use { cursor ->
                assertEquals(before.size, cursor.count)
                while (cursor.moveToNext()) {
                    assertEquals("content://saved/tone", cursor.getString(0))
                    assertEquals(1, cursor.getInt(1))
                    assertEquals(0, cursor.getInt(2))
                }
            }
        }
        database.deleteLogicalAlarm(listOf(before.last()))
        assertTrue(database.saveThreshold("charge_drops", "22", emptyList()) > before.last().id)
    }

    @Test
    fun grouped_threshold_settings_inherit_override_survive_edits_and_return_to_inheritance() {
        database.addAlarm(false, "charge_drops", "017")
        database.addAlarm(true, "charge_drops", "17")
        val inheritedId = database.saveThreshold("charge_drops", "15", emptyList())
        val threshold = group("charge_drops", 17)
        val type = threshold.type
        assertEquals(AlarmConfiguration(), database.getSnapshot().effective(type, threshold.id))

        val shared = AlarmConfiguration(AlarmSoundSettings(playback = AlarmPlayback.REPEAT))
        database.saveSharedSettings(type, null, shared)
        val custom = shared.copy(channelId = "local-threshold")
        database.saveCustomSettings(threshold, null, custom)
        val editedCustom = custom.copy(sound = AlarmSoundSettings())
        database.saveCustomSettings(threshold, custom, editedCustom)
        val updatedShared = AlarmConfiguration(
            shared.sound.copy(volumeCategory = AlarmVolumeCategory.ALARMS),
            "local-type",
        )
        database.saveSharedSettings(type, shared, updatedShared)

        database.saveThreshold(type, "19", threshold.members)
        database.setLogicalEnabled(type, group(type, 19).members, false)
        database.close()
        database = AlarmDatabase(context)
        val reopened = database.getSnapshot()
        val edited = group(type, 19)
        assertEquals(threshold.memberIds, edited.memberIds)
        assertFalse(edited.enabled)
        assertEquals(mapOf(threshold.id to editedCustom), reopened.custom)
        assertEquals(editedCustom, reopened.effective(type, threshold.id))
        assertEquals(updatedShared, reopened.effective(type, inheritedId))

        database.saveCustomSettings(edited, editedCustom, null)
        assertEquals(updatedShared, database.getSnapshot().effective(type, threshold.id))
        assertTrue(database.getSnapshot().custom.isEmpty())
        database.saveCustomSettings(edited, null, editedCustom)
        database.deleteLogicalAlarm(edited.members)
        assertTrue(database.getSnapshot().custom.isEmpty())
        assertTrue(database.saveThreshold(type, "19", emptyList()) > threshold.id)
        assertThrows(AlarmConflictException::class.java) {
            database.saveCustomSettings(edited, null, editedCustom)
        }
    }

    @Test
    fun invalid_records_are_retained_until_explicitly_disabled_or_deleted() {
        database.addAlarm(true, "charge_drops", "not a number")
        database.addAlarm(true, "future_type", "12")
        val before = rows()
        assertEquals(before, projectAlarms(before).invalid)
        database.setLogicalEnabled(before.first().type, listOf(before.first()), false)
        assertEquals(before.first().copy(enabled = false), rows().first())
        database.deleteLogicalAlarm(listOf(rows().first()))
        assertEquals(listOf(before.last()), rows())
    }

    @Test
    fun draft_parcel_round_trip_retains_raw_text_members_flags_locale_and_unit() {
        val draft = AlarmDraft(
            id = 4,
            type = "temp_drops",
            threshold = "",
            thresholdInput = "-",
            members = listOf(
                AlarmRule(4, false, "temp_drops", "451"),
                AlarmRule(7, true, "temp_drops", "0451"),
            ),
            originalThreshold = "451",
            initialInput = "113,2",
            inputLocale = "pl",
            inputFahrenheit = true,
        )
        val parcel = android.os.Parcel.obtain()
        val bundle = draft.toBundle()
        bundle.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        val restored = Bundle.CREATOR.createFromParcel(parcel)
        parcel.recycle()
        assertEquals(draft, restoreDraft(restored))
        val handle = SavedStateHandle(mapOf("alarm_draft" to restored, "alarm_original" to bundle))
        assertEquals(draft, restoreDraft(handle["alarm_draft"]))
        assertEquals("451", editThresholdInput(draft, "113,2").threshold)
    }

    // Actual SAF export from the published 1.7.3 APK
    private val legacyBackup =
        """{"version":2,"alarms":[{"enabled":true,"type":"fully_charged","threshold":""},{"enabled":false,"type":"charging_limit_met","threshold":""},{"enabled":true,"type":"discharging_limit_met","threshold":""},{"enabled":false,"type":"charge_drops","threshold":"17"},{"enabled":true,"type":"charge_rises","threshold":"83"},{"enabled":false,"type":"temp_drops","threshold":"94"},{"enabled":true,"type":"temp_rises","threshold":"378"},{"enabled":false,"type":"health_failure","threshold":""},{"enabled":false,"type":"charge_rises","threshold":"61"}]}"""

    @Test
    fun actual_1_7_3_backup_imports_all_eight_types_and_exports_the_same_portable_records() {
        val file = File(directory, "standalone-alarms.json").apply { writeText(legacyBackup) }
        val uri = Uri.fromFile(file)
        assertEquals(
            9,
            AlarmBackup.restore(context, database, AlarmBackup.readFromUri(context, uri)),
        )
        val imported = database.getAllAlarmRecords()
        assertEquals(8, imported.map { it.type }.distinct().size)
        assertEquals(
            listOf(true, false, true, false, true, false, true, false, false),
            imported.map { it.enabled },
        )
        assertEquals(listOf("", "", "", "17", "83", "94", "378", "", "61"), imported.map { it.threshold })
        val exported = AlarmBackup.exportToJson(database)
        assertEquals(AlarmBackup.SCHEMA_VERSION, exported.getInt("version"))
        val portable = exported.getJSONArray("alarms")
        val oldReader = (0 until portable.length()).map { index ->
            val record = portable.getJSONObject(index)
            assertEquals(setOf("enabled", "type", "threshold"), record.keys().asSequence().toSet())
            Version2AlarmImporter.restore(
                mapOf(
                    "enabled" to record.getBoolean("enabled"),
                    "type" to record.getString("type"),
                    "threshold" to record.getString("threshold"),
                ),
            )
        }
        assertEquals(imported, oldReader)
        AlarmBackup.writeToUri(context, uri, exported)
        val currentBackup = AlarmBackup.readFromUri(context, uri)
        assertEquals(AlarmBackup.SCHEMA_VERSION, currentBackup.version)
        assertEquals(9, AlarmBackup.restore(context, database, currentBackup))
        assertEquals(imported, database.getAllAlarmRecords())
        assertEquals(
            9,
            AlarmBackup.importFromJson(
                context,
                database,
                JSONObject(legacyBackup).put("version", 1).toString(),
            ),
        )
        assertEquals(imported, database.getAllAlarmRecords())
    }

    @Test
    fun backup_duplicates_remain_portable_and_their_logical_switch_has_no_hidden_active_copy() {
        val backup = JSONObject(legacyBackup)
        backup.getJSONArray("alarms").put(
            JSONObject().put("enabled", true).put("type", "charge_drops").put("threshold", "017"),
        )
        backup.getJSONArray("alarms").put(
            JSONObject().put("enabled", false).put("type", "fully_charged").put("threshold", ""),
        )
        assertEquals(11, AlarmBackup.importFromJson(context, database, backup.toString()))
        assertEquals(5, projectAlarms(rows()).enabledCount)
        assertEquals(2, group("charge_drops", 17).members.size)
        val ids = rows().map { it.id }
        database.setLogicalEnabled("charge_drops", group("charge_drops", 17).members, false)
        assertTrue(rows().filter { it.type == "charge_drops" }.none { it.enabled })
        assertEquals(ids, rows().map { it.id })
        val exported = AlarmBackup.exportToJson(database).toString()
        assertEquals(11, AlarmBackup.importFromJson(context, database, exported))
        assertTrue(rows().filter { it.type == "charge_drops" }.none { it.enabled })
        assertEquals(2, group("fully_charged").members.size)
        assertEquals(4, projectAlarms(rows()).enabledCount)
    }

    @Test
    fun bad_backup_and_failed_replacement_leave_the_existing_database_intact() {
        AlarmBackup.importFromJson(context, database, legacyBackup)
        val original = rows()
        for (bad in listOf(
            "not json",
            "{}",
            "{\"version\":2,\"alarms\":[{\"type\":\"unknown\"}]}",
        )) {
            assertThrows(Exception::class.java) {
                AlarmBackup.importFromJson(
                    context,
                    database,
                    bad,
                )
            }
            assertEquals(original, rows())
        }
        sql(
            "CREATE TRIGGER fail_import BEFORE INSERT ON alarms WHEN NEW.type='temp_rises' BEGIN SELECT RAISE(ABORT, 'injected import failure'); END",
        )
        assertThrows(Exception::class.java) {
            AlarmBackup.importFromJson(
                context,
                database,
                legacyBackup,
            )
        }
        assertEquals(original, rows())
        sql("DROP TRIGGER fail_import")
        assertEquals(
            0,
            AlarmBackup.importFromJson(context, database, "{\"version\":2,\"alarms\":[]}"),
        )
        assertTrue(rows().isEmpty())
    }

    private fun model(handle: SavedStateHandle = SavedStateHandle()): AlarmsViewModel {
        val app = object : Application() {
            init {
                attachBaseContext(context)
            }
        }
        return AlarmsViewModel(app, handle)
    }

    private fun main(action: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(action)

    private fun idle(model: AlarmsViewModel, condition: (AlarmsState) -> Boolean = { !it.loading && !it.busy }) =
        awaitCondition({ "Timed out waiting for alarm state: ${model.state.value}" }) {
            runOnMain { condition(model.state.value) }
        }

    @Test
    fun threshold_settings_report_the_registered_stream_until_the_user_repairs_it() {
        val manager = context.getSystemService(NotificationManager::class.java)
        assumeIsolatedChannels(manager)
        val type = "charge_drops"
        val oldId = "alarm_settings_${UUID.randomUUID()}"
        val request = AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS)
        val configuration = AlarmConfiguration(request, oldId)
        val thresholdId = database.saveThreshold(type, "17", emptyList())
        val threshold = group(type, 17)
        val tone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        try {
            val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            manager.createNotificationChannel(
                NotificationChannel(
                    oldId,
                    "Existing threshold",
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                    .apply { setSound(tone, attributes) },
            )
            database.saveCustomSettings(threshold, null, configuration)
            val viewModel = model()
            main { viewModel.refresh() }
            idle(viewModel)
            val mismatch =
                requireNotNull(viewModel.state.value.channelFor(type, thresholdId)?.usageMismatch)
            assertEquals(AlarmVolumeCategory.ALARMS, mismatch.requested)
            assertEquals(AudioAttributes.USAGE_NOTIFICATION, mismatch.registeredUsage)

            fun save(action: AlarmChannelSaveAction) {
                main {
                    viewModel.saveAlarmSettings(
                        type,
                        threshold,
                        configuration,
                        request,
                        action,
                    ) {}
                }
                idle(viewModel)
            }
            save(AlarmChannelSaveAction.SAVE)
            assertEquals(mismatch, viewModel.state.value.savedUsageMismatch)
            assertEquals(R.string.alarms_volume_mismatch, viewModel.state.value.notice)
            assertEquals(configuration, database.getSnapshot().custom.getValue(thresholdId))

            save(AlarmChannelSaveAction.REPAIR)
            val repaired = database.getSnapshot().custom.getValue(thresholdId)
            assertFalse(oldId == repaired.channelId)
            assertEquals(request, repaired.sound)
            val newChannel =
                requireNotNull(manager.getNotificationChannel(requireNotNull(repaired.channelId)))
            assertEquals(tone, newChannel.sound)
            assertEquals(AudioAttributes.USAGE_ALARM, newChannel.audioAttributes.usage)
            assertNull(viewModel.state.value.channelFor(type, thresholdId)?.usageMismatch)
            assertNull(viewModel.state.value.savedUsageMismatch)
        } finally {
            database.getSnapshot().custom[thresholdId]?.channelId?.let(manager::deleteNotificationChannel)
            manager.deleteNotificationChannel(oldId)
        }
    }

    @Test
    fun view_model_reloads_once_per_commit_and_never_saves_while_typing_or_refreshing() {
        val model = model()
        val reloads = AtomicInteger()
        main { model.refresh() }
        idle(model)
        main {
            model.beginThreshold(
                "charge_drops",
                false,
                Locale.US,
            )
            model.changeDraftInput("17")
        }
        assertTrue(rows().isEmpty())
        assertEquals(0, reloads.get())
        main {
            model.saveDraft { reloads.incrementAndGet() }
            model.saveDraft { reloads.incrementAndGet() }
        }
        idle(model)
        assertEquals(1, reloads.get())
        assertEquals(R.string.alarms_saved, model.state.value.notice)
        main { model.clearNotice() }
        assertNull(model.state.value.notice)
        assertTrue(rows().single().enabled)
        val group = group("charge_drops")
        main { model.setEnabled(group.type, group, false) { reloads.incrementAndGet() } }
        idle(model)
        main {
            model.beginDraft(
                group.id,
                false,
                Locale.US,
            )
            model.changeDraftInput("19")
            model.saveDraft { reloads.incrementAndGet() }
        }
        idle(model)
        assertEquals(3, reloads.get())
        assertEquals(R.string.alarms_saved, model.state.value.notice)
        assertFalse(rows().single().enabled)
        assertEquals(group.id, rows().single().id)
        assertEquals("19", rows().single().threshold)
        main { model.refresh() }
        idle(model)
        assertEquals(3, reloads.get())
    }

    @Test
    fun successful_commit_with_failed_reload_emits_only_the_truthful_warning() {
        val model = model()
        main { model.refresh() }
        idle(model)
        main {
            model.beginThreshold("charge_drops", false, Locale.US)
            model.changeDraftInput("17")
            model.saveDraft { error("Injected reload failure") }
        }
        idle(model)
        assertEquals("17", rows().single().threshold)
        assertEquals(R.string.alarms_saved_reload_failed, model.state.value.notice)
        assertNull(model.state.value.draft)
        main {
            model.clearNotice()
            model.reportSettingsFailure()
        }
        assertEquals(R.string.alarms_settings_unavailable, model.state.value.notice)
    }

    @Test
    fun discarding_add_edit_and_invalid_drafts_clears_restoration_without_mutating_alarms() {
        database.saveThreshold("charge_drops", "17", emptyList())
        val saved = group("charge_drops")
        database.setLogicalEnabled(saved.type, saved.members, false)
        val original = rows()
        val handle = SavedStateHandle()
        val model = model(handle)
        main { model.refresh() }
        idle(model)
        for ((edit, input) in listOf(false to "19", true to "20", false to "", true to "")) {
            main {
                if (edit) model.beginDraft(saved.id, false, Locale.US)
                else model.beginThreshold("charge_drops", false, Locale.US)
                model.changeDraftInput(input)
                model.discardDraft()
            }
            assertEquals(original, rows())
            assertNull(model.state.value.draft)
            assertNull(model.state.value.notice)
            assertNull(model.state.value.error)
            assertNull(model.state.value.collisionId)
            assertFalse(model.state.value.draftConflict)
            assertFalse(model.hasUnsavedChanges)
            assertNull(model(handle).state.value.draft)
        }
        main { model.beginDraft(saved.id, false, Locale.US) }
        assertEquals("17", model.state.value.draft!!.thresholdInput)
        assertFalse(model.state.value.draft!!.enabled)
    }

    @Test
    fun view_model_keeps_failed_draft_and_retry_commits_once_without_success_on_failure() {
        val model = model()
        val reloads = AtomicInteger()
        main { model.refresh() }
        idle(model)
        main {
            model.beginThreshold(
                "temp_drops",
                false,
                Locale.forLanguageTag("pl"),
            )
            model.changeDraftInput("-4,2")
        }
        sql("CREATE TRIGGER fail_save BEFORE INSERT ON alarms BEGIN SELECT RAISE(ABORT, 'injected save failure'); END")
        main { model.saveDraft { reloads.incrementAndGet() } }
        idle(model)
        assertEquals("-4,2", model.state.value.draft!!.thresholdInput)
        assertNotNull(model.state.value.error)
        assertNull(model.state.value.notice)
        assertEquals(0, reloads.get())
        assertTrue(rows().isEmpty())
        sql("DROP TRIGGER fail_save")
        main { model.saveDraft { reloads.incrementAndGet() } }
        idle(model)
        assertEquals(1, reloads.get())
        assertNull(model.state.value.draft)
        assertEquals("-42", rows().single().threshold)
    }

    @Test
    fun first_read_error_is_unknown_and_stale_snapshot_blocks_mutations_until_retry() {
        database.close()
        val path = context.getDatabasePath("alarms.db")
        val saved = File(directory, "saved.db")
        assertTrue(path.renameTo(saved))
        assertTrue(path.mkdir())
        val model = model()
        main { model.refresh() }
        idle(model)
        assertNull(model.state.value.enabledCount)
        assertFalse(model.state.value.canMutate)
        assertNotNull(model.state.value.readError)
        assertTrue(path.delete())
        assertTrue(saved.renameTo(path))
        database = AlarmDatabase(context)
        database.saveThreshold("charge_drops", "17", emptyList())
        main { model.refresh() }
        idle(model)
        assertEquals(1, model.state.value.enabledCount)
        val thresholdId = rows().single().id
        main {
            model.beginDraft(thresholdId, false, Locale.US)
            model.changeDraftInput("19")
        }
        val draft = requireNotNull(model.state.value.draft)
        database.close()
        assertTrue(path.renameTo(saved))
        assertTrue(path.mkdir())
        main { model.refresh() }
        idle(model)
        assertEquals(1, model.state.value.enabledCount)
        assertFalse(model.state.value.canMutate)
        assertNotNull(model.state.value.readError)
        assertEquals(draft, model.state.value.draft)
        main {
            model.setEnabled(
                "fully_charged",
                null,
                true,
            ) { fail("Reload on rejected mutation") }
        }
        assertTrue(path.delete())
        assertTrue(saved.renameTo(path))
        database = AlarmDatabase(context)
        assertEquals(1, rows().size)
        database.setLogicalEnabled("fully_charged", emptyList(), true)
        val savedRules = rows()
        main { model.refresh() }
        idle(model)
        assertTrue(model.state.value.canMutate)
        assertEquals(2, model.state.value.enabledCount)
        assertEquals(draft, model.state.value.draft)
        assertEquals(savedRules, rows())
    }

    @Test
    fun conflict_refresh_preserves_the_draft_and_reopening_uses_the_current_saved_threshold() {
        val type = "charge_drops"
        val id = database.saveThreshold(type, "17", emptyList())
        database.setLogicalEnabled(type, group(type).members, false)
        val model = model()
        main { model.refresh() }
        idle(model)
        main {
            model.beginDraft(id, false, Locale.US)
            model.changeDraftInput("19")
        }
        val draft = requireNotNull(model.state.value.draft)
        database.saveThreshold(type, "23", group(type).members)
        val changed = rows()

        main { model.saveDraft { fail("Stale draft must not save") } }
        idle(model) { it.draftConflict && !it.loading && !it.busy }
        assertNull(model.state.value.error)
        main { model.refresh() }
        idle(model)
        assertTrue(model.state.value.draftConflict)
        assertEquals(draft, model.state.value.draft)
        assertEquals(changed, model.state.value.rules)
        main {
            model.saveDraft { fail("Conflicting draft must not save") }
            model.deleteDraft { fail("Conflicting draft must not delete") }
            model.discardDraft()
        }
        assertNull(model.state.value.draft)
        assertEquals(changed, rows())

        main { model.beginDraft(id, false, Locale.US) }
        val reopened = requireNotNull(model.state.value.draft)
        assertEquals("23", reopened.thresholdInput)
        assertFalse(reopened.enabled)
        database.deleteLogicalAlarm(group(type).members)
        main { model.refresh() }
        idle(model)
        assertTrue(model.state.value.draftConflict)
        assertEquals(reopened, model.state.value.draft)
        main {
            model.discardDraft()
            model.openLegacyAlarm(id)
        }
        assertEquals(R.string.alarms_missing_rule, model.state.value.notice)
        assertNull(model.state.value.draft)
        assertTrue(rows().isEmpty())
    }
}
