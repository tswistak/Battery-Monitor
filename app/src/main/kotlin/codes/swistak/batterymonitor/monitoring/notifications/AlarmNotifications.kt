package codes.swistak.batterymonitor.monitoring.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.annotation.DrawableRes
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.AlarmPlayback
import codes.swistak.batterymonitor.alarms.AlarmProjection
import codes.swistak.batterymonitor.alarms.AlarmSnapshot
import codes.swistak.batterymonitor.alarms.AlarmVolumeCategory
import codes.swistak.batterymonitor.alarms.projectAlarms
import java.util.UUID

internal object AlarmNotifications {
    private const val LOG_TAG = "AlarmNotifications"

    private const val ID = 7
    private const val TAG_PREFIX = "alarm:"
    private const val ACTION_STOP = "codes.swistak.batterymonitor.action.STOP_ALARM"
    private const val EXTRA_EVENT = "alarm_event"
    private const val EXTRA_TRIGGER_VALUE = "alarm_trigger_value"

    @DrawableRes
    private fun smallIcon(type: String): Int = when (type) {
        NotificationChannels.CHAN_ID_A_CHARGED -> R.drawable.stat_notify_fully_charged
        NotificationChannels.CHAN_ID_A_CRISE -> R.drawable.stat_notify_charge_rises
        NotificationChannels.CHAN_ID_A_CDROP -> R.drawable.stat_notify_charge_drops
        NotificationChannels.CHAN_ID_A_CHARGING_LIMIT -> R.drawable.stat_notify_charging_limit_met
        NotificationChannels.CHAN_ID_A_DISCHARGING_LIMIT -> R.drawable.stat_notify_discharging_limit_met
        NotificationChannels.CHAN_ID_A_TRISE -> R.drawable.stat_notify_temp_rises
        NotificationChannels.CHAN_ID_A_TDROP -> R.drawable.stat_notify_temp_drops
        NotificationChannels.CHAN_ID_A_HFAIL -> R.drawable.stat_notify_health_failure
        else -> R.drawable.stat_notify_alarm
    }

    private fun tag(type: String, thresholdId: Int?): String =
        TAG_PREFIX + type + if (thresholdId == null) "" else ":$thresholdId"

    private fun StatusBarNotification.isAlarm(): Boolean = id == ID && (tag == null || tag.startsWith(TAG_PREFIX))

    private fun Notification.triggerValue(): Int? =
        extras.getInt(EXTRA_TRIGGER_VALUE).takeIf { extras.containsKey(EXTRA_TRIGGER_VALUE) }

    private fun Notification.isRepeating(): Boolean = flags and Notification.FLAG_INSISTENT != 0

    @Synchronized
    fun post(
        context: Context,
        snapshot: AlarmSnapshot,
        type: String,
        message: String,
        contentIntent: PendingIntent?,
        thresholdId: Int? = null,
        triggerValue: Int? = null,
        projection: AlarmProjection? = null,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val configuration = snapshot.effective(type, thresholdId)
        val channelId = NotificationChannels.alarmChannelId(type, configuration)
        val stream = configuration.sound.volumeCategory
        val category = Notification.CATEGORY_ALARM.takeIf { stream == AlarmVolumeCategory.ALARMS }
        val eventDetails =
            "type=$type thresholdId=$thresholdId channel=$channelId " +
                "requestedStream=$stream category=$category playback=${configuration.sound.playback}"

        val rows = (projection ?: projectAlarms(snapshot.rules)).types.firstOrNull {
            it.definition.type == type
        }
        val rule = rows?.alarms?.firstOrNull { alarm ->
            if (rows.definition.bounds == null) thresholdId == null else alarm.id == thresholdId
        }
        if (rule == null || !rule.enabled || (thresholdId != null && rule.threshold != triggerValue)) {
            Log.i(LOG_TAG, "Skipped alarm: rule removed, disabled or edited; $eventDetails")
            return
        }

        val channel = manager.getNotificationChannel(channelId)
        val groupBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && channel?.group?.let {
            manager.getNotificationChannelGroup(it)?.isBlocked
        } == true
        val details =
            "$eventDetails ${NotificationChannels.registeredAlarmDetails(channel)} " + "groupBlocked=$groupBlocked ${
                audioState(
                    context,
                    manager,
                    stream,
                )
            }"
        val skipReason = when {
            !manager.areNotificationsEnabled() -> "app notifications disabled"
            channel == null -> "channel missing"
            channel.importance == NotificationManager.IMPORTANCE_NONE -> "channel blocked"
            groupBlocked -> "channel group blocked"
            else -> null
        }
        if (skipReason != null) {
            Log.i(LOG_TAG, "Skipped alarm: $skipReason; $details")
            return
        }

