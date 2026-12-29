/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.common.showToast
import codes.swistak.batterymonitor.devicebackup.PredictorBackupReader
import codes.swistak.batterymonitor.diagnostics.appendOemDiagnostics
import codes.swistak.batterymonitor.diagnostics.diagnosticReportHeader
import codes.swistak.batterymonitor.monitoring.PredictorStoredState
import codes.swistak.batterymonitor.monitoring.charge.ChargeSettings
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringAvailability
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.temperatureUnit
import codes.swistak.batterymonitor.ui.components.ActionLabel
import codes.swistak.batterymonitor.ui.components.SettingRow
import codes.swistak.batterymonitor.ui.components.TooltipIconButton
import codes.swistak.batterymonitor.ui.components.applicationDialogsAllowed
import codes.swistak.batterymonitor.ui.components.chargeEvidence
import codes.swistak.batterymonitor.ui.components.groupedCardBorder
import codes.swistak.batterymonitor.ui.settings.settingIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.text.NumberFormat
import java.time.Instant
import java.util.Date

private fun DiagnosticOemDetails.toBundle() = Bundle().apply {
    putString("provider", provider)
    putString("schema", schema)
    putString("status", status)
    putString("sensitivity", sensitivity)
    putString("kind", kind)
    putString("scope", scope)
    putString("channel", channel)
    putString("note", note)
    uid?.let { putInt("uid", it) }
    sourceTimestampMillis?.let { putLong("sourceTimestampMillis", it) }
    putString("sourceClock", sourceClock)
    durationMillis?.let { putLong("durationMillis", it) }
    counterEpochMillis?.let { putLong("counterEpochMillis", it) }
    putString("normalizedValue", normalizedValue)
}

private fun Bundle.toOemDetails() = DiagnosticOemDetails(
    provider = getString("provider").orEmpty(),
    schema = getString("schema").orEmpty(),
    status = getString("status").orEmpty(),
    sensitivity = getString("sensitivity").orEmpty(),
    kind = getString("kind"),
    scope = getString("scope"),
    channel = getString("channel"),
    note = getString("note"),
    uid = getInt("uid").takeIf { containsKey("uid") },
    sourceTimestampMillis = getLong("sourceTimestampMillis").takeIf { containsKey("sourceTimestampMillis") },
    sourceClock = getString("sourceClock"),
    durationMillis = getLong("durationMillis").takeIf { containsKey("durationMillis") },
    counterEpochMillis = getLong("counterEpochMillis").takeIf { containsKey("counterEpochMillis") },
    normalizedValue = getString("normalizedValue"),
)

internal val DiagnosticRowSaver = Saver<DiagnosticRow?, Bundle>(save = { row ->
    row?.let {
        Bundle().apply {
            putInt("label", it.label)
            putString("rawKey", it.rawKey)
            putString("value", it.value)
            putString("rawValue", it.rawValue)
            putString("unit", it.unit)
            putString("source", it.source)
            putLong("observedAtMillis", it.observedAtMillis)
            it.observedElapsedMillis?.let { elapsed -> putLong("observedElapsedMillis", elapsed) }
            putLong("checkedAtMillis", it.checkedAtMillis)
            it.checkedElapsedMillis?.let { elapsed -> putLong("checkedElapsedMillis", elapsed) }
            putBoolean("checkFailed", it.checkFailed)
            putBoolean("checkUnsupported", it.checkUnsupported)
            putBoolean("retained", it.retained)
            putString("accessMethod", it.accessMethod)
            putInt("valueLabel", it.valueLabel)
            putString("titleOverride", it.titleOverride)
            it.oem?.let { details -> putBundle("oem", details.toBundle()) }
            it.intervalMillis?.let { interval -> putLong("intervalMillis", interval) }
            putBoolean("unconfirmedKey", it.unconfirmedKey)
            putInt("validationMessage", it.validationMessage)
        }
    }
}, restore = { saved ->
    DiagnosticRow(
        label = saved.getInt("label"),
        rawKey = saved.getString("rawKey").orEmpty(),
        value = saved.getString("value"),
        rawValue = saved.getString("rawValue"),
        unit = saved.getString("unit").orEmpty(),
        source = saved.getString("source").orEmpty(),
        observedAtMillis = saved.getLong("observedAtMillis"),
        accessMethod = saved.getString("accessMethod").orEmpty(),
        valueLabel = saved.getInt("valueLabel"),
        observedElapsedMillis = saved.getLong("observedElapsedMillis")
            .takeIf { saved.containsKey("observedElapsedMillis") },
        checkedAtMillis = saved.getLong("checkedAtMillis"),
        checkedElapsedMillis = saved.getLong("checkedElapsedMillis")
            .takeIf { saved.containsKey("checkedElapsedMillis") },
        checkFailed = saved.getBoolean("checkFailed"),
        checkUnsupported = saved.getBoolean("checkUnsupported"),
        retained = saved.getBoolean("retained"),
        titleOverride = saved.getString("titleOverride"),
        oem = saved.getBundle("oem")?.toOemDetails(),
        intervalMillis = saved.getLong("intervalMillis")
            .takeIf { saved.containsKey("intervalMillis") },
        unconfirmedKey = saved.getBoolean("unconfirmedKey"),
        validationMessage = saved.getInt("validationMessage"),
    )
})

