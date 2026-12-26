/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.analysis

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.AnalysisEnergy
import codes.swistak.batterymonitor.analysis.AppUsage
import codes.swistak.batterymonitor.analysis.ScreenUsage
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.monitoring.ScreenUsageRecorder
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.processSettings
import codes.swistak.batterymonitor.ui.components.TooltipIconButton
import codes.swistak.batterymonitor.ui.history.HistoryChangeEffect
import codes.swistak.batterymonitor.ui.history.HistoryRangeControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

internal fun openSettings(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        Toast.makeText(context, R.string.analysis_no_settings, Toast.LENGTH_SHORT).show()
    } catch (_: SecurityException) {
        Toast.makeText(context, R.string.analysis_no_settings, Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun readReport(
    label: String,
    custom: HistoryRangeState?,
    revision: Int,
    onFailure: (Boolean) -> Unit,
): AnalysisData? {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var data by remember(label, custom) { mutableStateOf<AnalysisData?>(null) }
    val notifyFailure by rememberUpdatedState(onFailure)
    val changes = remember(label, custom) { Channel<Unit>(Channel.CONFLATED) }
    HistoryChangeEffect(
        onActivated = {},
        onChanged = { changes.trySend(Unit) },
        additionalAction = ScreenUsageRecorder.ACTION_ANALYSIS_CHANGED,
    )
    LaunchedEffect(owner, label, custom, revision) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            suspend fun read(refreshing: Boolean) = withContext(Dispatchers.IO) {
                loadAnalysis(context, label, custom, System.currentTimeMillis(), refreshing)
            }
            notifyFailure(false)
            try {
                PrivilegedAccess.initialize(context)
                withContext(Dispatchers.IO) {
                    PrivilegedAccess.setEnabled(PrivilegedAccessSettings.read(context.processSettings()))
                }
                val cached = read(refreshing = true)
                data = cached
                if (cached.recording) {
                    val now = System.currentTimeMillis()
                    withContext(Dispatchers.IO) {
                        AppUsage.collect(context, now)
                        AnalysisEnergy.collect(context, now)
                    }
                    data = read(refreshing = false)
                }
            } catch (_: android.database.SQLException) {
                if (data?.energyGap == EnergyGap.CHECKING) data = data?.copy(energyGap = EnergyGap.UNAVAILABLE)
                notifyFailure(true)
            }
            // Serialize database refreshes with the foreground read, including writes made while it ran.
            for (change in changes) {
                try {
                    data = read(refreshing = false)
                    notifyFailure(false)
                } catch (_: android.database.SQLException) {
                    notifyFailure(true)
                }
            }
        }
    }

    return data
}

