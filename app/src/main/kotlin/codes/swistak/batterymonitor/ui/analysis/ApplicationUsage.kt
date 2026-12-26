/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.analysis

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.EnergyReport
import codes.swistak.batterymonitor.analysis.NamedUsage
import codes.swistak.batterymonitor.analysis.localProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun AppIcon(packageName: String?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { 36.dp.roundToPx() }
    val icon by produceState<ImageBitmap?>(null, packageName, px) {
        value = null
        if (packageName != null) value = withContext(Dispatchers.IO) {
            try {
                context.packageManager.getApplicationIcon(packageName).toBitmap(px, px).asImageBitmap()
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }
    }
    val bitmap = icon
    if (bitmap == null) Icon(painterResource(R.drawable.ui_layers), null, modifier.size(36.dp).padding(5.dp))
    else Image(bitmap, null, modifier.size(36.dp))
}

@Composable
internal fun mah(value: Double) = number(value) + " mAh"

@Composable
internal fun ValueLine(label: String, value: String, labelDetail: String? = null, valueDetail: String? = null) {
    val type = MaterialTheme.typography
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = type.bodyMedium)
            if (labelDetail != null) Text(labelDetail, style = type.bodySmall, color = muted)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(value, style = type.titleSmall)
            if (valueDetail != null) Text(valueDetail, style = type.bodySmall, color = muted)
        }
    }
}

@Composable
internal fun period(start: Long, end: Long? = null): String {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale).withZone(ZoneId.systemDefault())
    }
    val from = format.format(Instant.ofEpochMilli(start))
    return if (end == null) from else from + " – " + format.format(Instant.ofEpochMilli(end))
}

@Composable
internal fun EnergyCaption(report: EnergyReport) {
    val text = stringResource(R.string.analysis_energy_source, report.source, analysisDuration(report.coveredMillis))
    Text(
        if (report.partial) text + " · " + stringResource(R.string.analysis_partial) + "\n" +
            period(report.start, report.end) else text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun RecordingPrompt(recording: Boolean, saving: Boolean, activate: () -> Unit) {
    val type = MaterialTheme.typography
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!recording) Text(stringResource(R.string.analysis_optin), style = type.titleMedium)
            Text(
                stringResource(if (recording) R.string.analysis_access else R.string.analysis_privacy),
                style = type.bodyMedium,
            )
            Button(activate, enabled = !saving) {
                Text(stringResource(if (recording) R.string.analysis_grant else R.string.analysis_enable))
            }
        }
    }
}

@Composable
internal fun AppHeader(
    report: AnalysisData,
    saving: Boolean,
    activate: () -> Unit,
    sort: AppSort,
    onSort: (AppSort) -> Unit,
) {
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!report.recording || !report.access) {
            RecordingPrompt(report.recording, saving, activate)
        } else if (report.apps.isEmpty()) {
            Text(stringResource(R.string.analysis_empty), style = type.bodyMedium)
        }
        if (report.apps.isNotEmpty()) {
            report.source?.let { source ->
                val coverage = if (report.partial) " · " + stringResource(R.string.analysis_partial) else ""
                Text(
                    stringResource(R.string.analysis_source, source) + coverage,
                    style = type.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            report.energy?.let { EnergyCaption(it) }
            if (AppSort.DRAIN in report.appSorts) Text(
                stringResource(R.string.analysis_drain_hint),
                style = type.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AppSortMenu(report.appSorts, sort, onSort)
        }
    }
}

@Composable
private fun AppSort.label() = when (this) {
    AppSort.TIME -> stringResource(R.string.analysis_time)
    AppSort.ENERGY -> stringResource(R.string.analysis_energy) + " (mAh)"
    AppSort.DRAIN -> stringResource(R.string.analysis_sort_drain) + " (" + stringResource(R.string.percent_symbol) + ")"
}

@Composable
private fun AppSortMenu(options: List<AppSort>, sort: AppSort, onSort: (AppSort) -> Unit) {
    val type = MaterialTheme.typography
    if (options.size < 2) {
        Text(sort.label(), style = type.titleMedium)
        return
    }
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = true }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.analysis_sort),
                    style = type.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(sort.label(), style = type.titleMedium)
            }
            Icon(painterResource(R.drawable.ui_chev), null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (option in options) {
                DropdownMenuItem(
                    text = { Text(option.label()) },
                    leadingIcon = { RadioButton(selected = option == sort, onClick = null) },
                    modifier = Modifier.semantics { selected = option == sort },
                    onClick = {
                        expanded = false
                        onSort(option)
                    },
                )
            }
        }
    }
}