        val tag = tag(type, thresholdId)
        val repeat = configuration.sound.playback == AlarmPlayback.REPEAT
        val builder =
            Notification.Builder(context, channelId).setSmallIcon(smallIcon(type))
                .setContentTitle(context.getString(R.string.alarm_notification_title))
                .setContentText(message).setStyle(Notification.BigTextStyle().bigText(message))
                .setVisibility(Notification.VISIBILITY_PUBLIC).setAutoCancel(true)
                .setContentIntent(contentIntent).setCategory(category)
        val extras = Bundle().apply {
            if (triggerValue != null) putInt(EXTRA_TRIGGER_VALUE, triggerValue)
        }
        if (repeat) {
            val event = UUID.randomUUID().toString()
            extras.putString(EXTRA_EVENT, event)
            val stopIntent =
                Intent(context, AlarmStopReceiver::class.java).setAction(ACTION_STOP).setData(
                    Uri.Builder().scheme("battery-alarm").appendPath(tag).appendPath(event).build(),
                )
            val stop = PendingIntent.getBroadcast(
                context,
                0,
                stopIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.stat_notify_alarm),
                    context.getString(R.string.alarm_stop_action),
                    stop,
                ).build(),
            )
        }
        val notification = builder.addExtras(extras).build()
        if (repeat) notification.flags = notification.flags or Notification.FLAG_INSISTENT
        try {
            manager.notify(tag, ID, notification)
            Log.i(LOG_TAG, "Alarm submitted to NotificationManager: $details")
        } catch (error: RuntimeException) {
            Log.w(LOG_TAG, "Alarm submission failed (${error.javaClass.simpleName}): $details")
        }
    }

    private fun audioState(context: Context, manager: NotificationManager, category: AlarmVolumeCategory): String {
        val stream = when (category) {
            AlarmVolumeCategory.NOTIFICATIONS -> AudioManager.STREAM_NOTIFICATION
            AlarmVolumeCategory.ALARMS -> AudioManager.STREAM_ALARM
            AlarmVolumeCategory.MEDIA -> AudioManager.STREAM_MUSIC
        }
        val audio = context.getSystemService(AudioManager::class.java)
        val volume = runCatching { audio.getStreamVolume(stream) }.getOrNull()
        val ringer = runCatching { audio.ringerMode }.getOrNull()
        val filter = runCatching { manager.currentInterruptionFilter }.getOrNull()
        return "requestedStreamVolume=$volume ringerMode=$ringer interruptionFilter=$filter"
    }

    fun hasActiveAlarms(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.isAlarm() }

    fun reconcileConfiguration(
        context: Context,
        snapshot: AlarmSnapshot,
        projection: AlarmProjection? = null,
        recovered: (type: String, value: Int?, repeating: Boolean) -> Boolean = { _, _, _ -> false },
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val active = manager.activeNotifications.filter { it.isAlarm() }
        if (active.isEmpty()) return

        val enabled = buildMap {
            for ((definition, alarms) in (projection ?: projectAlarms(snapshot.rules)).types) {
                for (alarm in alarms.filter { it.enabled }) {
                    put(tag(alarm.type, alarm.id.takeIf { definition.bounds != null }), alarm)
                }
            }
        }
        for (posted in active) {
            val alarm = posted.tag?.let(enabled::get)
            val notification = posted.notification
            val value = notification.triggerValue()
            val repeating = notification.isRepeating()
            val thresholdId = if (alarm?.thresholdKey != null) alarm.id else null
            val config = alarm?.let { snapshot.effective(it.type, thresholdId) }
            val reason = when {
                alarm == null || config == null -> "rule disabled or removed"

                thresholdId != null && alarm.threshold != value -> "threshold changed"

                NotificationChannels.alarmChannelId(
                    alarm.type,
                    config,
                ) != notification.channelId -> "channel changed"

                (config.sound.playback == AlarmPlayback.REPEAT) != repeating -> "playback mode changed"

                recovered(alarm.type, value, repeating) -> "battery condition recovered"

                else -> continue
            }
            manager.cancel(posted.tag, posted.id)
            Log.i(
                LOG_TAG,
                "Cancelled alarm tag=${posted.tag} channel=${notification.channelId} reason=$reason",
            )
        }
    }

    @Synchronized
    fun stop(context: Context, intent: Intent) {
        val paths = intent.data?.pathSegments.orEmpty()
        if (intent.action != ACTION_STOP || paths.size != 2 || !paths[0].startsWith(TAG_PREFIX)) {
            Log.w(LOG_TAG, "Ignored malformed alarm stop action")
            return
        }
        val (tag, event) = paths
        val manager = context.getSystemService(NotificationManager::class.java)
        val posted = manager.activeNotifications.firstOrNull {
            it.id == ID && it.tag == tag && it.notification.extras.getString(EXTRA_EVENT) == event
        }
        if (posted == null) {
            Log.i(LOG_TAG, "Ignored stop action for an alarm event that is no longer active")
            return
        }
        manager.cancel(tag, ID)
        Log.i(
            LOG_TAG,
            "Cancelled alarm tag=$tag channel=${posted.notification.channelId} reason=user stopped",
        )
    }
}

internal class AlarmStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AlarmNotifications.stop(context, intent)
}