@Composable
internal fun AnalysisRoute(
    initialRange: HistoryRangeState?,
    onHistory: (HistoryRangeState, String?, Int?) -> Unit,
    modifier: Modifier = Modifier,
    initialLabel: String? = null,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var label by rememberSaveable { mutableStateOf(initialLabel ?: defaultLabel(initialRange)) }
    var start by rememberSaveable { mutableLongStateOf(initialRange?.start ?: 0L) }
    var end by rememberSaveable { mutableLongStateOf(initialRange?.end ?: 0L) }
    var revision by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var mode by rememberSaveable { mutableIntStateOf(R.string.analysis_apps) }
    var appSort by rememberSaveable { mutableStateOf(AppSort.TIME) }
    val custom = selectedRange(start, end)
    val report = readReport(label, custom, revision) { failed = it }

    fun select(range: HistoryRangeState?, id: String) {
        start = range?.start ?: 0
        end = range?.end ?: 0
        label = id
        revision++
    }

    fun change(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                action()
            } catch (_: android.database.SQLException) {
                failed = true
            } finally {
                saving = false
            }
        }
    }

    val scale = LocalConfiguration.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        val wide = maxWidth >= 740.dp * scale
        val tabs = @Composable {
            AnalysisTabs(mode) { selected ->
                if (shouldRefreshSystem(mode, selected, report)) revision++
                mode = selected
            }
        }
        if (report == null) {
            Box(Modifier.align(Alignment.Center)) { LoadingReport(failed) { revision++ } }
        } else {
            AnalysisContent(report, wide, mode, tabs, onHistory, appSort, { appSort = it }, saving, activate = {
                change {
                    val enabled = enableRecording(context, owner.lifecycle)
                    if (enabled) revision++ else failed = true
                }
            }) {
                RangeHeader(report, ::select, { revision++ }) { id ->
                    change {
                        markPeriod(context, id)
                        select(null, id)
                    }
                }
                if (failed) Text(stringResource(R.string.analysis_error), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

internal fun shouldRefreshSystem(
    previous: Int,
    selected: Int,
    report: AnalysisData?,
    now: Long = System.currentTimeMillis(),
) = selected == R.string.analysis_system && previous != selected && report?.needsEnergyCheck(now) == true

private suspend fun markPeriod(context: Context, id: String) = withContext(Dispatchers.IO) {
    if (id == "reset") ScreenUsage.reset(context) else ScreenUsage.startMeasurement(context)
}

@Composable
private fun LoadingReport(failed: Boolean, retry: () -> Unit) {
    if (failed) TextButton(retry) { Text(stringResource(R.string.analysis_error)) }
    else CircularProgressIndicator()
}

private suspend fun enableRecording(context: Context, lifecycle: Lifecycle): Boolean {
    if (!withContext(Dispatchers.IO) { AppUsage.setEnabled(context, true) }) return false
    val access = withContext(Dispatchers.IO) {
        AppUsage.collect(context, System.currentTimeMillis())
        AppUsage.hasAccess(context)
    }
    if (!access && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
        openSettings(context, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
    }
    return true
}

@Composable
internal fun AnalysisTabs(mode: Int, select: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (id in listOf(R.string.analysis_apps, R.string.analysis_system, R.string.analysis_live)) {
            FilterChip(selected = mode == id, onClick = { select(id) }, label = { Text(stringResource(id)) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AnalysisContent(
    report: AnalysisData,
    wide: Boolean,
    mode: Int,
    tabs: @Composable () -> Unit,
    onHistory: (HistoryRangeState, String?, Int?) -> Unit,
    appSort: AppSort,
    onSort: (AppSort) -> Unit,
    saving: Boolean,
    activate: () -> Unit,
    header: @Composable () -> Unit,
) {
    var selected by rememberSaveable(mode, report.label) { mutableStateOf<String?>(null) }
    val live = if (mode == R.string.analysis_live) liveProcesses(wide) else null
    val app = selected?.let { key -> report.apps.firstOrNull { it.row.key == key } }
    val details = @Composable {
        if (app != null) AppDetails(app, report) {
            selected = null
            onHistory(report.range, app.row.foregroundPackage, app.row.userId)
        }
    }
    val summary = @Composable {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            header()
            DeviceSummary(report, if (wide) app else null) { onHistory(report.range, null, null) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        if (wide) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                summary()
                if (live != null) live.details() else details()
            }
            BackHandler(app != null) { selected = null }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxHeight(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
        ) {
            if (!wide) item { summary() }
            item { tabs() }
            when {
                live != null -> live.rows(this)
                mode == R.string.analysis_system -> item { SystemSummary(report, saving, activate) }
                else -> appRows(report, saving, activate, appSort, app, onSort) { selected = it }
            }
        }
    }
    if (!wide && app != null) {
        ModalBottomSheet(onDismissRequest = { selected = null }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
                details()
            }
        }
    }
}

private fun LazyListScope.appRows(
    report: AnalysisData,
    saving: Boolean,
    activate: () -> Unit,
    preferredSort: AppSort,
    app: codes.swistak.batterymonitor.analysis.NamedUsage?,
    onSort: (AppSort) -> Unit,
    select: (String?) -> Unit,
) {
    val sort = preferredSort.takeIf { it in report.appSorts } ?: report.appSorts.firstOrNull() ?: AppSort.TIME
    val sorted = report.sortedApps(sort)
    val max = sorted.firstOrNull()?.let { sort.value(it.row) } ?: 0.0
    item {
        AppHeader(report, saving, activate, sort, onSort)
    }
    itemsIndexed(sorted, key = { _, entry -> entry.row.key }) { index, entry ->
        AppEntry(entry, sort, max, entry == app, index == 0, index == sorted.lastIndex) {
            select(if (entry == app) null else entry.row.key)
        }
    }
    report.energy?.unattributedMah?.let { amount ->
        item { ValueLine(stringResource(R.string.analysis_unassigned), mah(amount)) }
    }
}

@Composable
private fun RangeHeader(
    report: AnalysisData,
    onRange: (HistoryRangeState, String) -> Unit,
    refresh: () -> Unit,
    mark: (String) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            HistoryRangeControl(report.range, report.label, onRange, ZoneId.systemDefault(), analysis = true)
        }
        Box {
            val more = stringResource(R.string.analysis_more)
            TooltipIconButton(more, { menu = true }) { Icon(painterResource(R.drawable.ui_more), more) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.diag_action_refresh)) }, {
                    menu = false
                    refresh()
                })
                DropdownMenuItem({ Text(stringResource(R.string.analysis_measure)) }, {
                    menu = false
                    mark("measurement")
                })
                DropdownMenuItem({ Text(stringResource(R.string.analysis_reset)) }, {
                    menu = false
                    confirm = true
                })
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.analysis_reset)) },
        text = { Text(stringResource(R.string.analysis_reset_detail)) },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton({
                confirm = false
                mark("reset")
            }) { Text(stringResource(R.string.analysis_reset)) }
        },
    )
}
