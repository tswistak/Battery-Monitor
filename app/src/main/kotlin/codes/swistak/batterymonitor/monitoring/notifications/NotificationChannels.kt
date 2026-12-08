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
package codes.swistak.batterymonitor.monitoring.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.util.Log
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.AlarmConfiguration
import codes.swistak.batterymonitor.alarms.AlarmConflictException
import codes.swistak.batterymonitor.alarms.AlarmDatabase
import codes.swistak.batterymonitor.alarms.AlarmRecord
import codes.swistak.batterymonitor.alarms.AlarmRestoreChannelIds
import codes.swistak.batterymonitor.alarms.AlarmSnapshot
import codes.swistak.batterymonitor.alarms.AlarmSoundSettings
import codes.swistak.batterymonitor.alarms.AlarmThresholdKey
import codes.swistak.batterymonitor.alarms.AlarmVolumeCategory
import codes.swistak.batterymonitor.alarms.LogicalAlarm
import codes.swistak.batterymonitor.alarms.projectAlarms
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.temperatureUnit
import java.io.RandomAccessFile
import java.text.NumberFormat
import java.util.UUID
import kotlin.math.roundToInt

internal data class AlarmAudioUsageMismatch(val requested: AlarmVolumeCategory, val registeredUsage: Int?)

internal data class AlarmSettingsSaveResult(val channelsSynced: Boolean, val usageMismatch: AlarmAudioUsageMismatch?)

internal class AlarmChannelRegistrationException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

internal object NotificationChannels {
    const val CHAN_ID_MAIN = "main_004"
    const val CHAN_ID_LIVE_UPDATE = "live_update_001"
    const val CHAN_ID_A_CHARGED = "fully_charged"
    const val CHAN_ID_A_CHARGING_LIMIT = "charging_limit_met"
    const val CHAN_ID_A_DISCHARGING_LIMIT = "discharging_limit_met"
    const val CHAN_ID_A_CDROP = "charge_drops"
    const val CHAN_ID_A_CRISE = "charge_rises"
    const val CHAN_ID_A_TDROP = "temp_drops"
    const val CHAN_ID_A_TRISE = "temp_rises"
    const val CHAN_ID_A_HFAIL = "health_failure"
    const val CHAN_GROUP_ID_ALARMS = "alarms"

    private data class Definition(val id: String, @param:StringRes val name: Int, val alarm: Boolean = false)

    private val mainChannel = Definition(CHAN_ID_MAIN, R.string.main_notif_chan_name)
    private val definitions = listOf(
        mainChannel,
        Definition(CHAN_ID_LIVE_UPDATE, R.string.live_updates_notif_chan_name),
        Definition(CHAN_ID_A_CHARGED, R.string.alarm_type_fully_charged, alarm = true),
        Definition(
            CHAN_ID_A_CHARGING_LIMIT,
            R.string.alarm_type_charging_target_reached,
            alarm = true,
        ),
        Definition(
            CHAN_ID_A_DISCHARGING_LIMIT,
            R.string.alarm_type_discharging_target_reached,
            alarm = true,
        ),
        Definition(CHAN_ID_A_CDROP, R.string.alarm_type_charge_drops, alarm = true),
        Definition(CHAN_ID_A_CRISE, R.string.alarm_type_charge_rises, alarm = true),
        Definition(CHAN_ID_A_TDROP, R.string.alarm_type_temperature_drops, alarm = true),
        Definition(CHAN_ID_A_TRISE, R.string.alarm_type_temperature_rises, alarm = true),
        Definition(CHAN_ID_A_HFAIL, R.string.alarm_type_health_failure, alarm = true),
    )
    private const val MANAGED_ALARM_PREFIX = "alarm_settings_"
    private val alarmDefinitions = definitions.filter(Definition::alarm).associateBy(Definition::id)

    fun alarmChannelId(type: String, configuration: AlarmConfiguration): String = configuration.channelId ?: type