@Composable
internal fun AppEntry(
    entry: NamedUsage,
    sort: AppSort,
    maximum: Double,
    highlighted: Boolean,
    first: Boolean,
    last: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val row = entry.row
    AnalysisListItem(first, last, highlighted) {
        Row(
            Modifier.fillMaxWidth().semantics { selected = highlighted }.clickable(onClick = onClick).padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AppIcon(row.packages.singleOrNull()?.takeIf { row.userId == localProfile })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    entry.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val time = row.duration?.let { analysisDuration(it) } ?: "—"
                val energy = row.power?.let { mah(it.totalMah) } ?: "— mAh"
                val drain = row.deviceDrain?.let { "≈ " + points(it) } ?: "— " + stringResource(R.string.percent_symbol)
                val (primary, second, third) = when (sort) {
                    AppSort.TIME -> Triple(time, energy, drain)
                    AppSort.ENERGY -> Triple(energy, time, drain)
                    AppSort.DRAIN -> Triple(drain, time, energy)
                }
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        primary,
                        Modifier.padding(end = 12.dp),
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.primary,
                    )
                    Text(
                        second,
                        Modifier.padding(end = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    Text(third, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                val metric = sort.value(row)
                if (metric != null && maximum > 0) {
                    LinearProgressIndicator(
                        progress = { (metric / maximum).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clearAndSetSemantics {},
                        drawStopIndicator = {},
                    )
                }
            }
        }
    }
}

@Composable
internal fun AppDetails(entry: NamedUsage, data: AnalysisData, history: () -> Unit) {
    val row = entry.row
    val context = LocalContext.current
    val pkg = row.packages.singleOrNull()?.takeIf { row.userId == localProfile }
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppIcon(pkg)
            Column {
                Text(entry.name, style = type.titleMedium)
                val id = listOfNotNull(
                    row.packages.takeIf { it.isNotEmpty() }?.joinToString(", "),
                    row.uid?.let { "UID $it" },
                ).joinToString(" · ")
                if (id != entry.name) {
                    Text(id, style = type.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (row.packages.size > 1) Text(stringResource(R.string.analysis_shared), style = type.bodyMedium)
        row.duration?.let {
            ValueLine(stringResource(R.string.analysis_time), analysisDuration(it))
            Text(period(row.intervals.first().start, row.intervals.maxOf { part -> part.end }), style = type.bodySmall)
            UsageChart(data, entry)
        }
        row.power?.let { power ->
            ValueLine(stringResource(R.string.analysis_energy), mah(power.totalMah))
            power.foregroundMah?.let { ValueLine(stringResource(R.string.analysis_fg), mah(it)) }
            power.backgroundMah?.let { ValueLine(stringResource(R.string.analysis_bg), mah(it)) }
            power.serviceMah?.let { ValueLine(stringResource(R.string.analysis_service), mah(it)) }
            data.energy?.let { EnergyCaption(it) }
        }
        row.deviceDrain?.let {
            ValueLine(stringResource(R.string.analysis_while), "≈ " + points(it))
            Text(stringResource(R.string.analysis_estimate), style = type.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(history) { Text(stringResource(R.string.analysis_history)) }
            if (pkg != null) TextButton({
                openSettings(
                    context,
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)),
                )
            }) { Text(stringResource(R.string.analysis_info)) }
        }
    }
}
