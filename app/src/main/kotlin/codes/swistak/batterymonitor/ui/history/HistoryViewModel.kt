/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.history

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.MalformedJsonException
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.ScreenUsage
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter
import codes.swistak.batterymonitor.devicebackup.DeviceDataBackup
import codes.swistak.batterymonitor.devicebackup.DeviceDataType
import codes.swistak.batterymonitor.devicebackup.GeneralBackupRestoreException
import codes.swistak.batterymonitor.devicebackup.LogImportMode
import codes.swistak.batterymonitor.logs.HistoryChartModel
import codes.swistak.batterymonitor.logs.HistoryComponentSeries
import codes.swistak.batterymonitor.logs.HistoryExportRequest
import codes.swistak.batterymonitor.logs.HistoryKey
import codes.swistak.batterymonitor.logs.HistoryMetric
import codes.swistak.batterymonitor.logs.HistoryPowerMonitorChannel
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.HistoryRecord
import codes.swistak.batterymonitor.logs.HistorySelection
import codes.swistak.batterymonitor.logs.LogExportFormat
import codes.swistak.batterymonitor.logs.LogExportRecoveryException
import codes.swistak.batterymonitor.logs.LogsRepository
import codes.swistak.batterymonitor.logs.containsSeries
import codes.swistak.batterymonitor.logs.exportHistory
import codes.swistak.batterymonitor.logs.historyFilterKeys
import codes.swistak.batterymonitor.logs.savedHistorySelection
import codes.swistak.batterymonitor.logs.savedName
import codes.swistak.batterymonitor.settings.SettingsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.time.ZoneId

internal data class HistoryUiState(
    val range: HistoryRangeState = HistoryRangeState.lastHours(24),
    val rangeLabel: String = "24h",
    val tab: String = "charts",
    val metric: HistorySelection = HistoryMetric.LEVEL,
    val componentChannels: List<HistoryPowerMonitorChannel> = emptyList(),
    val ascending: Boolean = false,
    val filters: Set<String> = historyFilterKeys.toSet(),
    val chart: HistoryChartModel? = null,
    val page: List<HistoryRecord> = emptyList(),
    val loading: Boolean = false,
    val busy: Boolean = false,
    val error: Boolean = false,
    val importError: String? = null,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val anchor: HistoryKey? = null,
    val backwards: Boolean = false,
    val selectedPointId: Long? = null,
    val includeAnchor: Boolean = false,
    val eventToReveal: Long? = null,
    val revision: Long = 0,
    val activity: HistoryActivityFilter? = null,
)