internal data class SavedPredictorDiagnostics(
    val data: PredictorStoredState? = null,
    val checkedAtMillis: Long = 0,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

@Composable
internal fun DiagnosticsRoute(
    viewModel: DiagnosticsViewModel,
    onMonitor: () -> Unit,
    onChargingTools: () -> Unit,
    monitoring:
    kotlinx.coroutines.flow.StateFlow<codes.swistak.batterymonitor.monitoring.presentation.MonitoringUiState>,
    monitorActions: Map<String, MonitorAction>,
    onPrivilegedAccessSettings: () -> Unit,
    onRefreshAppOperation: (() -> Unit) -> Unit,
    appOperationRefreshing: Boolean,
    monitoringStopped: Boolean,
) {
    val context = LocalContext.current
    var savedTabId by rememberSaveable { mutableIntStateOf(DiagnosticsTab.DEFAULT.savedId) }
    val tab = DiagnosticsTab.fromSavedId(savedTabId)
    var resumed by remember { mutableStateOf(false) }
    var predictorRevision by remember { mutableIntStateOf(0) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val monitor by monitoring.collectAsStateWithLifecycle()
    val livePredictor = monitor.availability == MonitoringAvailability.LIVE && !monitoringStopped
    val needsPredictor = tab.needsPredictor
    val savedPredictor by produceState(
        SavedPredictorDiagnostics(loading = needsPredictor && !livePredictor),
        resumed,
        livePredictor,
        needsPredictor,
        predictorRevision,
    ) {
        if (resumed && needsPredictor && !livePredictor) {
            value = value.copy(loading = true, failed = false)
            val (result, checkedAt) = withContext(Dispatchers.IO) {
                val read =
                    runCatching { PredictorBackupReader.read(File(context.applicationInfo.dataDir)) }
                read to System.currentTimeMillis()
            }
            value = result.fold(
                { SavedPredictorDiagnostics(it, checkedAt) },
                { value.copy(checkedAtMillis = checkedAt, loading = false, failed = true) },
            )
        } else if (!needsPredictor || livePredictor) value = value.copy(loading = false)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        resumed = true
        predictorRevision++
        viewModel.setTab(tab)
        viewModel.setActive(true)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        resumed = false
        viewModel.setActive(false)
    }
    DisposableEffect(viewModel) { onDispose { viewModel.setActive(false) } }
    DiagnosticsScreen(
        state,
        {
            viewModel.refresh(refreshBatteryStats = tab != DiagnosticsTab.OVERVIEW)
            if (tab == DiagnosticsTab.OVERVIEW) onRefreshAppOperation { predictorRevision++ }
            if (tab == DiagnosticsTab.RAW) predictorRevision++
        },
        onMonitor,
        onChargingTools,
        onPrivilegedAccessSettings,
        { selected ->
            viewModel.setTab(selected)
            savedTabId = selected.savedId
        },
        monitor.snapshot,
        monitorActions,
        monitor.availability,
        tab,
        savedPredictor,
        appOperationRefreshing,
        monitoringStopped,
    )
}

@Composable
internal fun DiagnosticsScreen(
    state: DiagnosticsState,
    onRefresh: () -> Unit,
    onMonitor: () -> Unit,
    onChargingTools: () -> Unit,
    onPrivilegedAccessSettings: () -> Unit,
    onTab: (DiagnosticsTab) -> Unit = {},
    monitor: codes.swistak.batterymonitor.monitoring.presentation.MonitoringSnapshot? = null,
    monitorActions: Map<String, MonitorAction> = emptyMap(),
    monitorAvailability: MonitoringAvailability = if (monitor ==
        null
    ) MonitoringAvailability.WAITING else MonitoringAvailability.LIVE,
    tab: DiagnosticsTab = DiagnosticsTab.DEFAULT,
    savedPredictor: SavedPredictorDiagnostics = SavedPredictorDiagnostics(),
    appOperationRefreshing: Boolean = false,
    monitoringStopped: Boolean = monitorActions["monitor_start"]?.isVisible == true,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val locale = LocalConfiguration.current.locales[0]
    val preferences =
        remember(context) { context.getSharedPreferences(SettingsContract.SETTINGS_FILE, 0) }
    var displayRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in setOf(
                    null,
                    ChargeSettings.KEY,
                    SettingsContract.KEY_TEMPERATURE_UNIT,
                    SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER,
                )
            ) {
                displayRevision++
            }
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val assessment = remember(displayRevision) { ChargeSettings.read(preferences) }
    val defaultTemperatureUnit = stringResource(R.string.default_temperature_unit)
    val display = remember(displayRevision, locale, defaultTemperatureUnit) {
        DiagnosticsFormat(
            preferences.getString(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER, "1")
                ?.toIntOrNull() ?: 1,
            preferences.temperatureUnit(defaultTemperatureUnit).convertToFahrenheit,
            locale,
        )
    }
    val snapshots = remember(state.basic, state.appRaw, state.adb, state.advanced) {
        listOfNotNull(state.basic, state.appRaw, state.advanced, state.adb)
    }
    val hasOemComponents = remember(snapshots) { hasOemComponentReadings(snapshots) }
    val hasPowerProfile = state.powerProfile?.components?.isNotEmpty() == true
    val liveComponents = state.componentMonitor.channels.isNotEmpty()
    val componentsVisible =
        liveComponents || hasOemComponents || hasPowerProfile ||
            (state.powerProfile == null && state.powerProfileResourcePresent) ||
            (tab == DiagnosticsTab.COMPONENTS && state.componentDiscoveryPending)
    val visibleTabs = remember(componentsVisible) {
        DiagnosticsTab.entries.filter { it != DiagnosticsTab.COMPONENTS || componentsVisible }
    }
    val visibleTab = tab.takeIf { it in visibleTabs } ?: DiagnosticsTab.DEFAULT
    LaunchedEffect(tab, visibleTab) {
        if (tab != visibleTab) onTab(visibleTab)
    }
    val projections = remember {
        DiagnosticsTab.entries.associateWith { mutableStateOf<List<DiagnosticGroup>?>(null) }
    }
    val projectionCache = remember { DiagnosticsProjectionCache() }
    val rawTab = visibleTab == DiagnosticsTab.RAW
    val rawMonitor = state.componentMonitor.takeIf { rawTab }
    LaunchedEffect(snapshots, display, visibleTab, state.powerProfile, rawMonitor) {
        if (visibleTab != DiagnosticsTab.OVERVIEW) {
            projections.getValue(visibleTab).value = withContext(Dispatchers.Default) {
                projectionCache.groups(
                    snapshots,
                    display,
                    visibleTab,
                    state.powerProfile,
                    componentMonitor = rawMonitor,
                )
            }
        }
    }
    val needsPredictor = visibleTab.needsPredictor
    val overview = visibleTab == DiagnosticsTab.OVERVIEW
    val componentsTab = visibleTab == DiagnosticsTab.COMPONENTS
    val projectedGroups = projections.getValue(visibleTab).value
    val liveGroups = remember(state.componentMonitor, locale, resources, componentsTab) {
        if (componentsTab) componentMonitorGroups(
            state.componentMonitor,
            locale,
            resources::getString,
        )
        else emptyList()
    }
    val livePredictor = monitorAvailability == MonitoringAvailability.LIVE && !monitoringStopped
    val storedPredictor = if (livePredictor) monitor?.predictorData else savedPredictor.data
    val recentPredictorState = if (monitoringStopped) null else monitor?.recentPredictorData
    val predictorTime = monitor?.observedAtMillis ?: 0
    val storedPredictorTime = if (livePredictor) predictorTime else savedPredictor.checkedAtMillis
    var predictorReady by remember { mutableStateOf(false) }
    val predictorProjection by produceState<PredictorDiagnosticsProjection?>(
        null,
        needsPredictor,
        storedPredictor,
        recentPredictorState,
        predictorTime,
        storedPredictorTime,
        locale,
        savedPredictor.loading,
    ) {
        if (needsPredictor) {
            value = withContext(Dispatchers.Default) {
                preparePredictorDiagnostics(
                    storedPredictor,
                    recentPredictorState,
                    predictorTime,
                    locale,
                    resources::getString,
                    storedPredictorTime,
                )
            }
            if (!savedPredictor.loading) predictorReady = true
        }
    }
    val predictor = predictorProjection?.stored
    val recentPredictor = predictorProjection?.recent
    val raw = remember(rawTab, projectedGroups, predictorProjection?.raw) {
        if (rawTab) projectedGroups.orEmpty() + listOfNotNull(predictorProjection?.raw)
        else emptyList()
    }
    var query by rememberSaveable { mutableStateOf("") }
    val dialogsAllowed = applicationDialogsAllowed()
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedRow by rememberSaveable(stateSaver = DiagnosticRowSaver) {
        mutableStateOf(null)
    }
    LaunchedEffect(dialog) {
        if (dialog != null && dialog != "reading" && dialog != "report") dialog = null
    }
    fun selectRow(row: DiagnosticRow) {
        selectedRow = row
        dialog = "reading"
    }

    fun dismissReading() {
        dialog = null
        selectedRow = null
    }

    val scrollStates =
        DiagnosticsTab.entries.sortedBy { it.savedId }.associateWith { rememberLazyListState() }
    var previousTabId by rememberSaveable { mutableIntStateOf(visibleTab.savedId) }
    LaunchedEffect(visibleTab) {
        if (rawTab && previousTabId != visibleTab.savedId) {
            scrollStates.getValue(DiagnosticsTab.RAW).requestScrollToItem(0)
        }
        previousTabId = visibleTab.savedId
    }
    val filteredRaw = remember(raw, query) { filterRawGroups(raw, query) }
    val groups = when (visibleTab) {
        DiagnosticsTab.RAW -> filteredRaw
        DiagnosticsTab.COMPONENTS -> liveGroups + projectedGroups.orEmpty()
        else -> projectedGroups.orEmpty()
    }
    val selectedIndex = visibleTabs.indexOf(visibleTab)
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painterResource(R.drawable.ui_shield),
                null,
                Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            val sources =
                (if (overview) listOfNotNull(state.basic) else snapshots).filter { it.hasStats() }
            Text(
                stringResource(
                    R.string.current_detail_source,
                    diagnosticSourceName(
                        sources.joinToString(
                            " · ",
                            transform = ::diagnosticAccessName,
                        ),
                    ).ifEmpty { "Android" },
                ) + " · " + (
                    sources.maxOfOrNull { it.capturedAtMillis }
                        ?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it)) } ?: "—"
                    ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        BoxWithConstraints {
            val tabs: @Composable () -> Unit = {
                visibleTabs.forEach { destination ->
                    Tab(
                        selected = visibleTab == destination,
                        onClick = { onTab(destination) },
                        text = {
                            Text(
                                stringResource(destination.label),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                fontWeight = if (visibleTab == destination) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        },
                    )
                }
            }
            if (maxWidth < (120 * visibleTabs.size).dp * LocalDensity.current.fontScale) {
                SecondaryScrollableTabRow(
                    selectedTabIndex = selectedIndex,
                    edgePadding = 12.dp,
                    containerColor = MaterialTheme.colorScheme.background,
                    tabs = tabs,
                )
            } else SecondaryTabRow(
                selectedTabIndex = selectedIndex,
                containerColor = MaterialTheme.colorScheme.background,
                indicator = {
                    TabRowDefaults.PrimaryIndicator(
                        Modifier.tabIndicatorOffset(
                            selectedIndex,
                            matchContentSize = false,
                        ),
                        width = 46.dp,
                    )
                },
                tabs = tabs,
            )
        }
        if (rawTab) Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.diag_search_key)) },
                leadingIcon = { Icon(painterResource(R.drawable.ui_search), null) },
                trailingIcon = {
                    if (query.isNotEmpty()) TooltipIconButton(
                        label = stringResource(
                            R.string.search_clear,
                        ),
                        onClick = {
                            query = ""
                        },
                    ) {
                        Icon(
                            painterResource(R.drawable.ui_close),
                            stringResource(R.string.search_clear),
                        )
                    }
                },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            TooltipIconButton(
                label = stringResource(R.string.diag_action_refresh),
                onClick = onRefresh,
                enabled = !state.loading && !state.rawLoading && !appOperationRefreshing && !savedPredictor.loading,
            ) {
                Icon(
                    painterResource(R.drawable.ui_refresh),
                    stringResource(R.string.diag_action_refresh),
                )
            }
        }
        if (state.loading || state.rawLoading || appOperationRefreshing ||
            savedPredictor.loading
        ) LinearProgressIndicator(
            Modifier.fillMaxWidth(),
        )
        // Wait for real rows so a restored scroll position is not clamped to an empty projection.
        if (overview || (projectedGroups != null && (!rawTab || predictorReady))) LazyColumn(
            Modifier.weight(1f),
            state = scrollStates.getValue(visibleTab),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(if (rawTab) 0.dp else 16.dp),
        ) {
            if (rawTab) item(key = "raw:start", contentType = "rawStart") {
                Spacer(Modifier.height(1.dp))
            }
            if (componentsTab) item(key = "components:public") {
                ComponentMonitorHeader(state.componentMonitor)
            }
            if (overview && !componentsVisible) item(key = "monitor:discovery") {
                Text(
                    stringResource(R.string.diag_component_energy) + " · " +
                        stringResource(state.componentMonitor.discovery.status.label),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (overview) {
                item(key = "operation") {
                    DiagnosticCard(stringResource(R.string.diag_monitor_operation)) {
                        MonitorOperationValues(monitorActions)
                    }
                }
                item(key = "predictor:recent") {
                    PredictorDiagnosticCard(
                        R.string.diag_predictor_recent_title,
                        recentPredictor,
                        when {
                            monitoringStopped -> R.string.current_monitor_disabled
                            monitor == null -> R.string.current_waiting
                            else -> R.string.diag_predictor_no_recent
                        },
                        if (monitoringStopped) 0 else predictorTime,
                        monitorAvailability != MonitoringAvailability.LIVE,
                        onSelect = ::selectRow,
                        loading = appOperationRefreshing && !monitoringStopped,
                    )
                }
                item(key = "predictor:stored") {
                    PredictorDiagnosticCard(
                        R.string.diag_predictor_stored_title,
                        predictor,
                        if (savedPredictor.failed) R.string.diag_predictor_read_failed
                        else R.string.diag_value_not_available,
                        storedPredictorTime,
                        !livePredictor && savedPredictor.failed,
                        onSelect = ::selectRow,
                        loading = !livePredictor && savedPredictor.loading,
                        error = if (!livePredictor && savedPredictor.failed) R.string.diag_predictor_read_failed else 0,
                    )
                }
            }
            if (visibleTab in setOf(
                    DiagnosticsTab.BATTERY,
                    DiagnosticsTab.CHARGING,
                ) && state.status != 0 && state.status != R.string.currently_disabled
            ) item {
                Text(
                    stringResource(state.status),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.advanced != null && !overview && (!componentsTab || hasOemComponents)) item {
                Text(
                    diagnosticSourceName(diagnosticAccessName(state.advanced)) + if (rawTab) {
                        " · UID: ${state.advanced.remoteUid}" +
                            if (state.advanced.shizukuVersion >=
                                0
                            ) " · Shizuku: ${state.advanced.shizukuVersion}" else ""
                    } else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(
                        R.string.diag_last_checked,
                        diagnosticTime(state.advanced.capturedAtMillis),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.stale) Text(
                    stringResource(R.string.diag_privileged_stale),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (!overview && !componentsTab && state.rawStatus != 0 && (rawTab || state.appRaw != null)) item {
                Text(
                    stringResource(state.rawStatus),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (rawTab && groups.isEmpty() && !state.rawLoading) item {
                Text(
                    stringResource(R.string.diag_no_keys),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            groups.forEachIndexed { index, group ->
                if (componentsTab && index == liveGroups.size && hasPowerProfile) item(key = "components:profile") {
                    Text(
                        stringResource(R.string.diag_profile_title),
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                if (rawTab) {
                    val groupKey = group.title.toString()
                    item(key = "raw:$groupKey:header", contentType = "rawHeader") {
                        if (index > 0) Spacer(Modifier.height(16.dp))
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                                .background(MaterialTheme.colorScheme.surface)
                                .groupedCardBorder(
                                    first = true,
                                    last = false,
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    cornerRadius = 24.dp,
                                )
                                .padding(16.dp),
                        ) {
                            Text(
                                stringResource(rawDiagnosticGroupTitle(group)),
                                modifier = Modifier.semantics { heading() },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                diagnosticGroupSources(group),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(
                        group.rows.size,
                        key = { "raw:$groupKey:${group.rows[it].rawKey}" },
                        contentType = { "rawValue" },
                    ) { rowIndex ->
                        val row = group.rows[rowIndex]
                        val last = rowIndex == group.rows.lastIndex
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(
                                    RoundedCornerShape(
                                        bottomStart = if (last) 24.dp else 0.dp,
                                        bottomEnd = if (last) 24.dp else 0.dp,
                                    ),
                                )
                                .background(MaterialTheme.colorScheme.surface)
                                .groupedCardBorder(
                                    false,
                                    last,
                                    MaterialTheme.colorScheme.outlineVariant,
                                    24.dp,
                                ),
                        ) {
                            DiagnosticValue(
                                row.rawKey,
                                row.rawValue.orEmpty(),
                                onClick = { selectRow(row) },
                                raw = true,
                            )
                            if (!last) HorizontalDivider(
                                Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )
                        }
                    }
                } else item(key = "${visibleTab.savedId}:$index:${group.title}") {
                    DiagnosticCard(stringResource(group.title)) {
                        if (group.title == R.string.diag_section_capacity && inconsistentCapacities(
                                group,
                            )
                        ) Text(
                            stringResource(R.string.diag_capacity_inconsistent),
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (group.rows.isEmpty()) Text(
                            stringResource(R.string.diag_status_no_stats),
                            Modifier.padding(16.dp),
                        )
                        group.rows.forEachIndexed { rowIndex, row ->
                            DiagnosticValue(
                                diagnosticRowTitle(row, resources::getString),
                                formattedDiagnosticValue(row, resources::getString, locale)
                                    ?: stringResource(R.string.diag_value_not_available),
                                onClick = { selectRow(row) },
                            )
                            if (componentsTab && row.retained) Text(
                                stringResource(R.string.diag_reading_retained),
                                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (rowIndex <
                                group.rows.lastIndex
                            ) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        val readings = group.rows.filter { it.value != null || it.valueLabel != 0 }
                        val sources =
                            diagnosticSourceName(readings.joinToString(" · ") { it.accessMethod })
                        if (readings.isNotEmpty()) Column(
                            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        ) {
                            Text(
                                stringResource(R.string.current_detail_source, sources),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            latestDiagnosticReading(readings)?.observedAtMillis?.takeIf { it > 0 }
                                ?.let {
                                    Text(
                                        stringResource(
                                            R.string.current_detail_time,
                                            diagnosticTime(it),
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                        }
                    }
                }
            }
            if (visibleTab == DiagnosticsTab.BATTERY) item {
                DiagnosticCard(stringResource(R.string.charge_assessment)) {
                    Column(
                        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(ChargeSettings.assessmentLabel(assessment)))
                        Text(
                            assessment.source ?: stringResource(R.string.diag_value_not_available),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        assessment.evidence?.let {
                            Text(chargeEvidence(resources, it), style = MaterialTheme.typography.bodyMedium)
                            val up = stringResource(R.string.status_charging)
                            val down = stringResource(R.string.status_discharging)
                            Text(
                                "$up ${assessment.charging}/2 · $down ${assessment.discharging}/2",
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }
            if (visibleTab == DiagnosticsTab.CHARGING) item {
                val chargingPrediction =
                    monitor?.configuredPrediction?.takeIf { monitor.plugged != 0 && it.targetPercent in 1..100 }
                if (chargingPrediction != null) {
                    DiagnosticCard(
                        stringResource(
                            R.string.current_prediction_target,
                            chargingPrediction.targetPercent,
                        ),
                    ) {
                        Text(
                            stringResource(R.string.current_detail_source, monitor.source),
                            Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            stringResource(R.string.current_prediction_explanation),
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }
                OutlinedButton(onClick = onChargingTools, modifier = Modifier.fillMaxWidth()) {
                    ActionLabel(
                        stringResource(R.string.charging_diagnostics_title),
                        settingIcon("charging_diagnostics_capture"),
                    )
                }
            }
            if (rawTab) item { Spacer(Modifier.height(16.dp)) }
            item {
                Text(
                    stringResource(R.string.diag_additional_sources),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                DiagnosticCard {
                    DiagnosticsLink(
                        stringResource(R.string.pref_cat_privileged_access),
                        stringResource(state.privilegedAccessStatus),
                        R.drawable.ui_shield,
                        onPrivilegedAccessSettings,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    DiagnosticsLink(
                        stringResource(R.string.diag_monitor_operation),
                        stringResource(R.string.diagnostics_summary),
                        settingIcon("background_monitoring"),
                        onMonitor,
                    )
                }
            }
            item {
                if (rawTab) Spacer(Modifier.height(16.dp))
                if (!rawTab) OutlinedButton(
                    onClick = onRefresh,
                    enabled = !state.loading && !state.rawLoading && !appOperationRefreshing && !savedPredictor.loading,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ActionLabel(
                        stringResource(R.string.diag_action_refresh),
                        R.drawable.ui_refresh,
                    )
                }
                TextButton(onClick = { dialog = "report" }, modifier = Modifier.fillMaxWidth()) {
                    ActionLabel(
                        stringResource(R.string.diagnostics_export),
                        settingIcon("diagnostics_export"),
                    )
                }
            }
        }
    }
    if (dialogsAllowed && dialog == "reading") selectedRow?.let { row ->
        val isRaw = row.isRaw
        val title = diagnosticRowTitle(row, resources::getString)
        val reading =
            if (isRaw) row.rawValue else formattedDiagnosticValue(row, resources::getString, locale)
        val missing = reading == null
        val value = reading ?: stringResource(R.string.diag_value_not_available)
        val explanation = when (row.label) {
            R.string.diag_charging_source, R.string.diag_fast_charging,
            R.string.diag_android_max_charging_current, R.string.diag_android_max_charging_voltage,
            -> R.string.diag_charger_limits_help

            else -> missingDiagnosticExplanation(row, reading)
        }
        val source = if (row.accessMethod.isBlank()) row.source
        else "${row.source} (${diagnosticSourceName(row.accessMethod)})"
        AlertDialog(onDismissRequest = ::dismissReading, title = { Text(title) }, text = {
            SelectionContainer {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        value,
                        fontFamily = if (isRaw) FontFamily.Monospace else FontFamily.Default,
                    )
                    if ((missing && !isRaw) || row.checkUnsupported) {
                        Text(stringResource(R.string.diag_missing_reading))
                    }
                    if (explanation != 0) Text(stringResource(explanation))
                    if (row.validationMessage != 0) Text(stringResource(row.validationMessage))
                    if (row.unconfirmedKey) Text(stringResource(R.string.diag_profile_unconfirmed))
                    row.intervalMillis?.let { time ->
                        val interval =
                            NumberFormat.getIntegerInstance(locale).format(time) + "\u00A0ms"
                        Text(stringResource(R.string.diag_component_interval, interval))
                    }
                    if (row.source.isNotEmpty()) Text(
                        stringResource(
                            R.string.current_detail_source,
                            source,
                        ),
                    )
                    row.oem?.let { details ->
                        Text(
                            listOfNotNull(
                                details.provider,
                                details.schema,
                                details.scope,
                                details.kind,
                                details.status,
                                details.uid?.let { "UID $it" },
                            ).joinToString(" · "),
                        )
                        if (!isRaw && row.rawValue != null) {
                            Text(stringResource(R.string.diag_raw_values))
                            Text(row.rawValue, fontFamily = FontFamily.Monospace)
                        }
                        details.normalizedValue?.let { normalized ->
                            val unit = row.unit.takeUnless { isRaw || it.isBlank() }
                            Text(
                                listOfNotNull(normalized, unit).joinToString(" "),
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        details.sourceTimestampMillis?.let { time ->
                            val clockTime = if (details.sourceClock == "wall") {
                                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                                    .format(Date(time))
                            } else "$time ms (${details.sourceClock})"
                            Text(stringResource(R.string.diag_source_timestamp, clockTime))
                        }
                        val counterTiming = listOfNotNull(
                            details.durationMillis?.let { "duration_ms=$it" },
                            details.counterEpochMillis?.let { "epoch_ms=$it" },
                        )
                        if (counterTiming.isNotEmpty()) Text(counterTiming.joinToString(" · "))
                        details.note?.let { Text(it) }
                    }
                    if (row.retained && !missing) Text(stringResource(R.string.diag_reading_retained))
                    if (row.checkFailed) Text(stringResource(R.string.diag_check_failed))
                    if (!missing && row.observedAtMillis > 0) Text(
                        stringResource(
                            R.string.current_detail_time,
                            diagnosticTime(row.observedAtMillis),
                        ),
                    )
                    if (row.checkedAtMillis > 0) Text(
                        stringResource(
                            R.string.diag_last_checked,
                            diagnosticTime(row.checkedAtMillis),
                        ),
                    )
                }
            }
        }, confirmButton = {
            TextButton(onClick = {
                copyDiagnostic(
                    context,
                    title,
                    if (isRaw) "${row.rawKey}=$value" else "$title: $value",
                    R.string.diag_value_copied,
                )
            }) {
                Text(
                    stringResource(R.string.charging_diagnostics_copy),
                )
            }
        }, dismissButton = {
            TextButton(onClick = {
                dismissReading()
            }) { Text(stringResource(R.string.cancel)) }
        })
    }
    if (dialogsAllowed && dialog == "report") {
        val createReport = remember {
            val captureTime = System.currentTimeMillis()
            val captureElapsed = android.os.SystemClock.elapsedRealtime()
            val reportCache = DiagnosticsProjectionCache()
            val render: (Boolean) -> String = { includeRaw ->
                val reportPredictor = preparePredictorDiagnostics(
                    storedPredictor,
                    recentPredictorState,
                    predictorTime,
                    locale,
                    resources::getString,
                    storedPredictorTime,
                )
                val readings = reportCache.groups(
                    snapshots,
                    display,
                    DiagnosticsTab.BATTERY,
                    state.powerProfile,
                ) + reportCache.groups(snapshots, display, DiagnosticsTab.CHARGING)
                val components = diagnosticReport(
                    componentMonitorGroups(
                        state.componentMonitor,
                        locale,
                        resources::getString,
                    ) + reportCache.groups(
                        snapshots,
                        display,
                        DiagnosticsTab.COMPONENTS,
                        state.powerProfile,
                    ),
                    resources::getString,
                    includeRaw,
                    locale,
                )
                val reportRaw = if (includeRaw) {
                    reportCache.groups(
                        snapshots,
                        display,
                        DiagnosticsTab.RAW,
                        state.powerProfile,
                        includeRawOem = false,
                        componentMonitor = state.componentMonitor,
                    ) + listOfNotNull(reportPredictor.raw)
                } else emptyList()
                buildString {
                    append(
                        diagnosticReportHeader(
                            context,
                            resources.getString(R.string.nav_diagnostics),
                            captureTime,
                        ),
                    )
                    snapshots.filter { it.capturedAtMillis > 0 }.forEach { snapshot ->
                        val access = diagnosticSourceName(diagnosticAccessName(snapshot))
                        appendLine("Collected ($access): ${Instant.ofEpochMilli(snapshot.capturedAtMillis)}")
                    }
                    if (state.status != 0) appendLine(resources.getString(state.status))
                    if (state.rawStatus != 0) appendLine(resources.getString(state.rawStatus))
                    if (state.stale) appendLine(resources.getString(R.string.diag_privileged_stale))
                    if (reportPredictor.combined != null && monitorAvailability != MonitoringAvailability.LIVE) {
                        appendLine(resources.getString(R.string.current_stale))
                    }
                    if (!includeRaw) appendLine(
                        state.componentMonitor.monitorReport(captureElapsed),
                    )
                    append(diagnosticReport(readings, resources::getString, includeRaw, locale))
                    appendLine(resources.getString(R.string.charge_assessment))
                    appendLine(resources.getString(ChargeSettings.assessmentLabel(assessment)))
                    if (includeRaw) assessment.source?.let { appendLine(it) }
                    if (components.isNotBlank()) {
                        appendLine(resources.getString(R.string.history_components))
                        append(components)
                    }
                    append(
                        diagnosticReport(
                            listOfNotNull(reportPredictor.combined) + reportRaw,
                            resources::getString,
                            includeRaw,
                            locale,
                        ),
                    )
                    appendOemDiagnostics(snapshots, includeRaw, includeInterpreted = false)
                }
            }
            render
        }
        DiagnosticReportDialog(createReport, onDismiss = { dialog = null })
    }
}

@Composable
private fun ComponentMonitorHeader(state: ComponentMonitorState) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.diag_component_energy),
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            stringResource(state.discovery.status.label),
            style = MaterialTheme.typography.bodySmall,
            color = if (state.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.failed) {
            state.readings.values.maxOfOrNull { it.sourceTimeMillis }?.let { lastRead ->
                Text(
                    stringResource(R.string.current_detail_time, diagnosticTime(lastRead)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PredictorDiagnosticCard(
    @StringRes title: Int,
    group: DiagnosticGroup?,
    @StringRes emptyLabel: Int,
    checkedAtMillis: Long,
    stale: Boolean,
    onSelect: (DiagnosticRow) -> Unit,
    loading: Boolean = false,
    @StringRes error: Int = 0,
) {
    val resources = LocalResources.current
    DiagnosticCard(stringResource(title)) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error != 0 && group != null) Text(
            stringResource(error),
            Modifier.padding(16.dp),
            color = MaterialTheme.colorScheme.error,
        )
        if (stale && group != null) Text(
            stringResource(R.string.current_stale),
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (group == null) Text(
            stringResource(if (loading) R.string.diagnostics_checking else emptyLabel),
            Modifier.padding(16.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        ) else group.rows.forEachIndexed { index, row ->
            DiagnosticValue(
                stringResource(row.label),
                formattedDiagnosticValue(row, resources::getString).orEmpty(),
                onClick = { onSelect(row) },
            )
            if (index < group.rows.lastIndex) HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
            )
        }
        if (checkedAtMillis > 0) Text(
            stringResource(R.string.diag_last_checked, diagnosticTime(checkedAtMillis)),
            Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun DiagnosticCard(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        if (title != null) Text(
            title,
            Modifier
                .padding(16.dp)
                .semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        content()
    }
}

@Composable
private fun DiagnosticsLink(title: String, summary: String, icon: Int, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 80.dp)
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            painterResource(icon),
            null,
            Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            painterResource(R.drawable.ui_back),
            null,
            Modifier
                .size(18.dp)
                .rotate(180f),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun DiagnosticValue(label: String, value: String, onClick: (() -> Unit)? = null, raw: Boolean = false) {
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(16.dp),
    ) {
        val rawValueMaxWidth = maxWidth * .45f
        if (maxWidth < 280.dp * LocalDensity.current.fontScale) Column {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = if (raw) 3 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
        } else Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Text(
                label,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                value,
                if (raw) Modifier.widthIn(max = rawValueMaxWidth) else Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = if (raw) 3 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
            )
        }
    }
}

internal fun missingDiagnosticExplanation(row: DiagnosticRow, value: String?): Int {
    if (row.label == 0 || value != null) return 0
    return when (row.rawKey) {
        "current_average" -> R.string.diag_missing_average
        "estimated_health" -> R.string.diag_missing_estimated_health
        "charge_time_remaining" -> R.string.diag_missing_charge_time
        "battery_power" -> R.string.battery_power_explanation
        else -> 0
    }
}

internal fun diagnosticTime(time: Long): String =
    if (time <= 0) "—" else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        .format(Date(time))

// This SDK exposes primaryClip as read-only to the Kotlin compiler.
@Suppress("UsePropertyAccessSyntax")
internal fun copyDiagnostic(context: Context, title: String, text: String, @StringRes successMessage: Int) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
        ClipData.newPlainText(title, text),
    )
    context.showToast(successMessage)
}

@Composable
internal fun DiagnosticReportDialog(
    create: (Boolean) -> String,
    optionLabel: Int = R.string.diag_include_raw,
    @StringRes titleResource: Int = R.string.diagnostics_export,
    onDismiss: () -> Unit,
) {
    DiagnosticReportDialog(
        primaryOptionLabel = optionLabel,
        titleResource = titleResource,
        create = { include, _ -> create(include) },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun DiagnosticReportDialog(
    @StringRes primaryOptionLabel: Int,
    @StringRes secondaryOptionLabel: Int? = null,
    @StringRes titleResource: Int = R.string.diagnostics_export,
    create: (Boolean, Boolean) -> String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    var include by rememberSaveable { mutableStateOf(false) }
    var includeSecondary by rememberSaveable { mutableStateOf(false) }
    val currentCreate by rememberUpdatedState(create)
    val requestedInclude = include
    val requestedSecondary = includeSecondary
    val previewState =
        remember(requestedInclude, requestedSecondary) { mutableStateOf<Result<String>?>(null) }
    val currentPreviewState by rememberUpdatedState(previewState)
    LaunchedEffect(previewState) {
        previewState.value = withContext(Dispatchers.IO) {
            runCatching { currentCreate(requestedInclude, requestedSecondary) }
        }
    }
    val report = previewState.value?.getOrNull()
    val reportFailed = previewState.value?.isFailure == true
    fun readyReport(): String? {
        if (include != requestedInclude || includeSecondary != requestedSecondary ||
            currentPreviewState !== previewState
        ) return null
        return previewState.value?.getOrNull()
    }
    // Keep large report text out of the Activity saved-state Bundle.
    val pendingFile = context.cacheDir.resolve("diagnostics-report-pending.txt")
    val scope = rememberCoroutineScope()
    val save =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri != null) scope.launch {
                val success = withContext(Dispatchers.IO) {
                    runCatching {
                        requireNotNull(context.contentResolver.openOutputStream(uri)).use { output ->
                            pendingFile.inputStream().use { it.copyTo(output) }
                        }
                    }.isSuccess
                }
                context.showToast(if (success) R.string.diagnostics_exported else R.string.diagnostics_export_failed)
            }
        }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.padding(horizontal = 24.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(stringResource(titleResource)) },
        text = {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val minimumPreviewHeight = 32.dp + with(LocalDensity.current) {
                    MaterialTheme.typography.bodySmall.lineHeight.toDp() * 2
                }
                val previewHeight =
                    (maxHeight * 0.6f).coerceAtLeast(minimumPreviewHeight).coerceAtMost(300.dp)
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingRow(
                        stringResource(primaryOptionLabel),
                        stringResource(
                            if (secondaryOptionLabel == null) R.string.diag_report_privacy
                            else R.string.diagnostics_debug_logs_help,
                        ),
                        { include = !include },
                        checked = include,
                    )
                    if (secondaryOptionLabel != null) {
                        SettingRow(
                            stringResource(secondaryOptionLabel),
                            stringResource(R.string.diag_report_privacy),
                            { includeSecondary = !includeSecondary },
                            checked = includeSecondary,
                        )
                    }
                    OutlinedCard(
                        Modifier
                            .fillMaxWidth()
                            .height(previewHeight),
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        SelectionContainer(
                            Modifier
                                .fillMaxSize()
                                .padding(16.dp),
                        ) {
                            Text(
                                report
                                    ?: stringResource(
                                        if (reportFailed) R.string.diagnostics_export_failed
                                        else R.string.diagnostics_checking,
                                    ),
                                Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState()),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(enabled = report != null, onClick = {
                    val preview = readyReport() ?: return@TextButton
                    copyDiagnostic(
                        context,
                        resources.getString(R.string.nav_diagnostics),
                        preview,
                        R.string.charging_diagnostics_copied,
                    )
                }) { Text(stringResource(R.string.charging_diagnostics_copy)) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                TextButton(enabled = report != null, onClick = {
                    val preview = readyReport() ?: return@TextButton
                    scope.launch {
                        var stagedFile: File? = null
                        try {
                            val success = withContext(Dispatchers.IO) {
                                runCatching {
                                    val file = File.createTempFile(
                                        "diagnostics-report-",
                                        ".txt",
                                        context.cacheDir,
                                    )
                                    stagedFile = file
                                    file.writeText(preview)
                                }.isSuccess
                            }
                            if (readyReport() == null) return@launch
                            if (success && stagedFile?.renameTo(pendingFile) == true) {
                                save.launch("battery_monitor_diagnostics_${System.currentTimeMillis()}.txt")
                            } else context.showToast(R.string.diagnostics_export_failed)
                        } finally {
                            stagedFile?.delete()
                        }
                    }
                }) { Text(stringResource(R.string.charging_diagnostics_save)) }
            }
        },
    )
}
