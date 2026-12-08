/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.ui.history

import android.app.Application
import android.os.Bundle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import codes.swistak.batterymonitor.logs.DetailedHistoryBounds
import codes.swistak.batterymonitor.logs.DetailedHistoryChartModel
import codes.swistak.batterymonitor.logs.HistoryComponentSeries
import codes.swistak.batterymonitor.logs.HistoryKey
import codes.swistak.batterymonitor.logs.HistoryMetric
import codes.swistak.batterymonitor.logs.HistoryPowerMonitorChannel
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.HistoryRecord
import codes.swistak.batterymonitor.logs.HistorySelection
import codes.swistak.batterymonitor.logs.LogsRepository
import codes.swistak.batterymonitor.logs.containsSeries
import codes.swistak.batterymonitor.logs.savedHistorySelection
import codes.swistak.batterymonitor.logs.savedName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

internal enum class ChartScaleMode { AUTOMATIC, FIXED, MANUAL }
internal enum class ChartDrawingStyle { CONNECTED, POINTS }
internal enum class ChartValueScale { LINEAR, LOGARITHMIC }

internal data class FullscreenChartUiState(
    val range: HistoryRangeState,
    val rangeLabel: String,
    val metric: HistorySelection,
    val comparison: HistorySelection? = null,
    val viewport: HistoryRangeState = range,
    val scaleMode: ChartScaleMode = ChartScaleMode.AUTOMATIC,
    val selectedKey: HistoryKey? = null,
    val charts: Map<HistorySelection, DetailedHistoryChartModel> = emptyMap(),
    val boundsByMetric: Map<HistorySelection, DetailedHistoryBounds> = emptyMap(),
    val style: ChartDrawingStyle = ChartDrawingStyle.CONNECTED,
    val valueScale: ChartValueScale = ChartValueScale.LINEAR,
    val selectedRecord: HistoryRecord? = null,
    val loading: Boolean = false,
    val error: Boolean = false,
    val viewportCommand: Long = 0,
    val selectedMetric: HistorySelection? = null,
    val componentChannels: List<HistoryPowerMonitorChannel> = emptyList(),
) {
    val metrics: List<HistorySelection> get() = listOfNotNull(metric, comparison)
    val chart: DetailedHistoryChartModel? get() = charts[metric]
    val bounds: DetailedHistoryBounds? get() = boundsByMetric[metric]

    fun withMetric(next: HistorySelection): FullscreenChartUiState {
        val nextComparison = if (next == comparison) metric else comparison
        return copy(
            metric = next,
            comparison = nextComparison,
            selectedMetric = selectedMetric?.takeIf { it == next || it == nextComparison },
        )
    }

    fun withComparison(next: HistorySelection?): FullscreenChartUiState = if (next == metric) this else copy(
        comparison = next,
        selectedMetric = selectedMetric?.takeIf { it == metric || it == next },
    )

    fun withAvailableComponents(channels: List<HistoryPowerMonitorChannel>): FullscreenChartUiState {
        fun available(selection: HistorySelection) =
            selection !is HistoryComponentSeries || channels.containsSeries(selection)

        val primary = metric.takeIf(::available) ?: HistoryMetric.LEVEL
        val secondary = comparison?.takeIf { it != primary && available(it) }
        val keepSelection =
            selectedMetric?.let { it == primary || it == secondary } ?: (primary == metric)
        return copy(
            metric = primary,
            comparison = secondary,
            componentChannels = channels,
            selectedKey = selectedKey.takeIf { keepSelection },
            selectedRecord = selectedRecord.takeIf { keepSelection },
            selectedMetric = selectedMetric.takeIf { keepSelection },
        )
    }
}

internal fun boundedChartViewport(range: HistoryRangeState, viewport: HistoryRangeState): HistoryRangeState {
    val start = viewport.start.coerceIn(range.start, range.end - 1)
    return HistoryRangeState(start, viewport.end.coerceIn(start + 1, range.end))
}

