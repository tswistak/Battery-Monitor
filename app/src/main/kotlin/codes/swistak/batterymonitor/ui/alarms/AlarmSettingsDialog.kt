/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.alarms

import android.content.res.Resources
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.AlarmConfiguration
import codes.swistak.batterymonitor.alarms.AlarmPlayback
import codes.swistak.batterymonitor.alarms.AlarmSoundSettings
import codes.swistak.batterymonitor.alarms.AlarmVolumeCategory
import codes.swistak.batterymonitor.monitoring.notifications.AlarmAudioUsageMismatch
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels
import codes.swistak.batterymonitor.ui.components.ActionLabel
import codes.swistak.batterymonitor.ui.components.applicationDialogsAllowed

internal enum class AlarmChannelSaveAction { SAVE, REPLACE, REPAIR }

private val AlarmVolumeCategory.label: Int
    get() = when (this) {
        AlarmVolumeCategory.NOTIFICATIONS -> R.string.alarms_volume_notifications
        AlarmVolumeCategory.ALARMS -> R.string.alarms_volume_alarms
        AlarmVolumeCategory.MEDIA -> R.string.alarms_volume_media
    }

internal fun Resources.describeAlarmUsageMismatch(mismatch: AlarmAudioUsageMismatch): String {
    val usage = mismatch.registeredUsage
    val category = NotificationChannels.registeredVolumeCategory(usage)
    val registered = when {
        category != null -> getString(category.label)
        usage == null -> getString(R.string.status_unknown)
        else -> "${getString(R.string.status_unknown)} ($usage)"
    }
    return getString(
        R.string.alarms_volume_mismatch,
        getString(mismatch.requested.label),
        registered,
    )
}

@Composable
internal fun AlarmSettingsDialog(
    subject: String,
    initialSound: AlarmSoundSettings,
    stored: AlarmConfiguration?,
    creating: Boolean,
    enabled: Boolean,
    busy: Boolean,
    readError: String?,
    error: String?,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onChannelSettings: () -> Unit,
    usageMismatch: AlarmAudioUsageMismatch?,
    onSave: (AlarmConfiguration?, AlarmSoundSettings, AlarmChannelSaveAction) -> Unit,
) {
    val originalPlayback = rememberSaveable { mutableStateOf(stored?.sound?.playback) }.value
    val originalVolume = rememberSaveable { mutableStateOf(stored?.sound?.volumeCategory) }.value
    val originalChannel = rememberSaveable { mutableStateOf(stored?.channelId) }.value
    val expected = if (originalPlayback != null && originalVolume != null) {
        AlarmConfiguration(AlarmSoundSettings(originalPlayback, originalVolume), originalChannel)
    } else null
    var playback by rememberSaveable { mutableStateOf(initialSound.playback) }
    var volume by rememberSaveable { mutableStateOf(initialSound.volumeCategory) }
    var confirmation by rememberSaveable { mutableStateOf<AlarmChannelSaveAction?>(null) }
    if (!applicationDialogsAllowed()) return

    val stale = expected != stored
    val canSave = enabled && !stale
    val problem = if (stale) stringResource(R.string.alarms_conflict) else readError ?: error
    val action = confirmation
    if (action != null) {
        val repair = action == AlarmChannelSaveAction.REPAIR
        AlertDialog(onDismissRequest = { if (!busy) confirmation = null }, title = {
            Text(stringResource(if (repair) R.string.alarms_retry_volume else R.string.alarms_replace_channel_title))
        }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.alarms_replace_channel_message))
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }, confirmButton = {
            TextButton(
                onClick = { onSave(expected, AlarmSoundSettings(playback, volume), action) },
                enabled = canSave,
            ) {
                Text(stringResource(if (repair) R.string.alarms_retry_volume else R.string.charging_diagnostics_save))
            }
        }, dismissButton = {
            TextButton(onClick = { confirmation = null }, enabled = !busy) {
                Text(stringResource(R.string.cancel))
            }
        })
    } else AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.alarm_settings_subtitle)) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    subject,
                    style = MaterialTheme.typography.titleSmall,
                    fontStyle = FontStyle.Italic,
                )
                AlarmSettingsChoices(
                    label = R.string.alarms_playback,
                    options = listOf(
                        AlarmPlayback.ONCE to R.string.alarms_playback_once,
                        AlarmPlayback.REPEAT to R.string.alarms_playback_repeat,
                    ),
                    selected = playback,
                    enabled = canSave,
                    onSelect = { playback = it },
                )
                if (playback == AlarmPlayback.REPEAT) Text(
                    stringResource(R.string.alarms_playback_help),
                    style = MaterialTheme.typography.bodySmall,
                )
                AlarmSettingsChoices(
                    label = R.string.alarms_volume_category,
                    options = AlarmVolumeCategory.entries.map { it to it.label },
                    selected = volume,
                    enabled = canSave,
                    onSelect = { volume = it },
                )
                val volumeHelp =
                    if (volume == AlarmVolumeCategory.MEDIA &&
                        Build.VERSION.SDK_INT >= 35
                    ) R.string.alarms_volume_media_help else R.string.alarms_volume_help
                Text(stringResource(volumeHelp), style = MaterialTheme.typography.bodySmall)
                if (!creating && usageMismatch != null && volume == usageMismatch.requested) {
                    Text(
                        LocalResources.current.describeAlarmUsageMismatch(usageMismatch),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(
                        onClick = { confirmation = AlarmChannelSaveAction.REPAIR },
                        enabled = canSave && playback == initialSound.playback,
                    ) { Text(stringResource(R.string.alarms_retry_volume)) }
                }
                if (!creating) TextButton(onClick = onChannelSettings, enabled = !busy) {
                    ActionLabel(
                        stringResource(R.string.alarms_android_channel_settings),
                        R.drawable.ui_external,
                    )
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (readError != null) TextButton(onClick = onRetry, enabled = !busy) {
                    Text(stringResource(R.string.diag_action_refresh))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val sound = AlarmSoundSettings(playback, volume)
                    val currentVolume = originalVolume ?: AlarmVolumeCategory.NOTIFICATIONS
                    val replacesChannel = !creating && sound.volumeCategory != currentVolume
                    if (replacesChannel) confirmation = AlarmChannelSaveAction.REPLACE
                    else onSave(expected, sound, AlarmChannelSaveAction.SAVE)
                },
                enabled = canSave,
            ) { Text(stringResource(R.string.charging_diagnostics_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun <T> AlarmSettingsChoices(
    label: Int,
    options: List<Pair<T, Int>>,
    selected: T,
    enabled: Boolean,
    onSelect: (T) -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        Text(
            stringResource(label),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
        )
        options.forEach { (value, labelResource) ->
            val checked = value == selected
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .selectable(
                        selected = checked,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(value) },
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RadioButton(checked, onClick = null, enabled = enabled)
                Text(stringResource(labelResource))
            }
        }
    }
}
