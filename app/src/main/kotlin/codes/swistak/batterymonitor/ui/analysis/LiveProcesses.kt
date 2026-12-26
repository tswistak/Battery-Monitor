/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.analysis

import android.content.Context
import android.system.Os
import android.system.OsConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.AnalysisCommand
import codes.swistak.batterymonitor.analysis.CpuGroup
import codes.swistak.batterymonitor.analysis.CpuSample
import codes.swistak.batterymonitor.analysis.CpuTicks
import codes.swistak.batterymonitor.analysis.PROFILE_UID_RANGE
import codes.swistak.batterymonitor.analysis.appLabel
import codes.swistak.batterymonitor.analysis.cpuDifference
import codes.swistak.batterymonitor.analysis.groupCpuProcesses
import codes.swistak.batterymonitor.analysis.localProfile
import codes.swistak.batterymonitor.analysis.parseAndroidCpu
import codes.swistak.batterymonitor.analysis.parseCpuTicks
import codes.swistak.batterymonitor.analysis.readAnalysisCommand
import codes.swistak.batterymonitor.ui.components.groupedCardBorder
import codes.swistak.batterymonitor.ui.theme.BatterySpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import kotlin.time.Duration.Companion.milliseconds

private const val EXPANDED_ROTATION = 180f
private const val CPU_REFRESH_MS = 2_000L
private const val SYSTEM_SAMPLE_REFRESH_MS = 5_000L
private const val PERCENT_SCALE = 100.0

private fun NumberFormat.cpuPercent(value: Double) = format(value / PERCENT_SCALE)

private data class CpuRow(val group: CpuGroup, val title: String)

private data class CpuDisplay(
    val sample: CpuSample,
    val source: String,
    val systemSample: Boolean,
    val rows: List<CpuRow>,
)

private fun cpuRows(context: Context, sample: CpuSample, labels: MutableMap<String, String>): List<CpuRow> {
    val pm = context.packageManager
    val local = localProfile
    val packages = sample.processes.mapNotNull { it.uid }.distinct()
        .filter { it / PROFILE_UID_RANGE == local }
        .associateWith { uid ->
            try {
                pm.getPackagesForUid(uid)?.toList().orEmpty()
            } catch (_: SecurityException) {
                emptyList()
            }
        }
    return groupCpuProcesses(sample.processes, packages).map { group ->
        val profile = group.uid?.div(PROFILE_UID_RANGE)
        val pkg = group.packageName
        val title = when {
            profile != null && profile != local -> appLabel(context, group.name, profile)
            pkg != null -> labels.getOrPut(pkg) { appLabel(context, pkg, local) }
            else -> group.name
        }
        CpuRow(group, title)
    }
}

private suspend fun monitorCpu(context: Context, onSample: (CpuDisplay?) -> Unit) {
    val labels = mutableMapOf<String, String>()
    var previous: CpuTicks? = null
    var lastSource: String? = null
    val frequency = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(-1)
    while (currentCoroutineContext().isActive) {
        val next = withContext(Dispatchers.IO) {
            val raw = if (frequency > 0) readAnalysisCommand(context, AnalysisCommand.CPU_TICKS) else null
            val ticks = raw?.let { parseCpuTicks(it.text) }
            if (raw != null && ticks != null) {
                val sample = previous?.takeIf { lastSource == raw.source }
                    ?.let { cpuDifference(it, ticks, frequency) }
                previous = ticks
                lastSource = raw.source
                sample?.let { CpuDisplay(it, raw.source, false, cpuRows(context, it, labels)) }
            } else {
                previous = null
                ensureActive()
                val report = readAnalysisCommand(context, AnalysisCommand.CPU) ?: return@withContext null
                parseAndroidCpu(report.text)?.let { CpuDisplay(it, report.source, true, cpuRows(context, it, labels)) }
            }
        }
        onSample(next)
        if (next == null && previous == null) return
        delay((if (next?.systemSample == true) SYSTEM_SAMPLE_REFRESH_MS else CPU_REFRESH_MS).milliseconds)
    }
}

internal class LiveProcessContent(val details: @Composable () -> Unit = {}, val rows: LazyListScope.() -> Unit)

