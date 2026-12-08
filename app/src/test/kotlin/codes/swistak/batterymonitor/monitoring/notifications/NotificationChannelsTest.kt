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

    You should have received a copy of the GNU General Public License
    along with this program. If not, see <https://www.gnu.org/licenses/>.
*/
package codes.swistak.batterymonitor.monitoring.notifications

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import android.content.res.Configuration
import android.database.sqlite.SQLiteException
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.LocaleList
import android.os.Parcel
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.AlarmConfiguration
import codes.swistak.batterymonitor.alarms.AlarmDatabase
import codes.swistak.batterymonitor.alarms.AlarmPlayback
import codes.swistak.batterymonitor.alarms.AlarmSoundSettings
import codes.swistak.batterymonitor.alarms.AlarmVolumeCategory
import codes.swistak.batterymonitor.alarms.projectAlarms
import codes.swistak.batterymonitor.monitoring.MonitoringDesiredState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
    qualifiers = "en",
    shadows = [NotificationChannelsTest.CountingNotificationManager::class],
)
class NotificationChannelsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val shadow get() = Shadow.extract<CountingNotificationManager>(manager)
    private val expectedNames = linkedMapOf(
        "main_004" to R.string.main_notif_chan_name,
        "live_update_001" to R.string.live_updates_notif_chan_name,
        "fully_charged" to R.string.alarm_type_fully_charged,
        "charging_limit_met" to R.string.alarm_type_charging_target_reached,
        "discharging_limit_met" to R.string.alarm_type_discharging_target_reached,
        "charge_drops" to R.string.alarm_type_charge_drops,
        "charge_rises" to R.string.alarm_type_charge_rises,
        "temp_drops" to R.string.alarm_type_temperature_drops,
        "temp_rises" to R.string.alarm_type_temperature_rises,
        "health_failure" to R.string.alarm_type_health_failure,
    )

    @After
    fun removeTestChannels() {
        manager.notificationChannels.map { it.id }.forEach(manager::deleteNotificationChannel)
        context.deleteDatabase("alarms.db")
        manager.deleteNotificationChannel("unowned")
        manager.deleteNotificationChannelGroup("alarms")
    }

    @Test
    @Config(sdk = [26], qualifiers = "pl")
    fun `full registration creates every original channel with its localized name and defaults`() {
        NotificationChannels.ensureChannelsCreated(context)

        assertEquals(expectedNames.keys, manager.notificationChannels.map { it.id }.toSet())
        val group = manager.notificationChannelGroups.single { it.id == "alarms" }
        assertEquals(context.getString(R.string.channel_group_name_alarms), group.name.toString())
        for ((id, resource) in expectedNames) {
            val channel = requireNotNull(manager.getNotificationChannel(id))
            assertEquals(context.getString(resource), channel.name.toString())
            assertEquals(Notification.VISIBILITY_PUBLIC, channel.lockscreenVisibility)
            if (id == "main_004" || id == "live_update_001") {
                assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
                assertNull(channel.sound)
                assertNull(channel.audioAttributes)
                assertFalse(channel.shouldShowLights())
                assertFalse(channel.shouldVibrate())
                assertFalse(channel.canShowBadge())
                assertNull(channel.group)
            } else {
                assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
                assertEquals(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    channel.sound,
                )
                assertEquals(
                    AudioAttributes.USAGE_NOTIFICATION,
                    channel.audioAttributes.usage,
                )
                assertEquals(
                    AudioAttributes.CONTENT_TYPE_SONIFICATION,
                    channel.audioAttributes.contentType,
                )
                assertTrue(channel.shouldShowLights())
                assertEquals(-0xcc4a1b, channel.lightColor)
                assertTrue(channel.shouldVibrate())
                assertEquals(
                    listOf(0L, 500L, 500L, 500L, 500L, 1000L, 1000L, 1000L, 1000L),
                    channel.vibrationPattern.toList(),
                )
                assertTrue(channel.canShowBadge())
                assertEquals("alarms", channel.group)
            }
        }

        val registrations = shadow.channelUpdates to shadow.groupUpdates
        NotificationChannels.refreshExistingChannelNames(context)
        NotificationChannels.ensureChannelsCreated(context)
        assertEquals(registrations, shadow.channelUpdates to shadow.groupUpdates)
    }

    @Test
    fun `early foreground registration creates only the minimal main channel and keeps its settings`() {
        NotificationChannels.ensureForegroundChannelCreated(context)

        assertEquals(setOf("main_004"), manager.notificationChannels.map { it.id }.toSet())
        assertNull(manager.notificationChannelGroups.firstOrNull { it.id == "alarms" })
        val main = requireNotNull(manager.getNotificationChannel("main_004"))
        assertEquals(context.getString(R.string.main_notif_chan_name), main.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_LOW, main.importance)
        assertNull(main.sound)
        assertFalse(main.shouldShowLights())
        assertFalse(main.shouldVibrate())
        assertFalse(main.canShowBadge())
        assertEquals(
            NotificationChannel(
                "baseline",
                "Baseline",
                NotificationManager.IMPORTANCE_LOW,
            ).lockscreenVisibility,
            main.lockscreenVisibility,
        )
        val before = copyChannel(main)

        NotificationChannels.ensureChannelsCreated(context)

        assertEquals(expectedNames.keys, manager.notificationChannels.map { it.id }.toSet())
        assertEquals(before, manager.getNotificationChannel("main_004"))
    }

    @Test
    fun `refresh follows the current locale while preserving all existing channel settings`() {
        manager.createNotificationChannelGroup(
            NotificationChannelGroup(
                "alarms",
                "Old alarms",
            ).apply {
                description = "Preserved group description"
            },
        )
        for (id in expectedNames.keys) {
            val silentChannel = id == "main_004" || id == "live_update_001"
            manager.createNotificationChannel(
                NotificationChannel(
                    id,
                    "Old name: $id",
                    if (silentChannel) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Preserved description: $id"
                    setSound(
                        Uri.parse("content://test/custom-tone"),
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
                    )
                    enableLights(silentChannel)
                    lightColor = 0xff556677.toInt()
                    vibrationPattern = longArrayOf(0, 137, 251)
                    enableVibration(silentChannel)
                    setShowBadge(silentChannel)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    if (!silentChannel) group = "alarms"
                },
            )
        }
        val expected = expectedNames.mapValues { (id, _) ->
            copyChannel(requireNotNull(manager.getNotificationChannel(id)))
        }
        shadow.channelUpdates = 0
        shadow.groupUpdates = 0
        assertFalse(MonitoringDesiredState.read(context))

        NotificationChannels.refreshExistingChannelNames(context)

        assertFalse(MonitoringDesiredState.read(context))
        assertLocalizedNamesAndPreservedSettings(context, expected)
        assertEquals(expectedNames.size, shadow.channelUpdates)
        assertEquals(1, shadow.groupUpdates)
        NotificationChannels.refreshExistingChannelNames(context)
        NotificationChannels.ensureChannelsCreated(context)
        assertEquals(expectedNames.size, shadow.channelUpdates)
        assertEquals(1, shadow.groupUpdates)

        val polish =
            context.createConfigurationContext(
                Configuration(context.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags("pl"))
                },
            )
        assertNotEquals(
            context.getString(R.string.main_notif_chan_name),
            polish.getString(R.string.main_notif_chan_name),
        )

        NotificationChannels.refreshExistingChannelNames(polish)

        assertLocalizedNamesAndPreservedSettings(polish, expected)
        val localizedShadow = Shadow.extract<CountingNotificationManager>(
            polish.getSystemService(NotificationManager::class.java),
        )
        val localizedRegistrations = localizedShadow.channelUpdates to localizedShadow.groupUpdates
        NotificationChannels.refreshExistingChannelNames(polish)
        NotificationChannels.ensureChannelsCreated(polish)
        assertEquals(
            localizedRegistrations,
            localizedShadow.channelUpdates to localizedShadow.groupUpdates,
        )
    }

    @Test
    fun `name refresh never creates missing application channels or changes an unowned channel`() {
        manager.createNotificationChannel(
            NotificationChannel("unowned", "Leave this name", NotificationManager.IMPORTANCE_MIN),
        )
        val before = copyChannel(requireNotNull(manager.getNotificationChannel("unowned")))
        val registrations = shadow.channelUpdates to shadow.groupUpdates

        NotificationChannels.refreshExistingChannelNames(context)

        expectedNames.keys.forEach { assertNull(manager.getNotificationChannel(it)) }
        assertNull(manager.notificationChannelGroups.firstOrNull { it.id == "alarms" })
        assertEquals(before, manager.getNotificationChannel("unowned"))
        assertEquals(registrations, shadow.channelUpdates to shadow.groupUpdates)
    }

    @Test
    @Config(sdk = [26, 36])
    fun `dedicated channels follow a logical threshold through rename localization and removal`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CDROP
            val id = database.saveThreshold(type, "23", emptyList())
            val original = requireNotNull(NotificationChannels.ensureAlarmChannel(context, type))
            val alarm =
                projectAlarms(database.getAlarmRules()).types.single { it.definition.type == type }.alarms.single()
            val lastRegistration = shadow.channelUpdates
            assertNull(NotificationChannels.ensureAlarmChannel(context, type, id))
            assertEquals(lastRegistration, shadow.channelUpdates)
            val settings = AlarmSoundSettings(AlarmPlayback.REPEAT)
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                alarm,
                null,
                settings,
                false,
            )
            val configuration = database.getSnapshot().effective(type, id)
            val dedicated = requireNotNull(configuration.channelId)
            assertNotEquals(original, dedicated)
            assertEquals(dedicated, NotificationChannels.ensureAlarmChannel(context, type, id))

            database.saveThreshold(type, "37", alarm.members)
            val renamed =
                projectAlarms(database.getAlarmRules()).types.single { it.definition.type == type }.alarms.single()
            assertEquals(id, renamed.id)
            val polish =
                context.createConfigurationContext(
                    Configuration(context.resources.configuration).apply {
                        setLocales(LocaleList.forLanguageTags("pl"))
                    },
                )
            val localizedValue =
                java.text.NumberFormat.getPercentInstance(java.util.Locale.forLanguageTag("pl"))
                    .format(0.37)
            NotificationChannels.refreshExistingChannelNames(polish)
            assertEquals(dedicated, database.getSnapshot().effective(type, id).channelId)
            assertEquals(
                polish.getString(
                    R.string.alarm_custom_channel_name,
                    polish.getString(R.string.alarm_type_charge_drops),
                    localizedValue,
                ),
                manager.getNotificationChannel(dedicated).name.toString(),
            )
            assertEquals(
                manager.getNotificationChannel(original).sound,
                manager.getNotificationChannel(dedicated).sound,
            )

            database.saveCustomSettings(renamed, configuration, null)
            NotificationChannels.syncAlarmChannels(context)
            NotificationChannels.refreshExistingChannelNames(context)
            assertNull(manager.getNotificationChannel(dedicated))
            assertEquals(
                original,
                NotificationChannels.alarmChannelId(
                    type,
                    database.getSnapshot().effective(type, id),
                ),
            )
            assertNull(NotificationChannels.ensureAlarmChannel(context, type, id))

            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                renamed,
                null,
                settings,
                false,
            )
            val replacement = requireNotNull(database.getSnapshot().effective(type, id).channelId)
            assertNotEquals(dedicated, replacement)
            database.deleteLogicalAlarm(renamed.members)
            NotificationChannels.syncAlarmChannels(context)
            assertNull(manager.getNotificationChannel(replacement))
        }

    @Test
    @Config(sdk = [26, 36])
    fun `playback keeps an existing channel and category changes clone its readable native settings`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CDROP
            manager.createNotificationChannelGroup(
                NotificationChannelGroup(
                    NotificationChannels.CHAN_GROUP_ID_ALARMS,
                    "Alarms",
                ),
            )
            @Suppress("UsePropertyAccessSyntax")
            shadow.setNotificationPolicyAccessGranted(true)
            val baseline =
                NotificationChannel(type, "Legacy", NotificationManager.IMPORTANCE_NONE).apply {
                    group = NotificationChannels.CHAN_GROUP_ID_ALARMS
                    setSound(
                        Uri.parse("content://test/alarm-tone"),
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .setFlags(AudioAttributes.FLAG_AUDIBILITY_ENFORCED).build(),
                    )
                    setBypassDnd(true)
                    enableLights(true)
                    lightColor = 0xffaabbcc.toInt()
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                    vibrationPattern = longArrayOf(0, 240, 480)
                    setShowBadge(false)
                }
            manager.createNotificationChannel(baseline)
            NotificationChannels.ensureChannelsCreated(context)
            val original = copyChannel(manager.getNotificationChannel(type))
            assertEquals(NotificationManager.IMPORTANCE_NONE, original.importance)

            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                null,
                AlarmSoundSettings(AlarmPlayback.REPEAT),
                false,
            )
            val current = database.getSnapshot().shared.getValue(type)
            assertEquals(type, NotificationChannels.alarmChannelId(type, current))
            original.name = manager.getNotificationChannel(type).name
            assertEquals(original, manager.getNotificationChannel(type))

            val media = current.sound.copy(volumeCategory = AlarmVolumeCategory.MEDIA)
            assertThrows(IllegalStateException::class.java) {
                NotificationChannels.saveAlarmSettings(
                    context,
                    database,
                    type,
                    null,
                    current,
                    media,
                    false,
                )
            }
            assertEquals(current, database.getSnapshot().shared[type])
            assertEquals(expectedNames.keys, manager.notificationChannels.map { it.id }.toSet())

            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                current,
                media,
                true,
            )
            val replaced = database.getSnapshot().shared.getValue(type)
            val mediaId = requireNotNull(replaced.channelId)
            val mediaChannel = manager.getNotificationChannel(mediaId)
            assertEquals(AudioAttributes.USAGE_MEDIA, mediaChannel.audioAttributes.usage)
            assertEquals(
                AudioAttributes.CONTENT_TYPE_SONIFICATION,
                mediaChannel.audioAttributes.contentType,
            )
            assertEquals(0, mediaChannel.audioAttributes.flags)
            assertEquals(original.canBypassDnd(), mediaChannel.canBypassDnd())
            assertEquals(original.shouldShowLights(), mediaChannel.shouldShowLights())
            assertEquals(original.lightColor, mediaChannel.lightColor)
            assertEquals(original.lockscreenVisibility, mediaChannel.lockscreenVisibility)
            assertEquals(original.importance, mediaChannel.importance)
            assertEquals(original.sound, mediaChannel.sound)
            assertEquals(original.shouldVibrate(), mediaChannel.shouldVibrate())
            assertEquals(original.vibrationPattern.toList(), mediaChannel.vibrationPattern.toList())
            assertEquals(original.canShowBadge(), mediaChannel.canShowBadge())
            assertEquals(
                original.audioAttributes,
                manager.getNotificationChannel(type).audioAttributes,
            )

            val alarm = media.copy(
                playback = AlarmPlayback.ONCE,
                volumeCategory = AlarmVolumeCategory.ALARMS,
            )
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                replaced,
                alarm,
                true,
            )
            val alarmId = requireNotNull(database.getSnapshot().shared[type]?.channelId)
            assertEquals(
                AudioAttributes.USAGE_ALARM,
                manager.getNotificationChannel(alarmId).audioAttributes.usage,
            )
            assertNull(manager.getNotificationChannel(mediaId))
            assertTrue(manager.notificationChannels.any { it.id == type })
            val alarmChannel = manager.getNotificationChannel(alarmId)
            assertEquals(
                AudioAttributes.CONTENT_TYPE_SONIFICATION,
                alarmChannel.audioAttributes.contentType,
            )
            assertEquals(original.sound, alarmChannel.sound)
            val before = database.getSnapshot().shared.getValue(type)
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                before,
                before.sound.copy(volumeCategory = AlarmVolumeCategory.NOTIFICATIONS),
                true,
            )
            val activeId =
                NotificationChannels.alarmChannelId(type, database.getSnapshot().effective(type))
            val active = manager.getNotificationChannel(activeId)
            assertEquals(AudioAttributes.USAGE_NOTIFICATION, active.audioAttributes.usage)
            assertEquals(
                AudioAttributes.CONTENT_TYPE_SONIFICATION,
                active.audioAttributes.contentType,
            )
            assertEquals(original.sound, active.sound)
            assertEquals(NotificationManager.IMPORTANCE_NONE, active.importance)
            assertNull(manager.getNotificationChannel(alarmId))
        }

    @Test
    fun `a missing default alarm channel can be retried without preventing the others from registering`() {
        val skipped = NotificationChannels.CHAN_ID_A_CHARGED
        shadow.interceptRegistration = { it.takeUnless { channel -> channel.id == skipped } }
        NotificationChannels.ensureChannelsCreated(context)
        assertEquals(
            expectedNames.keys - skipped,
            manager.notificationChannels.map { it.id }.toSet(),
        )

        shadow.interceptRegistration = { it }
        NotificationChannels.ensureChannelsCreated(context)
        assertEquals(expectedNames.keys, manager.notificationChannels.map { it.id }.toSet())
    }

    @Test
    fun `recreating a missing original channel honors its saved stream`() = withDatabase { database ->
        val type = NotificationChannels.CHAN_ID_A_CHARGED
        val requested =
            AlarmConfiguration(AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS))
        database.saveSharedSettings(type, null, requested)

        NotificationChannels.ensureChannelsCreated(context)

        val active = manager.getNotificationChannel(type)
        assertEquals(AudioAttributes.USAGE_ALARM, active.audioAttributes.usage)
        assertEquals(
            AudioAttributes.CONTENT_TYPE_SONIFICATION,
            active.audioAttributes.contentType,
        )
        assertEquals(requested, database.getSnapshot().effective(type))
    }

    @Test
    fun `stream preference can match an existing channel without replacing it`() = withDatabase { database ->
        val type = NotificationChannels.CHAN_ID_A_CHARGED
        val requested = AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS)
        manager.createNotificationChannel(
            NotificationChannel(type, "Existing", NotificationManager.IMPORTANCE_NONE).apply {
                val attributes = AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(AudioAttributes.USAGE_ALARM).build()
                setSound(null, attributes)
            },
        )
        NotificationChannels.saveAlarmSettings(
            context,
            database,
            type,
            null,
            null,
            requested,
            false,
        )

        val configuration = database.getSnapshot().effective(type)
        assertEquals(requested, configuration.sound)
        assertEquals(type, NotificationChannels.alarmChannelId(type, configuration))
        assertEquals(setOf(type), manager.notificationChannels.map { it.id }.toSet())
        assertEquals(
            NotificationManager.IMPORTANCE_NONE,
            manager.getNotificationChannel(type).importance,
        )
        assertNull(manager.getNotificationChannel(type).sound)
    }

    @Test
    fun `startup keeps the active channel when the user configured a stream before starting monitoring`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CHARGED
            val settings = AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS)
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                null,
                settings,
                false,
            )
            val activeId =
                NotificationChannels.alarmChannelId(type, database.getSnapshot().effective(type))
            NotificationChannels.ensureChannelsCreated(context)
            assertEquals(
                AudioAttributes.USAGE_ALARM,
                manager.getNotificationChannel(activeId).audioAttributes.usage,
            )
            assertEquals(1, manager.notificationChannels.count { it.id == activeId || it.id == type })
        }

    @Test
    fun `notifications use the current shared and dedicated channel after a stream switch`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CDROP
            val inheritedId = database.saveThreshold(type, "20", emptyList())
            val customId = database.saveThreshold(type, "40", emptyList())
            val custom =
                projectAlarms(database.getAlarmRules()).types.single { it.definition.type == type }.alarms.single {
                    it.id ==
                        customId
                }
            NotificationChannels.ensureChannelsCreated(context)
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                null,
                AlarmSoundSettings(AlarmPlayback.REPEAT, AlarmVolumeCategory.ALARMS),
                true,
            )
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                custom,
                null,
                AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.MEDIA),
                false,
            )

            fun submit(thresholdId: Int, threshold: Int): Notification {
                val expectedChannel =
                    requireNotNull(database.getSnapshot().effective(type, thresholdId).channelId)
                NotificationChannels.withCurrentAlarmSnapshot(context, database) { latest ->
                    AlarmNotifications.post(
                        context,
                        latest,
                        type,
                        "Battery",
                        null,
                        thresholdId,
                        threshold,
                    )
                }
                return manager.activeNotifications.map { it.notification }
                    .single { it.channelId == expectedChannel }
            }

            val sharedNotification = submit(inheritedId, 20)
            assertEquals(Notification.CATEGORY_ALARM, sharedNotification.category)
            assertTrue(sharedNotification.flags and Notification.FLAG_INSISTENT != 0)
            val media = submit(customId, 40)
            assertNotEquals(Notification.CATEGORY_ALARM, media.category)
            assertFalse(media.flags and Notification.FLAG_INSISTENT != 0)

            val previous = database.getSnapshot().custom.getValue(customId)
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                custom,
                previous,
                previous.sound.copy(volumeCategory = AlarmVolumeCategory.NOTIFICATIONS),
                true,
            )
            assertNull(manager.getNotificationChannel(media.channelId))
            val updated = submit(customId, 40)
            assertNotEquals(media.channelId, updated.channelId)
            assertNotEquals(Notification.CATEGORY_ALARM, updated.category)
            assertEquals(
                setOf(sharedNotification.channelId, updated.channelId),
                manager.activeNotifications.map { it.notification.channelId }.toSet(),
            )

            // A threshold crossing can already be queued when the user disables the rule.
            manager.cancelAll()
            database.setLogicalEnabled(type, custom.members, false)
            NotificationChannels.withCurrentAlarmSnapshot(context, database) { latest ->
                AlarmNotifications.post(context, latest, type, "Battery", null, customId, 40)
            }
            assertTrue(manager.activeNotifications.isEmpty())
        }

    @Test
    fun `threshold stream switches keep intentional silence and playback edits reuse its channel`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CDROP
            manager.createNotificationChannel(
                NotificationChannel(type, "Silent", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                },
            )
            database.saveThreshold(type, "23", emptyList())
            val alarm =
                projectAlarms(database.getAlarmRules()).types.single { it.definition.type == type }.alarms.single()
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                alarm,
                null,
                AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS),
                false,
            )
            val initial = database.getSnapshot().custom.getValue(alarm.id)
            val initialId = requireNotNull(initial.channelId)
            assertNull(manager.getNotificationChannel(initialId).sound)

            val registered = shadow.channelUpdates
            for (playback in listOf(initial.sound.playback, AlarmPlayback.REPEAT)) {
                val expected = database.getSnapshot().custom.getValue(alarm.id)
                NotificationChannels.saveAlarmSettings(
                    context,
                    database,
                    type,
                    alarm,
                    expected,
                    expected.sound.copy(playback = playback),
                    false,
                )
                assertEquals(initialId, database.getSnapshot().custom.getValue(alarm.id).channelId)
                assertEquals(registered, shadow.channelUpdates)
            }

            val expected = database.getSnapshot().custom.getValue(alarm.id)
            NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                alarm,
                expected,
                expected.sound.copy(volumeCategory = AlarmVolumeCategory.MEDIA),
                true,
            )
            val updatedId =
                requireNotNull(database.getSnapshot().custom.getValue(alarm.id).channelId)
            val updated = manager.getNotificationChannel(updatedId)
            assertNull(updated.sound)
            assertEquals(AudioAttributes.USAGE_MEDIA, updated.audioAttributes.usage)
            assertNull(manager.getNotificationChannel(initialId))
            assertNull(manager.getNotificationChannel(type).sound)
        }

    @Test
    fun `failed registration keeps the original channel and rolls back a rejected replacement`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CDROP
            val selectedTone = Uri.parse("content://test/selected-tone")
            manager.createNotificationChannel(
                NotificationChannel(type, "Blocked", NotificationManager.IMPORTANCE_NONE).apply {
                    setSound(selectedTone, Notification.AUDIO_ATTRIBUTES_DEFAULT)
                },
            )
            val requested = AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS)
            val before = database.getSnapshot()
            for (register in listOf<(NotificationChannel) -> NotificationChannel?>(
                { null },
                { it.apply { importance = NotificationManager.IMPORTANCE_HIGH } },
                { channel ->
                    channel.apply {
                        setSound(
                            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                            audioAttributes,
                        )
                    }
                },
            )) {
                shadow.interceptRegistration = register
                assertThrows(AlarmChannelRegistrationException::class.java) {
                    NotificationChannels.saveAlarmSettings(
                        context,
                        database,
                        type,
                        null,
                        null,
                        requested,
                        true,
                    )
                }
                assertEquals(before, database.getSnapshot())
                assertEquals(setOf(type), manager.notificationChannels.map { it.id }.toSet())
                assertEquals(
                    NotificationManager.IMPORTANCE_NONE,
                    manager.getNotificationChannel(type).importance,
                )
                assertEquals(selectedTone, manager.getNotificationChannel(type).sound)
            }
        }

    @Test
    fun `an existing notification event channel satisfies a request for notification volume`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CHARGED
            val tone = Uri.parse("content://test/notification-tone")
            val prior =
                AlarmConfiguration(AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.MEDIA))
            database.saveSharedSettings(type, null, prior)
            val eventUsage =
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            manager.createNotificationChannel(
                NotificationChannel(type, type, NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(tone, eventUsage)
                },
            )
            val preference = AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.NOTIFICATIONS)
            val saved = NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                prior,
                preference,
                replacementConfirmed = false,
            )
            assertNull(saved.usageMismatch)
            assertEquals(preference, database.getSnapshot().effective(type).sound)
            assertEquals(listOf(type), manager.notificationChannels.map { it.id })
            assertEquals(eventUsage, manager.getNotificationChannel(type).audioAttributes)
        }

    @Test
    fun `silent and low importance channels do not need an audio stream repair`() {
        val category = AlarmVolumeCategory.ALARMS
        val silent = NotificationChannel(
            "silent",
            "Silent",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply { setSound(null, Notification.AUDIO_ATTRIBUTES_DEFAULT) }
        val quiet =
            NotificationChannel("quiet", "Quiet", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(
                    Uri.parse("content://test/tone"),
                    Notification.AUDIO_ATTRIBUTES_DEFAULT,
                )
            }
        assertNull(NotificationChannels.audioUsageMismatch(category, silent))
        assertNull(NotificationChannels.audioUsageMismatch(category, quiet))
    }

    @Test
    fun `failed settings write reports the database error and removes the newly registered channel`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CHARGED
            manager.createNotificationChannel(
                NotificationChannel(
                    type,
                    type,
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
            context.openOrCreateDatabase("alarms.db", Context.MODE_PRIVATE, null).use {
                it.execSQL(
                    "CREATE TRIGGER reject_settings BEFORE INSERT ON alarm_sound_settings " +
                        "BEGIN SELECT RAISE(ABORT, 'injected write failure'); END",
                )
            }
            assertThrows(SQLiteException::class.java) {
                NotificationChannels.saveAlarmSettings(
                    context,
                    database,
                    type,
                    null,
                    null,
                    AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS),
                    replacementConfirmed = true,
                )
            }
            assertEquals(AlarmConfiguration(), database.getSnapshot().effective(type))
            assertEquals(listOf(type), manager.notificationChannels.map { it.id })
        }

    @Test
    fun `coerced audio usage preserves the preference and only a successful explicit retry switches channels`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CHARGED
            val tone = Uri.parse("content://test/selected-tone")
            manager.createNotificationChannel(
                NotificationChannel(type, type, NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(tone, Notification.AUDIO_ATTRIBUTES_DEFAULT)
                    setShowBadge(false)
                },
            )
            val attempts = mutableListOf<String>()
            shadow.interceptRegistration = { channel ->
                if (channel.id.startsWith("alarm_settings_")) {
                    attempts += channel.id
                    channel.setSound(channel.sound, Notification.AUDIO_ATTRIBUTES_DEFAULT)
                }
                channel
            }
            val preference = AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS)
            val saved = NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                null,
                preference,
                replacementConfirmed = true,
            )
            val mismatch = requireNotNull(saved.usageMismatch)
            assertEquals(AlarmVolumeCategory.ALARMS, mismatch.requested)
            assertEquals(AudioAttributes.USAGE_NOTIFICATION, mismatch.registeredUsage)
            val current = database.getSnapshot().shared.getValue(type)
            val originalId = requireNotNull(current.channelId)
            assertEquals(preference, current.sound)

            NotificationChannels.syncAlarmChannels(context)
            fun save(repair: Boolean) = NotificationChannels.saveAlarmSettings(
                context,
                database,
                type,
                null,
                database.getSnapshot().shared.getValue(type),
                preference,
                replacementConfirmed = repair,
                repairChannel = repair,
            )
            assertEquals(mismatch, save(repair = false).usageMismatch)
            assertEquals(listOf(originalId), attempts)
            assertEquals(mismatch, save(repair = true).usageMismatch)
            assertEquals(current, database.getSnapshot().shared[type])
            assertEquals(2, attempts.size)
            assertNull(manager.getNotificationChannel(attempts.last()))

            shadow.interceptRegistration = { it }
            assertNull(save(repair = true).usageMismatch)
            val repaired = database.getSnapshot().shared.getValue(type)
            val repairedId = requireNotNull(repaired.channelId)
            assertNotEquals(originalId, repairedId)
            assertNull(manager.getNotificationChannel(originalId))
            val registered = requireNotNull(manager.getNotificationChannel(repairedId))
            assertEquals(AudioAttributes.USAGE_ALARM, registered.audioAttributes.usage)
            assertEquals(tone, registered.sound)
            assertFalse(registered.canShowBadge())

            // The channel may already match by the time a second retry acquires the lock.
            val updates = shadow.channelUpdates
            assertNull(save(repair = true).usageMismatch)
            assertEquals(updates, shadow.channelUpdates)
            assertEquals(repaired, database.getSnapshot().shared[type])
        }

    @Test
    fun `a failed recovery allows an independently audible threshold to recover under a blocked silent parent`() =
        withDatabase { database ->
            val type = NotificationChannels.CHAN_ID_A_CDROP
            val missing = "alarm_settings_unavailable"
            database.saveSharedSettings(
                NotificationChannels.CHAN_ID_A_CHARGED,
                null,
                AlarmConfiguration(channelId = missing),
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    type,
                    type,
                    NotificationManager.IMPORTANCE_NONE,
                ).apply { setSound(null, null) },
            )
            database.saveThreshold(type, "23", emptyList())
            val alarm =
                projectAlarms(database.getAlarmRules()).types.single { it.definition.type == type }.alarms.single()
            val rememberedId = "alarm_settings_dedicated"
            val saved = AlarmConfiguration(channelId = rememberedId)
            database.saveCustomSettings(alarm, null, saved)
            val tone = Uri.parse("content://test/independent-threshold-tone")
            val remembered = NotificationChannel(
                rememberedId,
                "Custom",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                setSound(tone, Notification.AUDIO_ATTRIBUTES_DEFAULT)
            }
            shadow.interceptRegistration = { channel ->
                when (channel.id) {
                    missing -> null
                    rememberedId -> remembered
                    else -> channel
                }
            }

            assertFalse(NotificationChannels.syncAlarmChannels(context))
            val recovered = requireNotNull(manager.getNotificationChannel(rememberedId))
            assertEquals(tone, recovered.sound)
            assertEquals(NotificationManager.IMPORTANCE_HIGH, recovered.importance)
            assertEquals(saved, database.getSnapshot().custom[alarm.id])
            assertNull(manager.getNotificationChannel(missing))
            assertEquals(
                NotificationManager.IMPORTANCE_NONE,
                manager.getNotificationChannel(type).importance,
            )
            assertNull(manager.getNotificationChannel(type).sound)
            assertEquals(
                rememberedId,
                NotificationChannels.ensureAlarmChannel(context, type, alarm.id),
            )
            assertThrows(AlarmChannelRegistrationException::class.java) {
                NotificationChannels.ensureAlarmChannel(
                    context,
                    NotificationChannels.CHAN_ID_A_CHARGED,
                )
            }

            shadow.interceptRegistration = { it }
            assertTrue(NotificationChannels.syncAlarmChannels(context))
            assertEquals(missing, manager.getNotificationChannel(missing).id)
            assertEquals(tone, manager.getNotificationChannel(rememberedId).sound)
        }

    private fun withDatabase(test: (AlarmDatabase) -> Unit) {
        val database = AlarmDatabase(context)
        try {
            test(database)
        } finally {
            database.close()
        }
    }

    private fun assertLocalizedNamesAndPreservedSettings(
        localized: Context,
        expected: Map<String, NotificationChannel>,
    ) {
        for ((id, resource) in expectedNames) {
            val original = expected.getValue(id)
            original.name = localized.getString(resource)
            assertEquals("Settings changed for $id", original, manager.getNotificationChannel(id))
        }
        val group = manager.notificationChannelGroups.single { it.id == "alarms" }
        assertEquals(localized.getString(R.string.channel_group_name_alarms), group.name.toString())
        assertEquals("Preserved group description", group.description)
    }

    private fun copyChannel(channel: NotificationChannel): NotificationChannel {
        val parcel = Parcel.obtain()
        return try {
            channel.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            NotificationChannel.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    @Implements(NotificationManager::class)
    class CountingNotificationManager : ShadowNotificationManager() {
        var channelUpdates = 0
        var groupUpdates = 0
        var interceptRegistration: (NotificationChannel) -> NotificationChannel? = { it }

        @Implementation
        public override fun createNotificationChannel(channel: NotificationChannel) {
            channelUpdates++
            super.createNotificationChannel(interceptRegistration(channel) ?: return)
        }

        @Implementation
        public override fun createNotificationChannelGroup(group: NotificationChannelGroup) {
            groupUpdates++
            super.createNotificationChannelGroup(group)
        }
    }
}