    fun ensureAlarmChannel(context: Context, type: String, alarmId: Int? = null): String? =
        withAlarmChannelLock(context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            val snapshot = readAlarmSnapshot(context)
            val configuration = if (alarmId == null) snapshot.effective(type)
            else snapshot.custom[alarmId] ?: return@withAlarmChannelLock null
            val id = alarmChannelId(type, configuration)
            if (registeredChannel(manager, id) != null) return@withAlarmChannelLock id
            if (id == type) {
                syncAlarmGroup(context, manager, createIfMissing = true)
                createAlarmChannel(
                    context,
                    manager,
                    alarmDefinitions.getValue(type),
                    id,
                    null,
                    configuration.sound,
                    null,
                    recreating = true,
                )
                return@withAlarmChannelLock id
            }
            syncManagedAlarms(context, manager, snapshot, createMissing = true)
            registeredChannel(manager, id)?.id ?: throw AlarmChannelRegistrationException(
                "Could not recover alarm channel=$id type=$type thresholdId=$alarmId",
            )
        }

    fun saveAlarmSettings(
        context: Context,
        database: AlarmDatabase,
        type: String,
        alarm: LogicalAlarm?,
        expected: AlarmConfiguration?,
        sound: AlarmSoundSettings,
        replacementConfirmed: Boolean,
        repairChannel: Boolean = false,
    ) = withAlarmChannelLock(context) {
        require(alarm == null || (alarm.type == type && alarm.thresholdKey != null))
        val definition = alarmDefinitions.getValue(type)
        val snapshot = database.getSnapshot()
        val current = if (alarm == null) snapshot.shared[type] else snapshot.custom[alarm.id]
        if (current != expected) throw AlarmConflictException()

        val manager = context.getSystemService(NotificationManager::class.java)
        val fallback = snapshot.effective(type)
        val previous = current ?: fallback
        val createCustom = alarm != null && current == null
        if (repairChannel) {
            require(replacementConfirmed && !createCustom && previous.sound.volumeCategory == sound.volumeCategory)
        }
        val currentId = alarmChannelId(type, previous)
        val registered = registeredChannel(manager, currentId)
        val existing = if (registered == null && (previous.channelId != null || repairChannel)) {
            val parent =
                registeredChannel(manager, alarmChannelId(type, fallback)) ?: registeredChannel(
                    manager,
                    type,
                )
            syncAlarmGroup(context, manager, createIfMissing = true)
            createAlarmChannel(
                context,
                manager,
                definition,
                currentId,
                if (current == null) null else alarm?.thresholdKey,
                previous.sound,
                parent,
                recreating = true,
            )
        } else registered
        val retryMismatch =
            repairChannel && audioUsageMismatch(sound.volumeCategory, existing) != null
        if (repairChannel) {
            Log.i(
                "NotificationChannels",
                "Alarm channel repair type=$type thresholdId=${alarm?.id} " +
                    "channel=$currentId requested=${sound.volumeCategory} replacing=$retryMismatch " +
                    registeredAlarmDetails(
                        existing,
                    ),
            )
        }
        val changeChannel = shouldChangeAlarmChannel(previous.sound, sound, existing)
        check(!changeChannel || createCustom || registered == null || replacementConfirmed)
        val staged = if (createCustom || changeChannel || retryMismatch) newChannelId() else null
        val mismatch = try {
            val replacement = staged?.let { id ->
                syncAlarmGroup(context, manager, createIfMissing = true)
                val candidate = createAlarmChannel(
                    context,
                    manager,
                    definition,
                    id,
                    alarm?.thresholdKey,
                    sound,
                    existing,
                )
                if (retryMismatch &&
                    registeredVolumeCategory(candidate.audioAttributes?.usage) != sound.volumeCategory
                ) {
                    Log.w(
                        "NotificationChannels",
                        "Repair retained channel=$currentId type=$type " +
                            "thresholdId=${alarm?.id} requested=${sound.volumeCategory} " +
                            "candidate=$id ${
                                registeredAlarmDetails(candidate)
                            }",
                    )
                    deleteStagedAlarmChannel(manager, id)
                    null
                } else candidate
            }
            val configuration = AlarmConfiguration(sound, replacement?.id ?: current?.channelId)
            val usageMismatch = audioUsageMismatch(sound.volumeCategory, replacement ?: existing)
            if (alarm == null) database.saveSharedSettings(type, expected, configuration)
            else database.saveCustomSettings(alarm, expected, configuration)
            usageMismatch
        } catch (failure: Exception) {
            Log.w(
                "NotificationChannels",
                "Alarm settings save failed type=$type thresholdId=${alarm?.id} " +
                    "stream=${sound.volumeCategory} previous=$currentId staged=$staged error=${failure.javaClass.simpleName}",
            )
            staged?.let { deleteStagedAlarmChannel(manager, it) }
            throw failure
        }
        AlarmSettingsSaveResult(reconcileSavedAlarms(context, manager, database), mismatch)
    }

    fun audioUsageMismatch(requested: AlarmVolumeCategory, channel: NotificationChannel?): AlarmAudioUsageMismatch? {
        if (channel?.sound == null || channel.importance < NotificationManager.IMPORTANCE_DEFAULT) return null
        val actual = channel.audioAttributes?.usage
        return if (registeredVolumeCategory(actual) == requested) null else AlarmAudioUsageMismatch(
            requested,
            actual,
        )
    }

    @Suppress("DEPRECATION")
    fun registeredVolumeCategory(usage: Int?): AlarmVolumeCategory? = when (usage) {
        AudioAttributes.USAGE_NOTIFICATION_EVENT,
        AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST,
        AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
        AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED,
        -> AlarmVolumeCategory.NOTIFICATIONS

        else -> AlarmVolumeCategory.entries.firstOrNull { it.audioUsage == usage }
    }

    private fun shouldChangeAlarmChannel(
        previous: AlarmSoundSettings,
        requested: AlarmSoundSettings,
        channel: NotificationChannel?,
    ): Boolean {
        if (previous.volumeCategory == requested.volumeCategory) return false
        val registered = channel?.audioAttributes ?: return true
        return registeredVolumeCategory(registered.usage) != requested.volumeCategory ||
            registered != alarmAudioAttributes(
                registered.usage,
            )
    }

    private fun deleteStagedAlarmChannel(manager: NotificationManager, id: String) {
        runCatching { manager.deleteNotificationChannel(id) }.onFailure {
            Log.w("NotificationChannels", "Could not remove unused staged alarm channel=$id", it)
        }
    }

    fun alarmRestoreMayReplaceChannels(
        context: Context,
        database: AlarmDatabase,
        shared: Map<String, AlarmSoundSettings>,
        custom: Map<AlarmThresholdKey, AlarmSoundSettings>,
    ): Boolean = restoreMayReplaceChannels(
        context.getSystemService(NotificationManager::class.java),
        database.getSnapshot(),
        shared,
        custom,
    )

    fun restoreAlarms(
        context: Context,
        database: AlarmDatabase,
        records: List<AlarmRecord>,
        shared: Map<String, AlarmSoundSettings>,
        custom: Map<AlarmThresholdKey, AlarmSoundSettings>,
        allowChannelChanges: Boolean,
    ): Boolean = withAlarmChannelLock(context) {
        val current = database.getSnapshot()
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!allowChannelChanges && restoreMayReplaceChannels(manager, current, shared, custom)) {
            Log.i(
                "NotificationChannels",
                "Alarm restore requires confirmation to change registered channels",
            )
            return@withAlarmChannelLock false
        }
        val oldCustom = customByThreshold(current)
        val staged = mutableListOf<String>()
        fun restoreChannel(
            definition: Definition,
            key: AlarmThresholdKey?,
            previous: AlarmConfiguration?,
            sound: AlarmSoundSettings,
            fallbackId: String,
        ): String? {
            val previousId = previous?.channelId ?: definition.id.takeIf { key == null }
            val registered = previousId?.let { registeredChannel(manager, it) }
                ?: previous?.channelId?.let { id ->
                    // This ID still belongs to the current database if the restore rolls back.
                    syncAlarmGroup(context, manager, createIfMissing = true)
                    createAlarmChannel(
                        context,
                        manager,
                        definition,
                        id,
                        key,
                        previous.sound,
                        registeredChannel(manager, fallbackId),
                        recreating = true,
                    )
                }
            if (previous != null && previousId != null && !shouldChangeAlarmChannel(
                    previous.sound,
                    sound,
                    registered,
                )
            ) {
                return previous.channelId
            }
            val id = newChannelId()
            staged += id
            syncAlarmGroup(context, manager, createIfMissing = true)
            createAlarmChannel(
                context,
                manager,
                definition,
                id,
                key,
                sound,
                registered ?: registeredChannel(manager, fallbackId),
            )
            return id
        }

        var committed = false
        try {
            val sharedIds = buildMap {
                for ((type, definition) in alarmDefinitions) {
                    restoreChannel(
                        definition,
                        null,
                        current.effective(type),
                        shared[type] ?: AlarmSoundSettings(),
                        type,
                    )?.let { put(type, it) }
                }
            }
            val customIds = buildMap {
                for ((key, sound) in custom) {
                    restoreChannel(
                        alarmDefinitions.getValue(key.type),
                        key,
                        oldCustom[key],
                        sound,
                        sharedIds[key.type] ?: key.type,
                    )?.let { put(key, it) }
                }
            }
            committed = database.replaceAllAlarms(
                records,
                shared,
                custom,
                AlarmRestoreChannelIds(sharedIds, customIds),
                expected = current,
            )
        } finally {
            if (!committed) {
                Log.w(
                    "NotificationChannels",
                    "Alarm restore did not commit; discarding ${staged.size} staged channels",
                )
                staged.forEach { deleteStagedAlarmChannel(manager, it) }
            }
        }
        if (committed) reconcileSavedAlarms(context, manager, database)
        committed
    }

    fun withCurrentAlarmSnapshot(context: Context, database: AlarmDatabase, operation: (AlarmSnapshot) -> Unit) =
        withAlarmChannelLock(context) { operation(database.getSnapshot()) }

    fun mutateAlarmRules(context: Context, database: AlarmDatabase, operation: (AlarmDatabase) -> Unit): Boolean =
        withAlarmChannelLock(context) {
            operation(database)
            reconcileSavedAlarms(
                context,
                context.getSystemService(NotificationManager::class.java),
                database,
            )
        }

    fun syncAlarmChannels(context: Context, ensureOriginals: Boolean = false) = withAlarmChannelLock(context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val snapshot = readAlarmSnapshot(context)
        var originalsSynced = true
        if (ensureOriginals) {
            try {
                syncAlarmGroup(context, manager, createIfMissing = true)
            } catch (_: AlarmChannelRegistrationException) {
                originalsSynced = false
            }
            for ((type, definition) in alarmDefinitions) {
                val active = snapshot.effective(type)
                if (alarmChannelId(type, active) != type) continue
                try {
                    ensureChannel(context, manager, definition, sound = active.sound)
                } catch (failure: RuntimeException) {
                    originalsSynced = false
                    Log.w(
                        "NotificationChannels",
                        "Could not initialize alarm channel=$type error=${failure.javaClass.simpleName}",
                    )
                }
            }
        }
        AlarmNotifications.reconcileConfiguration(context, snapshot)
        syncManagedAlarms(context, manager, snapshot, createMissing = true) && originalsSynced
    }

    private fun readAlarmSnapshot(context: Context): AlarmSnapshot {
        val database = AlarmDatabase(context)
        return try {
            database.getSnapshot()
        } finally {
            database.close()
        }
    }

    private fun reconcileSavedAlarms(context: Context, manager: NotificationManager, database: AlarmDatabase): Boolean {
        return runCatching {
            val snapshot = database.getSnapshot()
            AlarmNotifications.reconcileConfiguration(context, snapshot)
            syncManagedAlarms(context, manager, snapshot, createMissing = true)
        }.getOrElse {
            Log.w(
                "NotificationChannels",
                "Could not reconcile saved alarm channels",
                it,
            )
            false
        }
    }

    private fun restoreMayReplaceChannels(
        manager: NotificationManager,
        current: AlarmSnapshot,
        shared: Map<String, AlarmSoundSettings>,
        custom: Map<AlarmThresholdKey, AlarmSoundSettings>,
    ): Boolean = alarmDefinitions.keys.any { type ->
        val previous = current.effective(type)
        val channel = registeredChannel(manager, alarmChannelId(type, previous))
        channel != null && shouldChangeAlarmChannel(
            previous.sound,
            shared[type] ?: AlarmSoundSettings(),
            channel,
        )
    } || customByThreshold(current).any { (key, previous) ->
        val channel = previous.channelId?.let { registeredChannel(manager, it) } ?: return@any false
        val requested = custom[key]
        requested == null || shouldChangeAlarmChannel(previous.sound, requested, channel)
    }

    private fun customByThreshold(snapshot: AlarmSnapshot): Map<AlarmThresholdKey, AlarmConfiguration> = buildMap {
        for (alarm in projectAlarms(snapshot.rules).types.flatMap { it.alarms }) {
            val key = alarm.thresholdKey ?: continue
            val configuration = snapshot.custom[alarm.id] ?: continue
            put(key, configuration)
        }
    }

    private fun syncManagedAlarms(
        context: Context,
        manager: NotificationManager,
        snapshot: AlarmSnapshot,
        createMissing: Boolean,
    ): Boolean {
        var allSynced = true
        fun syncOne(id: String, operation: () -> Unit) {
            try {
                operation()
            } catch (failure: RuntimeException) {
                allSynced = false
                Log.w(
                    "NotificationChannels",
                    "Could not synchronize alarm channel=$id error=${failure.javaClass.simpleName}",
                )
            }
        }

        val retained = mutableSetOf<String>()
        fun sync(definition: Definition, key: AlarmThresholdKey?, configuration: AlarmConfiguration, sourceId: String) {
            val id = configuration.channelId ?: return
            retained += id
            syncOne(id) {
                val channel = manager.getNotificationChannel(id)
                if (channel != null) {
                    refreshName(manager, channel, alarmName(context, definition, key))
                } else if (createMissing) {
                    syncAlarmGroup(context, manager, createIfMissing = true)
                    createAlarmChannel(
                        context,
                        manager,
                        definition,
                        id,
                        key,
                        configuration.sound,
                        manager.getNotificationChannel(sourceId) ?: manager.getNotificationChannel(
                            definition.id,
                        ),
                        recreating = true,
                    )
                }
            }
        }
        for ((type, definition) in alarmDefinitions) {
            val shared = snapshot.effective(type)
            sync(definition, null, shared, type)
            syncOne(type) {
                val original = manager.getNotificationChannel(type) ?: return@syncOne
                val name = context.getString(definition.name)
                refreshName(
                    manager,
                    original,
                    if (alarmChannelId(type, shared) == type) name
                    else context.getString(R.string.alarm_inactive_channel_name, name),
                )
            }
        }
        for ((key, configuration) in customByThreshold(snapshot)) {
            val definition = alarmDefinitions.getValue(key.type)
            sync(
                definition,
                key,
                configuration,
                alarmChannelId(key.type, snapshot.effective(key.type)),
            )
        }
        val channels = try {
            manager.notificationChannels
        } catch (failure: RuntimeException) {
            Log.w(
                "NotificationChannels",
                "Could not list obsolete alarm channels error=${failure.javaClass.simpleName}",
            )
            return false
        }
        for (channel in channels) {
            if (channel.id.startsWith(MANAGED_ALARM_PREFIX) && channel.id !in retained) {
                Log.i("NotificationChannels", "Removing obsolete alarm channel=${channel.id}")
                syncOne(channel.id) { manager.deleteNotificationChannel(channel.id) }
            }
        }
        return allSynced
    }

    private fun newChannelId(): String = MANAGED_ALARM_PREFIX + UUID.randomUUID().toString()

    @VisibleForTesting
    @Synchronized
    internal fun <T> withAlarmChannelLock(context: Context, operation: () -> T): T = RandomAccessFile(
        context.noBackupFilesDir.resolve("alarm-channels.lock"),
        "rw",
    ).use { file ->
        file.channel.lock().use { operation() }
    }

    private fun alarmName(context: Context, definition: Definition, key: AlarmThresholdKey?): String {
        val type = context.getString(definition.name)
        if (key == null) return type
        val locale = context.resources.configuration.locales[0]
        val value = if (key.type == CHAN_ID_A_TDROP || key.type == CHAN_ID_A_TRISE) {
            val fahrenheit =
                context.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
                    .temperatureUnit(context.getString(R.string.default_temperature_unit)).convertToFahrenheit
            val measure = if (fahrenheit) {
                Measure((key.threshold * 1.8).roundToInt() / 10.0 + 32, MeasureUnit.FAHRENHEIT)
            } else Measure(key.threshold / 10.0, MeasureUnit.CELSIUS)
            MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).format(measure)
        } else NumberFormat.getPercentInstance(locale).format(key.threshold / 100.0)
        return context.getString(R.string.alarm_custom_channel_name, type, value)
    }

    private inline fun <T> channelOperation(description: String, operation: () -> T): T = try {
        operation()
    } catch (failure: RuntimeException) {
        val cause = failure.cause ?: failure
        Log.w(
            "NotificationChannels",
            "Failed to $description error=${cause.javaClass.name} at=${cause.stackTrace.firstOrNull()}",
        )
        throw AlarmChannelRegistrationException("Failed to $description", failure)
    }

    private fun registeredChannel(manager: NotificationManager, id: String): NotificationChannel? =
        channelOperation("read alarm channel=$id") { manager.getNotificationChannel(id) }

    private fun createAlarmChannel(
        context: Context,
        manager: NotificationManager,
        definition: Definition,
        id: String,
        key: AlarmThresholdKey?,
        settings: AlarmSoundSettings,
        source: NotificationChannel?,
        recreating: Boolean = false,
    ): NotificationChannel {
        val importance = source?.importance ?: NotificationManager.IMPORTANCE_HIGH
        val sound = if (source != null) source.sound
        else RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val attributes = alarmAudioAttributes(settings.volumeCategory.audioUsage)
        val registration = if (recreating) "existing-id" else "new-id"
        val request =
            "type=${definition.id} threshold=${key?.threshold} channel=$id registration=$registration " +
                "source=${source?.id} stream=${settings.volumeCategory} requestedUsage=${attributes.usage} " +
                "requestedContentType=${attributes.contentType} requestedImportance=$importance " +
                "requestedHasSound=${sound != null} playback=${settings.playback}"
        val registered = channelOperation("register alarm channel $request") {
            val channel =
                NotificationChannel(id, alarmName(context, definition, key), importance).apply {
                    group = CHAN_GROUP_ID_ALARMS
                    setSound(sound, attributes)
                    if (source == null) {
                        enableLights(true)
                        lightColor = -0xcc4a1b
                        vibrationPattern =
                            longArrayOf(0, 500, 500, 500, 500, 1000, 1000, 1000, 1000)
                        enableVibration(true)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    } else {
                        description = source.description
                        enableLights(source.shouldShowLights())
                        lightColor = source.lightColor
                        if (Build.VERSION.SDK_INT >= 35 && source.vibrationEffect != null) {
                            vibrationEffect = source.vibrationEffect
                        } else vibrationPattern = source.vibrationPattern
                        enableVibration(source.shouldVibrate())
                        setShowBadge(source.canShowBadge())
                        lockscreenVisibility = source.lockscreenVisibility
                        if (manager.isNotificationPolicyAccessGranted) setBypassDnd(source.canBypassDnd())
                    }
                }
            manager.createNotificationChannel(channel)
            manager.getNotificationChannel(id)
        } ?: run {
            Log.w("NotificationChannels", "Alarm channel missing after registration $request")
            throw AlarmChannelRegistrationException("Android did not register the alarm channel")
        }
        val details = "$request ${registeredAlarmDetails(registered)}"
        val soundMatches = registered.sound == sound
        if (registered.audioAttributes != attributes || registered.importance != importance || !soundMatches ||
            (source != null && registered.canBypassDnd() != source.canBypassDnd())
        ) {
            Log.w(
                "NotificationChannels",
                "Android adjusted alarm channel settings $details soundMatches=$soundMatches bypassDnd=${registered.canBypassDnd()}",
            )
        } else {
            Log.i("NotificationChannels", "Registered alarm channel $details")
        }
        // Reusing an ID lets Android restore that channel's own settings. The parent only supplies defaults.
        if (!recreating) {
            if (source != null && registered.importance != importance) {
                throw AlarmChannelRegistrationException("Android changed the alarm channel importance")
            }
            if (!soundMatches) {
                throw AlarmChannelRegistrationException("Android changed the selected alarm sound")
            }
        }
        return registered
    }

    private val AlarmVolumeCategory.audioUsage: Int
        get() = when (this) {
            AlarmVolumeCategory.NOTIFICATIONS -> AudioAttributes.USAGE_NOTIFICATION
            AlarmVolumeCategory.ALARMS -> AudioAttributes.USAGE_ALARM
            AlarmVolumeCategory.MEDIA -> AudioAttributes.USAGE_MEDIA
        }

    private fun alarmAudioAttributes(usage: Int): AudioAttributes {
        return AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(usage).build()
    }

    fun registeredAlarmDetails(channel: NotificationChannel?): String = if (channel == null) "registered=false"
    else "usage=${channel.audioAttributes?.usage} contentType=${channel.audioAttributes?.contentType} " +
        "importance=${channel.importance} blocked=${channel.importance == NotificationManager.IMPORTANCE_NONE} " +
        "hasSound=${channel.sound != null}"

    fun ensureForegroundChannelCreated(context: Context) {
        ensureChannel(
            context,
            context.getSystemService(NotificationManager::class.java),
            mainChannel,
            minimal = true,
        )
    }

    fun ensureChannelsCreated(context: Context) {
        ensureMonitoringChannelsCreated(context)
        syncAlarmChannels(context, ensureOriginals = true)
    }

    fun ensureMonitoringChannelsCreated(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        for (definition in definitions) {
            if (!definition.alarm) ensureChannel(
                context,
                manager,
                definition,
            )
        }
    }

    fun refreshExistingChannelNames(
        context: Context,
        runManagedRefresh: (() -> Unit) -> Unit = { refresh -> refresh() },
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channels = manager.notificationChannels
        val hasManagedAlarms = channels.any { it.id.startsWith(MANAGED_ALARM_PREFIX) }
        for (channel in channels) {
            val definition = definitions.firstOrNull { it.id == channel.id } ?: continue
            if (definition.alarm && hasManagedAlarms) continue
            refreshName(context, manager, definition, channel)
        }
        syncAlarmGroup(context, manager, createIfMissing = false)
        if (hasManagedAlarms) runManagedRefresh {
            runCatching {
                withAlarmChannelLock(context) {
                    syncManagedAlarms(
                        context,
                        manager,
                        readAlarmSnapshot(context),
                        createMissing = false,
                    )
                }
            }.onFailure { Log.w("NotificationChannels", "Could not refresh alarm channels", it) }
        }
    }

    private fun ensureChannel(
        context: Context,
        manager: NotificationManager,
        definition: Definition,
        minimal: Boolean = false,
        sound: AlarmSoundSettings = AlarmSoundSettings(),
    ) {
        val existing = manager.getNotificationChannel(definition.id)
        if (existing != null) {
            // Replaced originals get their localized name during alarm synchronization.
            if (!definition.alarm) refreshName(context, manager, definition, existing)
            return
        }
        if (definition.alarm) {
            createAlarmChannel(
                context,
                manager,
                definition,
                definition.id,
                null,
                sound,
                null,
                recreating = true,
            )
            return
        }
        val channel = NotificationChannel(
            definition.id,
            context.getString(definition.name),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.setSound(null, null)
        channel.enableLights(false)
        channel.enableVibration(false)
        channel.setShowBadge(false)
        // Preserve the original minimal channel before entering foreground mode.
        if (!minimal) channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        manager.createNotificationChannel(channel)
    }

    private fun refreshName(
        context: Context,
        manager: NotificationManager,
        definition: Definition,
        channel: NotificationChannel,
    ) = refreshName(manager, channel, context.getString(definition.name))

    private fun refreshName(manager: NotificationManager, channel: NotificationChannel, name: String) {
        if (channel.name.toString() != name) {
            channel.name = name
            manager.createNotificationChannel(channel)
        }
    }

    private fun syncAlarmGroup(context: Context, manager: NotificationManager, createIfMissing: Boolean) =
        channelOperation("synchronize alarm channel group=$CHAN_GROUP_ID_ALARMS") {
            val existing =
                manager.notificationChannelGroups.firstOrNull { it.id == CHAN_GROUP_ID_ALARMS }
            if (existing == null && !createIfMissing) return@channelOperation
            val name = context.getString(R.string.channel_group_name_alarms)
            if (existing?.name?.toString() == name) return@channelOperation
            val group = NotificationChannelGroup(CHAN_GROUP_ID_ALARMS, name)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) group.description =
                existing?.description
            manager.createNotificationChannelGroup(group)
        }
}