internal class HistoryViewModel(application: Application, private val now: () -> Long) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, System::currentTimeMillis)

    private val repository = LogsRepository(application)
    private val preferences =
        application.getSharedPreferences(SettingsContract.SP_MAIN_FILE, Context.MODE_PRIVATE)
    private val settings =
        application.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
    private val mutable =
        MutableStateFlow(HistoryUiState(range = HistoryRangeState.lastHours(24, now())))

    val state = mutable.asStateFlow()
    private var queryJob: Job? = null
    private var freshnessJob: Job? = null
    private var queryGeneration = 0L
    private var appliedRevision: Long? = null
    private var appliedChartGapMillis: Long? = null
    private var retainedSelection: HistoryKey? = null

    private var isTwoPane = false
    private var retainExactRange = false
    private var activationKeepsRange: Boolean? = null

    fun retainExactRange() {
        retainExactRange = true
    }

    fun resume() {
        activationKeepsRange = retainExactRange || activationKeepsRange == true
        retainExactRange = false
        mutable.value = mutable.value.copy(loading = true, error = false)
        checkFreshness()
    }

    fun historyChanged() = checkFreshness()

    private fun checkFreshness() {
        freshnessJob?.cancel()
        val generation = queryGeneration
        freshnessJob = viewModelScope.launch {
            queryJob?.join()
            if (generation != queryGeneration) return@launch
            val current = mutable.value
            try {
                val changes = repository.historyChanges(
                    appliedRevision,
                    current.range.takeUnless {
                        current.rangeLabel == "all"
                    },
                )
                if (generation != queryGeneration) return@launch
                // A database broadcast can replace a pending freshness check before it runs.
                val activated = activationKeepsRange != null
                val keepRange = retainExactRange || activationKeepsRange == true
                activationKeepsRange = null
                val rolling = !keepRange && current.rangeLabel in rollingHistoryRanges
                val gapChanged =
                    current.chart != null && appliedChartGapMillis != repository.chartGapMillis
                if (changes.affectsRange || gapChanged ||
                    (rolling && (activated || changes.revision != appliedRevision))
                ) {
                    refresh(keepRange = keepRange)
                } else {
                    appliedRevision = changes.revision
                    mutable.value = mutable.value.copy(
                        revision = changes.revision,
                        loading = false,
                        error = false,
                    )
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                if (generation == queryGeneration) {
                    activationKeepsRange = null
                    mutable.value = mutable.value.copy(loading = false, error = true)
                }
            }
        }
    }

    private var restored = false
    var scrollIndex = 0
        private set
    var scrollOffset = 0
        private set

    var pendingExport: HistoryExportRequest? = null
    var pendingImportUri: String? = null
    var pendingImportJson = false

    init {
        val measurementFilter = "battery_measurement"
        val legacyFilterKeys = historyFilterKeys.filterNot { it == measurementFilter }
        if (!preferences.getBoolean("log_filters_migrated_to_sp_main", false)) {
            preferences.edit {
                legacyFilterKeys.forEach { putBoolean(it, settings.getBoolean(it, true)) }
                putBoolean("log_filters_migrated_to_sp_main", true)
            }
        }
        if (!preferences.contains(measurementFilter)) {
            preferences.edit {
                putBoolean(measurementFilter, legacyFilterKeys.all { preferences.getBoolean(it, true) })
            }
        }
        mutable.value = mutable.value.copy(
            filters = historyFilterKeys.filter {
                preferences.getBoolean(
                    it,
                    true,
                )
            }.toSet(),
        )
    }

    fun restore(bundle: Bundle?) {
        if (restored) return
        restored = true
        if (bundle == null) return
        retainExactRange = bundle.getBoolean("retainExactRange")
        val start = bundle.getLong("start")
        val end = bundle.getLong("end")
        val range = if (start in 0..<end) HistoryRangeState(start, end) else mutable.value.range
        scroll(bundle.getInt("scrollIndex"), bundle.getInt("scrollOffset"))
        mutable.value = mutable.value.copy(
            range = range,
            rangeLabel = bundle.getString("label", "custom"),
            activity = bundle.readActivity(),
            tab = if (bundle.getString("tab") == "logs") "logs" else "charts",
            metric = savedHistorySelection(bundle.getString("series"))
                ?: HistoryMetric.entries.getOrElse(bundle.getInt("metric")) { HistoryMetric.LEVEL },
            ascending = bundle.getBoolean("ascending"),
            anchor = if (bundle.containsKey("anchorId")) HistoryKey(
                bundle.getLong("anchorTime"),
                bundle.getLong("anchorId"),
            ) else null,
            backwards = bundle.getBoolean("backwards"),
            selectedPointId = if (bundle.containsKey("point") && bundle.containsKey("pointTime")) {
                bundle.getLong("point")
            } else null,
            importError = bundle.getString("importError"),
            includeAnchor = bundle.getBoolean("includeAnchor"),
        )
        retainedSelection =
            mutable.value.selectedPointId?.let { HistoryKey(bundle.getLong("pointTime"), it) }
        if (bundle.containsKey("exportThrough")) pendingExport = HistoryExportRequest(
            if (bundle.getBoolean("exportHasAfter")) bundle.getLong("exportAfter") else null,
            bundle.getLong("exportThrough"),
            LogExportFormat.entries.getOrElse(bundle.getInt("exportFormat")) { LogExportFormat.CSV },
            bundle.getBoolean("exportAppend"),
            bundle.getBoolean("exportWatermark"),
        )
        pendingImportUri = bundle.getString("importUri")
        pendingImportJson = bundle.getBoolean("importJson")
    }

    fun save(): Bundle = Bundle().apply {
        val value = mutable.value
        putBoolean("retainExactRange", retainExactRange || activationKeepsRange == true)
        putLong("start", value.range.start)
        putLong("end", value.range.end)
        putString("label", value.rangeLabel)
        writeActivity(value.activity)
        putString("tab", value.tab)
        putString("series", value.metric.savedName())
        putBoolean("ascending", value.ascending)
        value.anchor?.let {
            putLong("anchorId", it.id)
            putLong("anchorTime", it.time)
        }
        putBoolean("backwards", value.backwards)
        putBoolean("includeAnchor", value.includeAnchor)
        putInt("scrollIndex", scrollIndex)
        putInt("scrollOffset", scrollOffset)
        retainedSelection?.takeIf { it.id == value.selectedPointId }?.let {
            putLong("point", it.id)
            putLong("pointTime", it.time)
        }
        pendingExport?.let {
            putBoolean("exportHasAfter", it.after != null)
            it.after?.let { after -> putLong("exportAfter", after) }
            putLong("exportThrough", it.through)
            putInt("exportFormat", it.format.ordinal)
            putBoolean("exportAppend", it.append)
            putBoolean("exportWatermark", it.advanceWatermark)
        }
        putString("importError", value.importError)
        putString("importUri", pendingImportUri)
        putBoolean("importJson", pendingImportJson)
    }

    fun refresh(
        anchor: HistoryKey? = mutable.value.anchor,
        backwards: Boolean = mutable.value.backwards,
        forceChart: Boolean = true,
        includeAnchor: Boolean = mutable.value.includeAnchor,
        keepRange: Boolean = retainExactRange || activationKeepsRange == true,
    ) {
        queryJob?.cancel()
        val generation = ++queryGeneration
        val current = mutable.value
        val retainPage =
            forceChart && anchor == null && scrollIndex > 0 && current.page.isNotEmpty()
        val requestAnchor = if (retainPage) current.page.first().key else anchor
        val requestIncludesAnchor = includeAnchor || retainPage
        val updateRange = forceChart && !keepRange
        val range = if (updateRange) {
            analysisRange(current.rangeLabel, null, now(), ZoneId.systemDefault()) ?: current.range
        } else current.range
        val selectedKey = retainedSelection?.takeIf { it.id == current.selectedPointId }
            ?: current.chart?.series?.get(current.metric)?.points?.firstOrNull {
                it.key.id == current.selectedPointId
            }?.key
        var value = current.copy(range = range)
        mutable.value = value.copy(
            loading = true,
            error = false,
            anchor = requestAnchor,
            backwards = backwards,
            includeAnchor = requestIncludesAnchor,
        )
        if (generation != queryGeneration) return
        queryJob = viewModelScope.launch {
            try {
                val revision = repository.historyChanges(null, null).revision
                if (updateRange && value.rangeLabel in analysisPresets) {
                    val time = now()
                    val anchors = withContext(Dispatchers.IO) {
                        runCatching { ScreenUsage.anchors(getApplication(), time) }.getOrNull()
                    }
                    val next = analysisRange(value.rangeLabel, anchors, time, ZoneId.systemDefault())
                    value = if (next != null) value.copy(range = next) else value.copy(rangeLabel = "custom")
                    mutable.value = mutable.value.copy(range = value.range, rangeLabel = value.rangeLabel)
                }
                if (value.rangeLabel == "all") {
                    val retainedRange = repository.historyRange() ?: HistoryRangeState(0, 1)
                    value = value.copy(
                        range = retainedRange,
                        chart = value.chart.takeIf { retainedRange == value.range },
                    )
                    mutable.value = mutable.value.copy(range = retainedRange)
                }
                val chartVisible = value.tab == "charts" || isTwoPane
                val gapMillis = repository.chartGapMillis
                val loadChart =
                    chartVisible && (forceChart || value.chart == null || appliedChartGapMillis != gapMillis)
                val channels = if (loadChart) repository.componentChannels(value.range)
                else value.componentChannels
                val requestedMetric = mutable.value.metric
                val chartMetric =
                    if (requestedMetric is HistoryComponentSeries && loadChart && !channels.containsSeries(
                            requestedMetric,
                        )
                    ) HistoryMetric.LEVEL else requestedMetric
                val revealedId =
                    value.selectedPointId.takeIf { isTwoPane && chartMetric == requestedMetric }
                val revealOutsideRange = revealedId != null && chartMetric is HistoryComponentSeries
                var records = repository.page(
                    value.range,
                    value.filters,
                    value.ascending,
                    requestAnchor,
                    backwards,
                    requestIncludesAnchor,
                    revealedId,
                    revealOutsideRange,
                )
                val resetPage = records.isEmpty() && requestAnchor != null
                if (resetPage) {
                    records = repository.page(
                        value.range,
                        value.filters,
                        value.ascending,
                        null,
                        revealedId = revealedId,
                        revealOutsideRange = revealOutsideRange,
                    )
                    scroll(0, 0)
                }
                val pageAnchor = requestAnchor.takeUnless { resetPage }
                val pageBackwards = backwards && !resetPage
                val pageIncludesAnchor = requestIncludesAnchor && !resetPage
                val page = records.take(128).let { if (pageBackwards) it.reversed() else it }
                val hasPrevious = if (pageIncludesAnchor && pageAnchor != null) {
                    repository.hasRecordsBefore(
                        value.range,
                        value.filters,
                        value.ascending,
                        pageAnchor,
                        revealedId,
                        revealOutsideRange,
                    )
                } else if (pageBackwards) records.size > 128 else pageAnchor != null
                val chart = when {
                    loadChart -> repository.chart(
                        value.range,
                        selectedKey,
                        gapThresholdMillis = gapMillis,
                        component = chartMetric as? HistoryComponentSeries,
                    )

                    forceChart -> null

                    else -> value.chart
                }
                if (generation != queryGeneration) return@launch
                val activeMetric = mutable.value.metric.let {
                    if (it == requestedMetric) chartMetric else it
                }
                val latest = retainedSelection?.takeIf { it.id == mutable.value.selectedPointId }
                    ?: selectedKey?.takeIf { it.id == mutable.value.selectedPointId }
                val selected = latest?.takeIf { key ->
                    chart?.series?.get(activeMetric)?.points?.any {
                        it.key == key && it.value != null
                    } == true
                }
                retainedSelection = if (chart == null) latest else selected
                if (forceChart || loadChart || chart == null) appliedRevision = revision
                if (loadChart) appliedChartGapMillis = gapMillis
                mutable.value = mutable.value.copy(
                    metric = activeMetric,
                    componentChannels = channels,
                    chart = chart,
                    page = page,
                    loading = false,
                    hasNext = if (pageBackwards) pageAnchor != null else records.size > 128,
                    hasPrevious = hasPrevious,
                    anchor = pageAnchor,
                    backwards = pageBackwards,
                    includeAnchor = pageIncludesAnchor,
                    revision = appliedRevision ?: revision,
                    selectedPointId = if (chart == null) mutable.value.selectedPointId else selected?.id,
                )
                historyChanged()
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                if (generation == queryGeneration) {
                    appliedRevision = null
                    mutable.value = mutable.value.copy(loading = false, error = true)
                }
            }
        }
    }

    fun openWidgetRange(hours: Int, metric: HistoryMetric) {
        if (hours !in setOf(24, 72, 168)) return
        mutable.value = mutable.value.copy(tab = "charts", metric = metric)
        range(HistoryRangeState.lastHours(hours, now()), if (hours == 168) "7d" else "${hours}h")
    }

    fun activity(filter: HistoryActivityFilter?) {
        mutable.value = mutable.value.copy(activity = filter)
    }

    fun openAnalysisRange(range: HistoryRangeState, packageName: String?, userId: Int? = null) {
        val current = mutable.value
        val filter = HistoryActivityFilter(packageName, userId)
        if (current.range == range && current.chart != null) {
            mutable.value = current.copy(tab = "charts", activity = filter)
            retainExactRange()
            return
        }
        mutable.value = current.copy(tab = "charts", metric = HistoryMetric.LEVEL, activity = filter)
        this.range(range, "custom")
    }

    fun range(range: HistoryRangeState, label: String) {
        retainExactRange = false
        activationKeepsRange = null
        scroll(0, 0)
        mutable.value = mutable.value.copy(
            range = range,
            rangeLabel = label,
            chart = null,
            componentChannels = emptyList(),
            page = emptyList(),
            selectedPointId = null,
            eventToReveal = null,
        )
        refresh(null, false, includeAnchor = false)
    }

    fun tab(tab: String) {
        if (mutable.value.tab == tab) return
        mutable.value = mutable.value.copy(tab = tab)
        if (tab == "charts" && mutable.value.chart == null) refresh(forceChart = false)
    }

    fun twoPane(active: Boolean) {
        if (isTwoPane == active) return
        isTwoPane = active
        if (!active) mutable.value = mutable.value.copy(eventToReveal = null)
        refresh(forceChart = false)
    }

    fun metric(metric: HistorySelection) {
        if (metric == mutable.value.metric) return
        if (metric is HistoryComponentSeries && !mutable.value.componentChannels.containsSeries(
                metric,
            )
        ) return
        val before = mutable.value
        val hadSelection = before.selectedPointId != null
        mutable.value =
            mutable.value.copy(metric = metric, selectedPointId = null, eventToReveal = null)
        retainedSelection = null
        val loadSeries =
            metric is HistoryComponentSeries && mutable.value.chart?.series?.get(metric) == null
        if (before.page.any { !before.range.contains(it.record.time) }) {
            refresh(null, false, forceChart = loadSeries, includeAnchor = false)
        } else if (loadSeries || (isTwoPane && hadSelection)) refresh(forceChart = loadSeries)
    }

    fun selectPoint(id: Long?) {
        val current = mutable.value
        val point =
            current.chart?.series?.get(current.metric)?.points?.firstOrNull { it.key.id == id }
        retainedSelection = point?.key
        mutable.value = current.copy(selectedPointId = id, eventToReveal = id.takeIf { isTwoPane && point != null })
        if (isTwoPane && point != null && (current.loading || current.page.none { it.id == id })) {
            scroll(0, 0)
            refresh(point.key, backwards = false, forceChart = false, includeAnchor = true)
        } else if (isTwoPane && current.page.any { it.id != id && !current.range.contains(it.record.time) }) {
            refresh(null, false, forceChart = false, includeAnchor = false)
        } else if (point != null && current.loading && current.selectedPointId != id) {
            queryJob?.cancel()
            val selectionGeneration = ++queryGeneration
            freshnessJob?.cancel()
            // Queue the replacement after state observers finish; only the latest selection restarts it.
            freshnessJob = viewModelScope.launch(Dispatchers.Main) {
                if (selectionGeneration == queryGeneration) refresh()
            }
        }
    }

    fun eventRevealed(id: Long) {
        if (mutable.value.eventToReveal == id) mutable.value =
            mutable.value.copy(eventToReveal = null)
    }

    fun scroll(index: Int, offset: Int) {
        scrollIndex = index
        scrollOffset = offset
    }

    fun reverse() {
        scroll(0, 0)
        mutable.value = mutable.value.copy(ascending = !mutable.value.ascending)
        mutable.value = mutable.value.copy(eventToReveal = null)
        refresh(null, backwards = false, forceChart = false, includeAnchor = false)
    }

    fun filters(filters: Set<String>) {
        preferences.edit { historyFilterKeys.forEach { putBoolean(it, it in filters) } }
        scroll(0, 0)
        mutable.value =
            mutable.value.copy(filters = filters, selectedPointId = null, eventToReveal = null)
        refresh(null, backwards = false, forceChart = false, includeAnchor = false)
    }

    fun next(previous: Boolean) {
        val page = mutable.value.page
        if (page.isEmpty()) return
        scroll(0, 0)
        mutable.value = mutable.value.copy(eventToReveal = null)
        refresh(
            if (previous) page.first().key else page.last().key,
            previous,
            false,
            includeAnchor = false,
        )
    }

    suspend fun duration(record: HistoryRecord) = repository.duration(record)
    suspend fun componentDetails(record: HistoryRecord) = repository.componentDetails(record)

    fun export(uri: Uri, onDone: (Boolean, String?) -> Unit) {
        val request = pendingExport ?: return
        pendingExport = null
        var formatError: String? = null
        operation({ onDone(it, formatError) }, reload = false) {
            try {
                exportHistory(getApplication(), uri, request)
            } catch (exception: IllegalArgumentException) {
                formatError = exception.message
                throw exception
            }
        }
    }

    fun delete(all: Boolean, onDone: (Boolean) -> Unit) {
        val range = mutable.value.range
        operation(onDone) { repository.delete(if (all) null else range) }
    }

    fun acknowledgeImportError() {
        mutable.value = mutable.value.copy(importError = null)
    }

    fun import(mode: LogImportMode, onSuccess: () -> Unit) {
        val uri = pendingImportUri?.let(Uri::parse) ?: return
        val json = pendingImportJson
        pendingImportUri = null
        var restoreError: String? = null
        var partialRestore = false
        operation({ success ->
            if (success) onSuccess()
            else mutable.value = mutable.value.copy(
                importError = restoreError ?: getApplication<Application>().getString(
                    R.string.history_operation_failed,
                ),
            )
            if (partialRestore) {
                mutable.value = mutable.value.copy(selectedPointId = null, eventToReveal = null)
                scroll(0, 0)
                refresh(null, false, includeAnchor = false)
            }
        }) {
            withContext(Dispatchers.IO) {
                val context = getApplication<Application>()
                try {
                    if (json) {
                        val prepared =
                            File.createTempFile("history-restore-", ".logs", context.cacheDir)
                        try {
                            val source = context.contentResolver.openInputStream(uri)
                                ?: throw IOException("Could not open backup source")
                            val backup = try {
                                source.use { DeviceDataBackup.read(it, prepared) }
                            } catch (failure: Exception) {
                                if (failure is MalformedJsonException || failure is EOFException ||
                                    failure is CharacterCodingException ||
                                    failure is IllegalStateException
                                ) restoreError =
                                    context.getString(R.string.invalid_device_data_file)
                                throw failure
                            }
                            if (backup.available.isEmpty()) {
                                restoreError = context.getString(R.string.device_data_file_empty)
                                throw IllegalArgumentException("No supported device data")
                            }
                            DeviceDataBackup.restore(
                                context,
                                backup,
                                setOf(DeviceDataType.LOGS),
                                mode,
                            )
                        } finally {
                            prepared.delete()
                        }
                    } else CsvLogImporter.withCsvReader(context, uri) { reader ->
                        CsvLogImporter.importFromReader(context, reader, mode)
                    }
                } catch (failure: LogExportRecoveryException) {
                    restoreError = failure.message
                    throw failure
                } catch (failure: GeneralBackupRestoreException) {
                    partialRestore = true
                    restoreError = context.getString(
                        R.string.settings_restore_partial,
                        context.getString(R.string.settings_restore_none),
                        context.getString(R.string.device_data_logs),
                    )
                    throw failure
                } catch (failure: org.json.JSONException) {
                    restoreError = context.getString(R.string.invalid_device_data_file)
                    throw failure
                } catch (failure: IllegalArgumentException) {
                    if (restoreError == null) restoreError = context.getString(
                        if (json) R.string.invalid_device_data_file else R.string.invalid_csv_logs_file,
                    )
                    throw failure
                }
            }
        }
    }

    private fun operation(onDone: (Boolean) -> Unit, reload: Boolean = true, block: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.value = mutable.value.copy(busy = true)
        viewModelScope.launch {
            val success = try {
                block()
                true
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                false
            }
            mutable.value = mutable.value.copy(busy = false)
            onDone(success)
            if (success && reload) {
                mutable.value = mutable.value.copy(selectedPointId = null, eventToReveal = null)
                scroll(0, 0)
                refresh(null, false, includeAnchor = false)
            }
        }
    }
}