@Composable
internal fun liveProcesses(wide: Boolean): LiveProcessContent {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    var paused by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var display by remember { mutableStateOf<CpuDisplay?>(null) }
    var unavailable by remember { mutableStateOf(false) }

    LaunchedEffect(owner, paused, retry) {
        if (paused) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            unavailable = false
            display = null
            monitorCpu(context) { display = it }
            unavailable = true
        }
    }

    val current = display ?: return LiveProcessContent {
        item {
            if (unavailable) {
                Text(stringResource(R.string.analysis_cpu_access), style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { retry++ }) { Text(stringResource(R.string.alarms_retry_volume)) }
            } else {
                Text(stringResource(R.string.analysis_cpu_reading))
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = BatterySpacing.md))
            }
        }
    }

    val locale = LocalConfiguration.current.locales[0]
    val percent = remember(locale) { NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 } }
    var selectedKey by remember { mutableStateOf<String?>(null) }
    val selectedRow = current.rows.find { it.group.key == selectedKey }
    val togglePause = {
        if (paused) selectedKey = null
        paused = !paused
    }
    return LiveProcessContent(details = {
        if (selectedRow != null) CpuDetails(selectedRow, percent)
    }) {
        item { CpuSummary(current, percent, paused, togglePause) }
        if (current.rows.isEmpty()) item {
            Text(stringResource(R.string.analysis_cpu_empty), style = MaterialTheme.typography.bodyMedium)
        }
        itemsIndexed(current.rows, key = { _, row -> row.group.key }) { index, row ->
            val selected = row == selectedRow
            AnalysisListItem(first = index == 0, last = index == current.rows.lastIndex, selected = selected) {
                CpuListRow(row, percent, selected) {
                    selectedKey = if (selected) null else row.group.key
                    paused = true
                }
                if (!wide && selected) {
                    CpuDetails(row, percent)
                    TextButton(onClick = togglePause, modifier = Modifier.padding(horizontal = BatterySpacing.sm)) {
                        Text(stringResource(R.string.analysis_cpu_resume))
                    }
                }
            }
        }
    }
}

@Composable
internal fun AnalysisListItem(first: Boolean, last: Boolean, selected: Boolean, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val top = if (first) 20.dp else 0.dp
    val bottom = if (last) 20.dp else 0.dp
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom))
            .background(if (selected) colors.secondaryContainer else colors.surface)
            .groupedCardBorder(first, last, colors.outlineVariant),
    ) {
        content()
        if (!last) HorizontalDivider(color = colors.outlineVariant)
    }
}

@Composable
private fun CpuListRow(row: CpuRow, percent: NumberFormat, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = BatterySpacing.touch)
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onSelect)
            .padding(horizontal = BatterySpacing.normal, vertical = BatterySpacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
    ) {
        AppIcon(row.group.packageName)
        Column(Modifier.weight(1f)) {
            Text(row.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val members = row.group.members
            Text(
                if (members.size == 1) stringResource(R.string.analysis_cpu_pid, members.first().pid.toString())
                else stringResource(R.string.analysis_cpu_count, members.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(percent.cpuPercent(row.group.percent), style = MaterialTheme.typography.titleMedium)
        Icon(painterResource(R.drawable.ui_chev), null, Modifier.rotate(if (selected) EXPANDED_ROTATION else 0f))
    }
}

@Composable
private fun CpuSummary(data: CpuDisplay, percent: NumberFormat, paused: Boolean, onPause: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(BatterySpacing.sm), modifier = Modifier.padding(bottom = 16.dp)) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.medium) {
            Column(Modifier.fillMaxWidth().padding(BatterySpacing.normal)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Column {
                        Text(stringResource(R.string.analysis_cpu_total), style = MaterialTheme.typography.titleMedium)
                        Text(
                            data.sample.devicePercent?.let { percent.cpuPercent(it) } ?: "—",
                            style = MaterialTheme.typography.headlineMedium,
                        )
                    }
                    TextButton(onClick = onPause) {
                        Text(stringResource(if (paused) R.string.analysis_cpu_resume else R.string.analysis_cpu_pause))
                    }
                }
                val timing = data.sample.windowSeconds?.let { stringResource(R.string.analysis_cpu_window, it) }
                Text(
                    listOfNotNull(data.source, timing).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (data.systemSample) {
                    Text(
                        data.sample.ageSeconds?.let { stringResource(R.string.analysis_cpu_age, it) }
                            ?: stringResource(R.string.analysis_cpu_unknown_age),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        Text(
            stringResource(R.string.analysis_cpu_scale),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun CpuDetails(row: CpuRow, percent: NumberFormat) {
    Column(
        Modifier.fillMaxWidth().padding(BatterySpacing.normal),
        verticalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
    ) {
        Text(row.title, style = MaterialTheme.typography.titleLarge)
        row.group.uid?.let { Text(stringResource(R.string.analysis_cpu_uid, it.toString())) }
        row.group.members.forEach { process ->
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text(process.name, style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.analysis_cpu_pid, process.pid.toString()) + " · " +
                    percent.cpuPercent(process.percent),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (process.user != null && process.kernel != null) {
                Text(
                    stringResource(
                        R.string.analysis_cpu_split,
                        percent.cpuPercent(process.user),
                        percent.cpuPercent(process.kernel),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