internal class FullscreenChartViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = LogsRepository(application)
    private val mutable = MutableStateFlow<FullscreenChartUiState?>(null)
    val state = mutable.asStateFlow()
    private var query: Job? = null
    private var selectionQuery: Job? = null
    private var generation = 0L
    private var pixelWidth = 800
    private var boundsStale = true
    private var componentChannelRange: HistoryRangeState? = null
    private var appliedRevision: Long? = null
    private var appliedChartGapMillis: Long? = null
    private var freshness: Job? = null

    fun historyChanged() {
        freshness?.cancel()
        val requestGeneration = generation
        freshness = viewModelScope.launch {
            query?.join()
            if (requestGeneration != generation) return@launch
            val current = mutable.value ?: return@launch
            try {
                val changes = repository.historyChanges(
                    appliedRevision,
                    current.range.takeUnless {
                        current.rangeLabel == "all"
                    },
                )
                if (requestGeneration != generation) return@launch
                if (changes.affectsRange) refresh()
                else if (current.charts.isNotEmpty() && appliedChartGapMillis != repository.chartGapMillis) load(
                    debounce = false,
                )
                else {
                    appliedRevision = changes.revision
                    if (mutable.value?.error == true) mutable.value =
                        mutable.value?.copy(error = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (requestGeneration == generation) {
                    appliedRevision = null
                    boundsStale = true
                    mutable.value = mutable.value?.copy(loading = false, error = true)
                }
            }
        }
    }

    fun initialize(metric: HistorySelection, range: HistoryRangeState, label: String, saved: Bundle?) {
        if (mutable.value != null) return
        val restoredRange = saved?.validRange("start", "end") ?: range
        val restoredMetric = savedHistorySelection(saved?.getString("metric")) ?: metric
        val restoredComparison =
            savedHistorySelection(saved?.getString("comparison"))?.takeIf { it != restoredMetric }
        val restoredKey = saved?.takeIf { it.containsKey("selectedId") }?.let {
            HistoryKey(it.getLong("selectedTime"), it.getLong("selectedId"))
        }
        mutable.value = FullscreenChartUiState(
            range = restoredRange,
            rangeLabel = saved?.getString("label") ?: label,
            metric = restoredMetric,
            comparison = restoredComparison,
            viewport = boundedChartViewport(
                restoredRange,
                saved?.validRange("visibleStart", "visibleEnd") ?: restoredRange,
            ),
            scaleMode = ChartScaleMode.entries.firstOrNull { it.name == saved?.getString("scale") }
                ?: ChartScaleMode.AUTOMATIC,
            style = ChartDrawingStyle.entries.firstOrNull { it.name == saved?.getString("style") }
                ?: ChartDrawingStyle.CONNECTED,
            valueScale = ChartValueScale.entries.firstOrNull { it.name == saved?.getString("valueScale") }
                ?: ChartValueScale.LINEAR,
            selectedKey = restoredKey,
            selectedMetric = restoredKey?.let {
                val name = saved.getString("selectedMetric")
                listOfNotNull(
                    restoredMetric,
                    restoredComparison,
                ).firstOrNull { it.savedName() == name }
            },
        )
        refresh()
    }

    fun metric(metric: HistorySelection) {
        val before = mutable.value ?: return
        if (before.metric == metric) return
        if (metric is HistoryComponentSeries && !before.componentChannels.containsSeries(metric)) return
        mutable.value = before.withMetric(metric)
        load(debounce = false)
    }

    fun comparison(metric: HistorySelection?) {
        val before = mutable.value ?: return
        if (metric is HistoryComponentSeries && !before.componentChannels.containsSeries(metric)) return
        val after = before.withComparison(metric)
        if (before == after) return
        mutable.value = after
        load(debounce = false)
    }

    fun range(range: HistoryRangeState, label: String) {
        val before = mutable.value ?: return
        mutable.value = before.copy(
            range = range,
            rangeLabel = label,
            viewport = range,
            viewportCommand = before.viewportCommand + 1,
            selectedKey = null,
            selectedRecord = null,
            selectedMetric = null,
            componentChannels = emptyList(),
            charts = emptyMap(),
            boundsByMetric = emptyMap(),
        )
        refresh()
    }

    fun viewport(viewport: HistoryRangeState, width: Int) {
        updateViewport(viewport, width, command = true)
    }

    fun observeViewport(viewport: HistoryRangeState, width: Int, observedCommand: Long) {
        if (mutable.value?.viewportCommand != observedCommand) return
        updateViewport(viewport, width, command = false)
    }

    private fun updateViewport(viewport: HistoryRangeState, width: Int, command: Boolean) {
        val before = mutable.value ?: return
        val bounded = boundedChartViewport(before.range, viewport)
        val pixels = width.coerceIn(64, 4096)
        if (before.viewport == bounded && pixels == pixelWidth) return
        pixelWidth = pixels
        mutable.value = before.copy(
            viewport = bounded,
            viewportCommand = before.viewportCommand + if (command) 1 else 0,
        )
        load(debounce = true)
    }

    fun scale(mode: ChartScaleMode) {
        mutable.value = mutable.value?.copy(scaleMode = mode)
    }

    fun style(style: ChartDrawingStyle) {
        mutable.value = mutable.value?.copy(style = style)
    }

    fun valueScale(scale: ChartValueScale) {
        mutable.value = mutable.value?.copy(valueScale = scale)
    }

    fun select(key: HistoryKey?, metric: HistorySelection? = null) {
        val current = mutable.value ?: return
        if (metric != null && metric !in current.metrics) return
        mutable.value = current.copy(
            selectedKey = key,
            selectedRecord = null,
            selectedMetric = metric.takeIf { key != null },
        )
        loadSelection(key)
    }

    fun refresh() {
        boundsStale = true
        componentChannelRange = null
        load(debounce = false, forceBounds = true)
    }

    private fun load(debounce: Boolean, forceBounds: Boolean = false) {
        val before = mutable.value ?: return
        val request =
            if (forceBounds || boundsStale) before.copy(boundsByMetric = emptyMap()) else before
        query?.cancel()
        val requestGeneration = ++generation
        val width = pixelWidth
        mutable.value = before.copy(loading = true, error = false)
        query = viewModelScope.launch {
            try {
                if (debounce) delay(120.milliseconds)
                val changes = repository.historyChanges(
                    appliedRevision,
                    request.range.takeUnless {
                        request.rangeLabel == "all"
                    },
                )
                val revision = changes.revision
                var resolved =
                    if (changes.affectsRange) request.copy(boundsByMetric = emptyMap()) else request
                if (request.rangeLabel == "all") {
                    val range = repository.historyRange() ?: HistoryRangeState(0, 1)
                    if (range != request.range) {
                        resolved = request.copy(
                            range = range,
                            viewport = if (request.viewport == request.range) range
                            else boundedChartViewport(range, request.viewport),
                            charts = emptyMap(),
                            boundsByMetric = emptyMap(),
                        )
                    }
                }
                if (componentChannelRange != resolved.range || changes.affectsRange) {
                    resolved =
                        resolved.withAvailableComponents(repository.componentChannels(resolved.range))
                }
                val bounds = if (resolved.metrics.all { it in resolved.boundsByMetric }) {
                    resolved.boundsByMetric.filterKeys { it in resolved.metrics }
                } else repository.detailedBounds(resolved.range, resolved.metrics)
                ensureActive()
                if (requestGeneration == generation) {
                    boundsStale = false
                    mutable.value = mutable.value?.copy(boundsByMetric = bounds)
                }
                val gapMillis = repository.chartGapMillis
                val charts = repository.detailedCharts(
                    resolved.range,
                    resolved.metrics,
                    resolved.viewport,
                    width,
                    gapMillis,
                )
                ensureActive()
                if (requestGeneration == generation) {
                    appliedRevision = revision
                    appliedChartGapMillis = gapMillis
                    componentChannelRange = resolved.range
                    mutable.value =
                        mutable.value?.withAvailableComponents(resolved.componentChannels)?.copy(
                            range = resolved.range,
                            viewport = resolved.viewport,
                            charts = charts,
                            boundsByMetric = bounds,
                            loading = false,
                        )
                    loadSelection(mutable.value?.selectedKey)
                    historyChanged()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (requestGeneration == generation) {
                    appliedRevision = null
                    boundsStale = true
                    mutable.value = mutable.value?.copy(loading = false, error = true)
                }
            }
        }
    }

    private fun loadSelection(key: HistoryKey?) {
        selectionQuery?.cancel()
        if (key == null) return
        selectionQuery = viewModelScope.launch {
            try {
                val includeComponents =
                    mutable.value?.metrics?.any { it is HistoryComponentSeries } == true
                val record = repository.detailedSelection(key, includeComponents)
                val current = mutable.value ?: return@launch
                if (current.selectedKey == key) {
                    mutable.value = current.copy(
                        selectedKey = key.takeIf { record != null },
                        selectedRecord = record,
                        selectedMetric = current.selectedMetric.takeIf { record != null },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The chart remains usable if a selected row was deleted or cannot be read.
            }
        }
    }

    fun save(): Bundle = Bundle().apply {
        val current = mutable.value ?: return@apply
        putLong("start", current.range.start)
        putLong("end", current.range.end)
        putString("label", current.rangeLabel)
        putString("metric", current.metric.savedName())
        putString("comparison", current.comparison?.savedName())
        putLong("visibleStart", current.viewport.start)
        putLong("visibleEnd", current.viewport.end)
        putString("scale", current.scaleMode.name)
        putString("style", current.style.name)
        putString("valueScale", current.valueScale.name)
        current.selectedKey?.let {
            putLong("selectedId", it.id)
            putLong("selectedTime", it.time)
            putString("selectedMetric", current.selectedMetric?.savedName())
        }
    }

    private fun Bundle.validRange(startKey: String, endKey: String): HistoryRangeState? {
        val start = getLong(startKey, -1)
        val end = getLong(endKey, -1)
        return if (start in 0..<end) HistoryRangeState(start, end) else null
    }
}
