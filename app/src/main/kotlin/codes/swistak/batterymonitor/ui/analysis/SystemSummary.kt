/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.analysis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.EnergyReport
import codes.swistak.batterymonitor.logs.HistoryPowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.ui.history.componentName
import codes.swistak.batterymonitor.ui.theme.BatterySpacing

@Composable
internal fun SystemSummary(report: AnalysisData, saving: Boolean, activate: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val energy = report.energy
    Column(verticalArrangement = Arrangement.spacedBy(BatterySpacing.md)) {
        report.energyStatus?.lastSuccess?.let { time ->
            Text(
                stringResource(R.string.diag_app_energy_read, period(time)),
                style = type.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        val gap = report.energyGap
        if (gap != null && gap != EnergyGap.RECORDING) {
            Text(
                stringResource(energyMessage(report, gap)),
                style = type.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
        if (energy != null) AndroidComponents(energy)
        val monitors = report.monitors
        if (monitors.isNotEmpty()) {
            val channels = remember(monitors) { monitors.map { HistoryPowerMonitorChannel(it.channel, true) } }
            EnergyList(stringResource(R.string.analysis_rails)) {
                Text(
                    stringResource(R.string.analysis_rails_note),
                    style = type.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                for ((kind, rows) in monitors.groupBy { it.channel.type }) {
                    val title = stringResource(
                        if (kind == PowerMonitorChannel.TYPE_CONSUMER) R.string.history_component_subsystems
                        else R.string.history_component_rails,
                    )
                    val commonDuration = rows.map { it.coveredMillis }.distinct().singleOrNull()
                    Text(
                        if (commonDuration == null) title
                        else stringResource(R.string.history_component_title, title, analysisDuration(commonDuration)),
                        modifier = Modifier.padding(top = BatterySpacing.sm).semantics { heading() },
                        style = type.labelLarge,
                        color = colors.primary,
                    )
                    for ((channel, energyMwh, _, _, coveredMillis) in rows) {
                        val name = componentName(channel, channels)
                        val label = if (commonDuration != null) name else stringResource(
                            R.string.history_component_title,
                            name,
                            analysisDuration(coveredMillis),
                        )
                        ValueLine(label, "${number(energyMwh)} mWh")
                    }
                }
            }
        }
        if (gap == EnergyGap.RECORDING) {
            RecordingPrompt(report.recording, saving, activate)
        }
    }
}

private fun energyMessage(report: AnalysisData, gap: EnergyGap) = when (gap) {
    EnergyGap.ACCESS -> R.string.analysis_energy_access
    EnergyGap.CHECKING -> R.string.settings_operation_processing
    EnergyGap.WAITING -> report.energyStatus?.issue?.message ?: R.string.analysis_energy_waiting
    EnergyGap.UNAVAILABLE -> report.energyStatus?.issue?.message ?: R.string.analysis_energy_unavailable
    else -> R.string.analysis_no_energy
}

private const val PERCENT_SCALE = 100.0

internal fun EnergyReport.componentShares(): Map<String, Double> {
    val total = totalMah?.takeIf { it.isFinite() && it > 0 } ?: return emptyMap()
    // Components can be missing. Never use the sum of the visible rows as the denominator.
    val consistent = components.values.all { it in 0.0..total } &&
        components.values.sum() <= total + Math.ulp(total) * components.size
    return if (consistent) components.mapValues { (_, amount) -> amount / total * PERCENT_SCALE } else emptyMap()
}

@Composable
private fun AndroidComponents(energy: EnergyReport) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    EnergyList(stringResource(R.string.analysis_components)) {
        EnergyCaption(energy)
        ValueLine(stringResource(R.string.analysis_total), energy.totalMah?.let { mah(it) } ?: "—")
        if (energy.components.isNotEmpty()) {
            val shares = remember(energy) { energy.componentShares() }
            if (shares.isNotEmpty()) Text(
                stringResource(R.string.analysis_component_share),
                style = type.bodySmall,
                color = colors.onSurfaceVariant,
            )
            HorizontalDivider(color = colors.outlineVariant)
            for ((key, amount) in energy.components.entries.sortedByDescending { it.value }) {
                ValueLine(
                    componentLabel(key),
                    mah(amount),
                    labelDetail = energy.durationsMillis[key]?.let { analysisDuration(it) },
                    valueDetail = shares[key]?.let { points(it) },
                )
            }
            if (energy.uids.isNotEmpty()) Text(
                stringResource(R.string.analysis_overlap),
                style = type.bodySmall,
                color = colors.onSurfaceVariant,
            )
        } else {
            Text(
                stringResource(R.string.current_unavailable),
                style = type.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EnergyList(title: String, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(BatterySpacing.normal),
            verticalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
        ) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

private val componentNames = mapOf(
    "screen" to R.string.diag_profile_display,
    "cpu" to R.string.diag_profile_cpu,
    "bluetooth" to R.string.diag_profile_bluetooth,
    "camera" to R.string.diag_profile_camera,
    "audio" to R.string.diag_profile_audio,
    "video" to R.string.diag_profile_video,
    "flashlight" to R.string.analysis_torch,
    "system_services" to R.string.analysis_services,
    "system services" to R.string.analysis_services,
    "mobile_radio" to R.string.analysis_cell,
    "sensors" to R.string.analysis_sensors,
    "gnss" to R.string.diag_profile_gnss,
    "gps" to R.string.diag_profile_gnss,
    "wifi" to R.string.diag_profile_wifi,
    "wi-fi" to R.string.diag_profile_wifi,
    "wakelock" to R.string.analysis_wake,
    "wakelocks" to R.string.analysis_wake,
    "memory" to R.string.diag_profile_memory,
    "phone" to R.string.analysis_phone,
    "ambient_display" to R.string.analysis_doze,
    "idle" to R.string.analysis_idle,
    "other" to R.string.diag_profile_other,
)

@Composable
private fun componentLabel(key: String) = componentNames[key.lowercase()]?.let { stringResource(it) } ?: key
