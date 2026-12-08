package codes.swistak.batterymonitor.alarms.backup

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.media.AudioAttributes
import codes.swistak.batterymonitor.alarms.AlarmConfiguration
import codes.swistak.batterymonitor.alarms.AlarmDatabase
import codes.swistak.batterymonitor.alarms.AlarmSoundSettings
import codes.swistak.batterymonitor.alarms.AlarmVolumeCategory
import codes.swistak.batterymonitor.alarms.projectAlarms
import codes.swistak.batterymonitor.monitoring.notifications.AlarmChannelRegistrationException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNotificationManager

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    application = Application::class,
    shadows = [AlarmChannelRestoreTest.RejectingNotificationManager::class],
)
class AlarmChannelRestoreTest {
    @Test
    fun `restore reuses a local threshold channel that already has the requested attributes`() {
        val context = RuntimeEnvironment.getApplication()
        val database = AlarmDatabase(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val type = "charge_drops"
        val id = "alarm_settings_existing"
        try {
            database.saveThreshold(type, "17", emptyList())
            val alarm =
                projectAlarms(database.getAlarmRules()).types.single { it.definition.type == type }.alarms.single()
            database.saveCustomSettings(alarm, null, AlarmConfiguration(AlarmSoundSettings(), id))
            val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            manager.createNotificationChannel(
                NotificationChannel(id, id, NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(
                        null,
                        audio,
                    )
                },
            )
            val backup = JSONObject(
                """{
                "version":3, "alarms":[{"enabled":true,"type":"charge_drops","threshold":"17"}],
                "customSettings":[{"type":"charge_drops","threshold":17,"volumeCategory":"ALARMS"}]
            }""",
            )
            val preview = AlarmBackup.parseImport(backup)

            assertFalse(AlarmBackup.mayReplaceChannels(context, preview))
            AlarmBackup.restore(context, database, preview)

            val settings = database.getSnapshot().custom.values.single()
            assertEquals(id, settings.channelId)
            assertEquals(AlarmVolumeCategory.ALARMS, settings.sound.volumeCategory)
            assertEquals(listOf(id), manager.notificationChannels.map { it.id })
        } finally {
            database.close()
            context.deleteDatabase("alarms.db")
        }
    }

    @Test
    fun `restore verifies missing retained channels before committing and respects the destination sound on retry`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        val shadow = Shadow.extract<RejectingNotificationManager>(manager)
        val type = "charge_drops"
        val missingId = "alarm_settings_missing"
        val database = AlarmDatabase(context)
        try {
            database.saveThreshold(type, "17", emptyList())
            val alarm =
                projectAlarms(database.getAlarmRules()).types.single { it.definition.type == type }.alarms.single()
            val settings = AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.MEDIA)
            database.saveCustomSettings(
                alarm,
                null,
                AlarmConfiguration(settings, missingId),
            )
            val recoveredId = "alarm_settings_existing_shared"
            database.saveSharedSettings(
                "fully_charged",
                null,
                AlarmConfiguration(channelId = recoveredId),
            )
            shadow.rememberedChannel = NotificationChannel(
                recoveredId,
                "Independent shared alarm",
                NotificationManager.IMPORTANCE_LOW,
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    type,
                    type,
                    NotificationManager.IMPORTANCE_NONE,
                ).apply { setSound(null, null) },
            )
            val before = database.getSnapshot()
            val backup = """{
                "version":3, "alarms":[{"enabled":false,"type":"charge_drops","threshold":"17"}],
                "sharedSettings":{"charge_drops":{"volumeCategory":"ALARMS"}},
                "customSettings":[{"type":"charge_drops","threshold":17,"volumeCategory":"MEDIA"}]
            }"""

            shadow.rejectId = missingId
            assertThrows(AlarmChannelRegistrationException::class.java) {
                AlarmBackup.importFromJson(context, database, backup, allowChannelChanges = true)
            }
            assertEquals(before, database.getSnapshot())
            assertEquals(
                setOf(type, recoveredId),
                manager.notificationChannels.map { it.id }.toSet(),
            )
            assertEquals(
                NotificationManager.IMPORTANCE_LOW,
                manager.getNotificationChannel(recoveredId).importance,
            )

            shadow.rejectId = null
            AlarmBackup.importFromJson(
                context,
                database,
                backup.replace("MEDIA", "NOTIFICATIONS"),
                allowChannelChanges = true,
            )
            val restored = database.getSnapshot()
            assertFalse(restored.rules.single().enabled)
            for ((configuration, usage) in listOf(
                restored.shared.getValue(type) to AudioAttributes.USAGE_ALARM,
                restored.custom.values.single() to AudioAttributes.USAGE_NOTIFICATION,
            )) {
                val channel =
                    requireNotNull(manager.getNotificationChannel(requireNotNull(configuration.channelId)))
                assertEquals(NotificationManager.IMPORTANCE_NONE, channel.importance)
                assertNull(channel.sound)
                assertEquals(usage, channel.audioAttributes.usage)
                assertEquals(
                    AudioAttributes.CONTENT_TYPE_SONIFICATION,
                    channel.audioAttributes.contentType,
                )
            }
        } finally {
            database.close()
            context.deleteDatabase("alarms.db")
        }
    }

    @Test
    fun `restoring a different stream copies the blocked silent channel recovered by Android`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        val shadow = Shadow.extract<RejectingNotificationManager>(manager)
        val type = "charge_drops"
        val retainedId = "alarm_settings_previously_deleted"
        val database = AlarmDatabase(context)
        try {
            database.saveSharedSettings(type, null, AlarmConfiguration(channelId = retainedId))
            // The original shared channel is audible. Android remembers different settings for the retained ID.
            manager.createNotificationChannel(
                NotificationChannel(
                    type,
                    type,
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
            shadow.rememberedChannel = NotificationChannel(
                retainedId,
                type,
                NotificationManager.IMPORTANCE_NONE,
            ).apply { setSound(null, null) }
            val backup =
                """{"version":3,"alarms":[],"sharedSettings":{"charge_drops":{"volumeCategory":"ALARMS"}}}"""
            AlarmBackup.importFromJson(context, database, backup, allowChannelChanges = true)
            val id = requireNotNull(database.getSnapshot().shared.getValue(type).channelId)
            val restored = requireNotNull(manager.getNotificationChannel(id))
            assertEquals(NotificationManager.IMPORTANCE_NONE, restored.importance)
            assertNull(restored.sound)
            assertEquals(AudioAttributes.USAGE_ALARM, restored.audioAttributes.usage)
            assertNull(manager.getNotificationChannel(retainedId))
        } finally {
            database.close()
            context.deleteDatabase("alarms.db")
        }
    }

    @Implements(NotificationManager::class)
    class RejectingNotificationManager : ShadowNotificationManager() {
        var rejectId: String? = null
        var rememberedChannel: NotificationChannel? = null

        @Implementation
        public override fun createNotificationChannel(channel: NotificationChannel) {
            if (channel.id != rejectId) {
                super.createNotificationChannel(
                    rememberedChannel?.takeIf { it.id == channel.id }
                        ?: channel,
                )
            }
        }
    }
}
