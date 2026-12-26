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

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Paint
import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.withClip
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.logs.DetailedHistoryChartModel
import codes.swistak.batterymonitor.logs.DetailedHistoryTimeAxis
import codes.swistak.batterymonitor.logs.HistoryComponentQuantity
import codes.swistak.batterymonitor.logs.HistoryComponentSeries
import codes.swistak.batterymonitor.logs.HistoryEvent
import codes.swistak.batterymonitor.logs.HistoryKey
import codes.swistak.batterymonitor.logs.HistoryMetric
import codes.swistak.batterymonitor.logs.HistoryPowerMonitorChannel
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.HistorySelection
import codes.swistak.batterymonitor.logs.availableFor
import codes.swistak.batterymonitor.logs.detailedHistoryCoordinateRange
import codes.swistak.batterymonitor.logs.historyChannelOrder
import codes.swistak.batterymonitor.logs.historyObservationValue
import codes.swistak.batterymonitor.logs.savedHistorySelection
import codes.swistak.batterymonitor.logs.savedName
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.temperatureUnit
import codes.swistak.batterymonitor.ui.components.ConnectedMarkerDash
import codes.swistak.batterymonitor.ui.components.DisconnectedMarkerDash
import codes.swistak.batterymonitor.ui.components.HistoryChargeWarning
import codes.swistak.batterymonitor.ui.components.HistoryChartScale
import codes.swistak.batterymonitor.ui.components.PowerMarkerGap
import codes.swistak.batterymonitor.ui.components.PowerMarkerStrokeWidth
import codes.swistak.batterymonitor.ui.components.RebootMarkerRadius
import codes.swistak.batterymonitor.ui.components.RebootMarkerSpacing
import codes.swistak.batterymonitor.ui.components.TooltipIconButton
import codes.swistak.batterymonitor.ui.components.applicationDialogsAllowed
import codes.swistak.batterymonitor.ui.components.forEachHistoryEventMarker
import codes.swistak.batterymonitor.ui.components.forEachRebootDot
import codes.swistak.batterymonitor.ui.components.historyAxisFormatter
import codes.swistak.batterymonitor.ui.components.historyUnit
import codes.swistak.batterymonitor.ui.components.historyValue
import codes.swistak.batterymonitor.ui.theme.BatterySpacing
import com.github.mikephil.charting.components.LimitLine
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.components.YAxis
import com.github.mikephil.charting.compose.LineChart
import com.github.mikephil.charting.compose.rememberChartState
import com.github.mikephil.charting.compose.rememberTypeface
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.formatter.IAxisValueFormatter
import com.github.mikephil.charting.highlight.Highlight
import com.github.mikephil.charting.jobs.MoveViewJob
import com.github.mikephil.charting.listener.BarLineChartTouchListener
import com.github.mikephil.charting.listener.ChartTouchListener
import com.github.mikephil.charting.listener.OnChartGestureListener
import com.github.mikephil.charting.listener.OnChartValueSelectedListener
import com.github.mikephil.charting.renderer.XAxisRenderer
import com.github.mikephil.charting.utils.MPPointD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import android.graphics.Canvas as NativeCanvas
import com.github.mikephil.charting.charts.LineChart as LineChartView

@Composable
internal fun FullscreenChartScreen(
    state: FullscreenChartUiState,
    onMetric: (HistorySelection) -> Unit,
    onComparison: (HistorySelection?) -> Unit,
    onRange: (HistoryRangeState, String) -> Unit,
    onViewport: (HistoryRangeState, Int) -> Unit,
    onScale: (ChartScaleMode) -> Unit,
    onStyle: (ChartDrawingStyle) -> Unit,
    onValueScale: (ChartValueScale) -> Unit,
    onSelect: (HistoryKey?, HistorySelection?) -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onViewportObserved: (HistoryRangeState, Int, Long) -> Unit,
    activity: HistoryActivityFilter? = null,
    onActivity: (HistoryActivityFilter?) -> Unit = {},
    onAnalyze: (HistoryRangeState) -> Unit = {},
) {
    val context = LocalContext.current
    val timeline = rememberHistoryActivity(state.range, activity)
    var pickingApps by rememberSaveable { mutableStateOf(false) }
    val canPickApps = timeline != null && timeline.byApp.isNotEmpty()
    if (pickingApps && timeline != null && applicationDialogsAllowed()) {
        HistoryAppPicker(timeline, onDismiss = { pickingApps = false }) {
            pickingApps = false
            onActivity(it)
        }
    }
    val locale = LocalConfiguration.current.locales[0]
    val zone = rememberHistoryTimeZone()
    val settings = remember(context) {
        context.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
    }
    var settingsVersion by remember { mutableIntStateOf(0) }
    DisposableEffect(settings) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> settingsVersion++ }
        settings.registerOnSharedPreferenceChangeListener(listener)
        onDispose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val defaultTemperature = stringResource(R.string.default_temperature_unit)
    val fahrenheit = remember(settingsVersion, defaultTemperature) {
        settings.temperatureUnit(defaultTemperature).convertToFahrenheit
    }
    val currentMultiplier = remember(settingsVersion) {
        settings.getString(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER, "1")?.toIntOrNull()
            ?.takeIf { it != 0 } ?: 1
    }
    val formatter = remember(locale, zone) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(locale).withZone(zone)
    }
    val axisFormatter = remember(locale, zone, state.viewport) {
        historyAxisFormatter(state.viewport.end - state.viewport.start, locale, zone)
    }
    val motion = remember { FullscreenChartMotion() }
    var requestedCoordinates by remember {
        mutableStateOf(
            detailedHistoryCoordinateRange(
                state.range,
                state.viewport,
            ),
        )
    }
    var displayed by remember { mutableStateOf<PreparedChartData?>(null) }
    val coordinateRange = displayed?.coordinates ?: requestedCoordinates
    LaunchedEffect(state.range, state.viewport, motion.active) {
        if (!motion.active && fullscreenCoordinatesNeedRebase(
                requestedCoordinates,
                state.range,
                state.viewport,
            )
        ) {
            requestedCoordinates = detailedHistoryCoordinateRange(state.range, state.viewport)
        }
    }
    val timeAxis = remember(coordinateRange) { DetailedHistoryTimeAxis(coordinateRange) }
    val chartState = rememberChartState()
    var chartView by remember { mutableStateOf<LineChartView?>(null) }
    var viewportReady by remember { mutableStateOf(false) }
    var appliedCoordinates by remember { mutableStateOf<HistoryRangeState?>(null) }
    var appliedViewport by remember { mutableStateOf<HistoryRangeState?>(null) }
    var viewportRevision by remember { mutableIntStateOf(0) }
    var appliedRevision by remember { mutableIntStateOf(-1) }
    var appliedCommand by remember { mutableLongStateOf(-1L) }
    var pendingViewport by remember { mutableStateOf<HistoryRangeState?>(null) }
    var appliedLineData by remember { mutableStateOf<LineData?>(null) }
    var appliedYBounds by remember {
        mutableStateOf<Map<out HistorySelection, HistoryChartScale>?>(
            null,
        )
    }
    var pendingTopY by remember { mutableStateOf<Float?>(null) }
    var chartWidth by remember { mutableIntStateOf(1) }
    var editor by rememberSaveable { mutableStateOf<String?>(null) }
    var draftMetricId by rememberSaveable { mutableStateOf(state.metric.savedName()) }
    var draftComparisonId by rememberSaveable { mutableStateOf(state.comparison?.savedName()) }
    val draftMetric = savedHistorySelection(draftMetricId) ?: state.metric
    val draftComparison = savedHistorySelection(draftComparisonId)
    var draftScale by rememberSaveable { mutableStateOf(state.scaleMode) }
    var draftStyle by rememberSaveable { mutableStateOf(state.style) }
    var draftValueScale by rememberSaveable { mutableStateOf(state.valueScale) }

    fun editChart(selection: String) {
        draftMetricId = state.metric.savedName()
        draftComparisonId = state.comparison?.savedName()
        draftScale = state.scaleMode
        draftStyle = state.style
        draftValueScale = state.valueScale
        editor = selection
    }

    var overflowMenu by remember { mutableStateOf(false) }
    var eventsMenu by remember { mutableStateOf(false) }
    val currentViewport by rememberUpdatedState(state.viewport)
    val currentCommand by rememberUpdatedState(state.viewportCommand)
    val currentRange by rememberUpdatedState(state.range)
    val reportViewport by rememberUpdatedState(onViewportObserved)
    val selectPoint by rememberUpdatedState(onSelect)
    val metrics = listOfNotNull(state.metric, state.comparison)
    val models =
        state.charts.filter { (metric, chart) -> metric in metrics && chart.range == state.range }
    val model = models[state.metric]
    val points = remember(models, metrics) {
        metrics.flatMap { metric ->
            models[metric]?.points.orEmpty().filter { it.value != null }.map { metric to it }
        }.distinctBy { (_, point) -> point.key to point.sampleTime }
            .sortedWith(compareBy({ it.second.sampleTime }, { it.second.key.id }))
    }
    val selectedIndex = remember(points, state.selectedKey, state.selectedMetric) {
        val specific = points.indexOfFirst { (metric, point) ->
            point.key == state.selectedKey && (state.selectedMetric == null || state.selectedMetric == metric)
        }
        if (specific >= 0) specific else points.indexOfFirst { it.second.key == state.selectedKey }
    }
    val previousLabel = stringResource(R.string.history_previous_point)
    val nextLabel = stringResource(R.string.history_next_point)
    val panPreviousLabel = stringResource(R.string.history_chart_pan_left)
    val panNextLabel = stringResource(R.string.history_chart_pan_right)
    val currentScaleLabel = scaleLabel(state.scaleMode)
    val compactScaleLabel = stringResource(
        when (state.scaleMode) {
            ChartScaleMode.AUTOMATIC -> R.string.history_chart_y_auto
            ChartScaleMode.FIXED -> R.string.history_chart_y_fixed
            ChartScaleMode.MANUAL -> R.string.history_chart_y_manual
        },
    )
    val title = metricLabel(state.metric, state.componentChannels)
    val descriptiveTitle = primaryMetricLabel(state.metric, state.componentChannels)
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val typeface = rememberTypeface(
        typography.labelSmall.fontFamily ?: FontFamily.Default,
        typography.labelSmall.fontWeight ?: FontWeight.Normal,
    )
    val chartTextSize = typography.labelSmall.fontSize.value * LocalDensity.current.fontScale
    val xLabelWidth = with(LocalDensity.current) { 200.dp.toPx() * fontScale }
    val logAvailable =
        fullscreenLogAvailable(metrics, state.boundsByMetric, fahrenheit, currentMultiplier, models)
    val valueScale = if (state.valueScale == ChartValueScale.LOGARITHMIC && !logAvailable) {
        ChartValueScale.LINEAR
    } else state.valueScale
    LaunchedEffect(logAvailable, state.valueScale, state.loading, state.boundsByMetric) {
        if (!logAvailable && state.valueScale == ChartValueScale.LOGARITHMIC && !state.loading &&
            metrics.all { it in state.boundsByMetric }
        ) {
            onValueScale(ChartValueScale.LINEAR)
        }
    }
    val yBounds = remember(
        models,
        state.boundsByMetric,
        state.scaleMode,
        metrics,
        fahrenheit,
        currentMultiplier,
        valueScale,
    ) {
        metrics.associateWith { metric ->
            val chart = models[metric]
            val guardValues = if (chart?.min == null) chart?.points?.mapNotNull { it.value }
                .orEmpty() else emptyList()
            fullscreenYBounds(
                metric,
                state.scaleMode,
                chart?.min ?: guardValues.minOrNull(),
                chart?.max ?: guardValues.maxOrNull(),
                state.boundsByMetric[metric]?.min,
                state.boundsByMetric[metric]?.max,
                fahrenheit,
                currentMultiplier,
                valueScale,
            )
        }
    }
    val prepared by produceState<PreparedChartData?>(
        null,
        models,
        fahrenheit,
        currentMultiplier,
        valueScale,
        state.style,
        metrics,
        chartWidth,
        requestedCoordinates,
    ) {
        value = models.takeIf { it.isNotEmpty() }?.let { charts ->
            withContext(Dispatchers.Default) {
                PreparedChartData(
                    requestedCoordinates,
                    state.range,
                    metrics,
                    state.style,
                    valueScale,
                    fahrenheit,
                    currentMultiplier,
                    charts,
                    fullscreenLineData(
                        charts,
                        state.metric,
                        state.comparison,
                        requestedCoordinates,
                        state.style,
                        valueScale,
                        fahrenheit,
                        currentMultiplier,
                        chartWidth,
                    ),
                )
            }
        }
    }
    LaunchedEffect(prepared, motion.active, models, requestedCoordinates) {
        val next = prepared ?: return@LaunchedEffect
        if (!motion.active && next !== displayed && next.coordinates == requestedCoordinates &&
            next.range == state.range &&
            next.metrics == metrics &&
            next.style == state.style &&
            next.valueScale == valueScale &&
            next.fahrenheit == fahrenheit &&
            next.currentMultiplier == currentMultiplier &&
            next.models == models &&
            (
                (appliedCommand == state.viewportCommand && appliedRevision == viewportRevision) ||
                    next.models.values.all { it.viewport == state.viewport }
                )
        ) {
            if (viewportReady) chartView?.let { chart ->
                pendingViewport = fullscreenVisibleViewport(chart, coordinateRange, state.range)
            }
            displayed = next
        }
    }
    val lineData = displayed?.data
    val displayedEvents = displayed?.models?.get(state.metric)?.events.orEmpty()
    val eventTimes = remember(displayedEvents) {
        displayedEvents.groupBy({ it.code }, { it.key.time })
    }
    LaunchedEffect(chartView, motion.active) {
        val chart = chartView ?: return@LaunchedEffect
        if (!motion.active) return@LaunchedEffect
        if (appliedCoordinates != null) viewportReady = true
        var previous: Triple<Float, Float, Float>? = null
        var stationaryFrames = 0
        while (motion.active) {
            withFrameNanos { }
            val visible =
                Triple(chart.lowestVisibleX, chart.highestVisibleX, fullscreenChartTopY(chart))
            stationaryFrames =
                if (!motion.touching && visible == previous) stationaryFrames + 1 else 0
            previous = visible
            if (stationaryFrames >= 2) {
                (chart.chartTouchListener as? BarLineChartTouchListener)?.stopDeceleration()
                motion.active = false
            }
        }
    }

    fun reading(metric: HistorySelection, key: HistoryKey): Double? {
        val record = state.selectedRecord?.takeIf { it.id == key.id && it.record.time == key.time }
        if (record != null) {
            when (metric) {
                is HistoryMetric -> return historyObservationValue(metric, record.record)

                is HistoryComponentSeries -> record.componentReadings.firstOrNull {
                    it.channel == metric.channel
                }?.let { return metric.quantity.value(it) }
            }
        }
        return models[metric]?.points?.firstOrNull { it.key == key }?.value
    }

    fun readingTime(key: HistoryKey): Long {
        val series =
            (state.selectedMetric ?: state.metric) as? HistoryComponentSeries ?: return key.time
        return state.selectedRecord?.componentReadings?.firstOrNull { it.channel == series.channel }?.sourceTimeMillis
            ?: models[series]?.points?.firstOrNull { it.key == key }?.sampleTime ?: key.time
    }

    val chartDescription = stringResource(
        R.string.history_chart_description_fullscreen,
        descriptiveTitle,
        formatter.format(Instant.ofEpochMilli(state.viewport.start)),
        formatter.format(Instant.ofEpochMilli(state.viewport.end - 1)),
    )

    fun stopNativeMotion() {
        (chartView?.chartTouchListener as? BarLineChartTouchListener)?.stopDeceleration()
        motion.touching = false
        motion.active = false
        motion.revision++
        pendingViewport = null
    }

    fun zoomViewport(factor: Float) {
        stopNativeMotion()
        chartView?.zoomToCenter(factor, 1f)
    }

    fun moveViewport(viewport: HistoryRangeState) {
        stopNativeMotion()
        viewportReady = false
        viewportRevision++
        onViewport(viewport, chartWidth)
    }

    fun fitViewport() {
        stopNativeMotion()
        viewportReady = false
        pendingTopY = null
        viewportRevision++
        chartState.fitScreen()
        onViewport(state.range, chartWidth)
    }

    fun panWindow(previous: Boolean): Boolean {
        if (previous && state.viewport.start == state.range.start) return false
        if (!previous && state.viewport.end == state.range.end) return false
        val target = if (previous) state.viewport.start - 1 else state.viewport.end
        moveViewport(fullscreenViewportAround(state.range, state.viewport, target))
        return true
    }

    fun stepSelection(previous: Boolean): Boolean {
        val index = if (selectedIndex < 0) {
            if (previous) points.lastIndex else 0
        } else selectedIndex + if (previous) -1 else 1
        val (metric, point) = points.getOrNull(index) ?: return panWindow(previous)
        onSelect(point.key, metric.takeIf { metrics.any { it is HistoryComponentSeries } })
        if (!state.viewport.contains(point.sampleTime)) {
            moveViewport(fullscreenViewportAround(state.range, state.viewport, point.sampleTime))
        }
        return true
    }

    LaunchedEffect(state.viewportCommand, viewportRevision, chartView) {
        if (chartView != null && (appliedCommand != state.viewportCommand || appliedRevision != viewportRevision)) {
            viewportReady = false
            stopNativeMotion()
        }
    }

    fun currentNativeViewport(): HistoryRangeState? {
        if (!viewportReady || currentCommand != appliedCommand || viewportRevision != appliedRevision) return null
        val chart = chartView ?: return null
        val coordinates = appliedCoordinates ?: return null
        val first = chart.lowestVisibleX
        val last = chart.highestVisibleX
        if (!first.isFinite() || !last.isFinite() || last <= first) return null
        return fullscreenVisibleViewport(chart, coordinates, currentRange)
    }

    LaunchedEffect(chartWidth, state.viewportCommand) {
        if (chartWidth > 1) {
            reportViewport(currentNativeViewport() ?: currentViewport, chartWidth, currentCommand)
        }
    }
    LaunchedEffect(chartState, chartView, chartWidth) {
        snapshotFlow {
            if (viewportReady && currentCommand == appliedCommand && viewportRevision == appliedRevision) {
                Triple(
                    chartState.lowestVisibleX to chartState.highestVisibleX,
                    appliedCoordinates,
                    appliedCommand to appliedRevision,
                )
            } else null
        }.distinctUntilChanged().filterNotNull().collect {
            val observed = currentNativeViewport() ?: return@collect
            val coordinates = appliedCoordinates ?: return@collect
            val observedCommand = appliedCommand
            val appliedAxis = DetailedHistoryTimeAxis(coordinates)
            val precision = maxOf(
                Math.ulp(appliedAxis.x(currentViewport.start)),
                Math.ulp(appliedAxis.x(currentViewport.end)),
            ).toDouble()
            val tolerance = maxOf(2L, (precision * 2000).toLong())
            if (kotlin.math.abs(observed.start - currentViewport.start) > tolerance || kotlin.math.abs(
                    observed.end - currentViewport.end,
                ) > tolerance
            ) {
                reportViewport(observed, chartWidth, observedCommand)
            }
        }
    }

    if (editor != null && applicationDialogsAllowed()) AlertDialog(onDismissRequest = {
        editor = null
    }, title = {
        Text(
            stringResource(
                when (editor) {
                    "metric" -> R.string.history_charts
                    "comparison" -> R.string.history_chart_compare
                    "scale" -> R.string.history_chart_scale
                    else -> R.string.history_chart_settings
                },
            ),
        )
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            when (editor) {
                "metric" -> ChartSeriesRadioItems(
                    state.componentChannels,
                    draftMetric,
                    excluded = null,
                    primary = true,
                ) { draftMetricId = it.savedName() }

                "comparison" -> {
                    ChartRadioItem(
                        stringResource(R.string.history_chart_no_comparison),
                        draftComparison == null,
                    ) { draftComparisonId = null }
                    ChartSeriesRadioItems(
                        state.componentChannels,
                        draftComparison,
                        excluded = state.metric,
                        primary = false,
                    ) { draftComparisonId = it.savedName() }
                }

                "scale" -> ChartScaleMode.entries.forEach { mode ->
                    ChartRadioItem(scaleLabel(mode), draftScale == mode) { draftScale = mode }
                }

                else -> {
                    Text(
                        stringResource(R.string.history_chart_display_style),
                        style = typography.labelMedium,
                    )
                    ChartDrawingStyle.entries.forEach { style ->
                        ChartRadioItem(
                            stringResource(
                                if (style ==
                                    ChartDrawingStyle.CONNECTED
                                ) R.string.history_chart_connected else R.string.history_chart_points,
                            ),
                            draftStyle == style,
                        ) { draftStyle = style }
                    }
                    Text(
                        stringResource(R.string.history_chart_value_scale),
                        style = typography.labelMedium,
                    )
                    ChartValueScale.entries.forEach { scale ->
                        ChartRadioItem(
                            stringResource(
                                if (scale ==
                                    ChartValueScale.LINEAR
                                ) R.string.history_chart_linear else R.string.history_chart_logarithmic,
                            ),
                            draftValueScale == scale,
                            enabled = scale == ChartValueScale.LINEAR || logAvailable,
                        ) { draftValueScale = scale }
                    }
                    if (!logAvailable) Text(
                        stringResource(R.string.history_chart_log_unavailable),
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }, confirmButton = {
        TextButton(
            enabled = editor != "settings" || draftValueScale == ChartValueScale.LINEAR || logAvailable,
            onClick = {
                val confirmedEditor = editor
                editor = null
                when (confirmedEditor) {
                    "metric" -> onMetric(draftMetric)

                    "comparison" -> onComparison(draftComparison)

                    "scale" -> onScale(draftScale)

                    "settings" -> {
                        if (draftStyle != state.style) onStyle(draftStyle)
                        if (draftValueScale != state.valueScale) onValueScale(draftValueScale)
                    }
                }
            },
        ) { Text(stringResource(R.string.okay)) }
    }, dismissButton = {
        TextButton(onClick = { editor = null }) { Text(stringResource(R.string.cancel)) }
    })

    Scaffold(containerColor = colors.background, topBar = {
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
                )
                .padding(horizontal = BatterySpacing.xs, vertical = BatterySpacing.xs),
        ) {
            val available = maxWidth.value / LocalDensity.current.fontScale
            val showZoom = available >= 800
            val showScale = available >= 640
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = BatterySpacing.touch),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BatterySpacing.xs),
            ) {
                ChartIcon(R.drawable.ui_back, R.string.nav_up, true, onBack)
                if (models.values.any { it.chargeWarning }) HistoryChargeWarning()
                Box(Modifier.weight(1f)) {
                    ChartSelector(
                        title,
                        editor == "metric",
                        { editChart("metric") },
                        description = descriptiveTitle,
                    )
                }
                Box(Modifier.weight(1f)) {
                    ChartSelector(
                        state.comparison?.let {
                            metricLabel(
                                it,
                                state.componentChannels,
                            )
                        } ?: stringResource(R.string.history_chart_compare),
                        editor == "comparison",
                        { editChart("comparison") },
                        leadingPlus = state.comparison == null,
                    )
                }
                Box(Modifier.weight(1.2f)) {
                    HistoryRangeControl(
                        HistoryUiState(range = state.range, rangeLabel = state.rangeLabel),
                        { range, label ->
                            stopNativeMotion()
                            viewportReady = false
                            pendingTopY = null
                            viewportRevision++
                            chartState.fitScreen()
                            onRange(range, label)
                        },
                        zone,
                        compact = true,
                    )
                }
                if (showZoom) {
                    ChartIcon(
                        R.drawable.ui_plus,
                        R.string.history_chart_zoom_in,
                        lineData != null,
                    ) {
                        zoomViewport(1.4f)
                    }
                    ChartIcon(
                        R.drawable.ui_minus,
                        R.string.history_chart_zoom_out,
                        lineData != null,
                    ) {
                        zoomViewport(0.7f)
                    }
                    ChartIcon(
                        R.drawable.ui_refresh,
                        R.string.history_chart_reset,
                        lineData != null,
                    ) {
                        fitViewport()
                    }
                }
                if (showScale) Box(Modifier.width(104.dp)) {
                    ChartSelector(
                        compactScaleLabel,
                        editor == "scale",
                        { editChart("scale") },
                        description = currentScaleLabel,
                    )
                }
                Box {
                    if (showScale) ChartIcon(
                        R.drawable.ui_settings,
                        R.string.history_chart_settings,
                        true,
                    ) { editChart("settings") }
                }
                Box {
                    ChartIcon(
                        R.drawable.ui_more,
                        R.string.history_chart_more,
                        true,
                    ) { overflowMenu = true }
                    DropdownMenu(overflowMenu, onDismissRequest = { overflowMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.analysis_history_analyze)) },
                            enabled = lineData != null,
                            onClick = {
                                overflowMenu = false
                                stopNativeMotion()
                                val viewport = currentNativeViewport() ?: state.viewport
                                onViewport(viewport, chartWidth)
                                onAnalyze(viewport)
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (activity == null) R.string.analysis_history_show
                                        else R.string.analysis_history_hide,
                                    ),
                                )
                            },
                            onClick = {
                                overflowMenu = false
                                onActivity(if (activity == null) HistoryActivityFilter() else null)
                            },
                        )
                        if (canPickApps) DropdownMenuItem(
                            text = { Text(stringResource(R.string.analysis_history_pick_apps)) },
                            onClick = {
                                overflowMenu = false
                                pickingApps = true
                            },
                        )
                        if (showZoom) return@DropdownMenu
                        HorizontalDivider()
                        if (!showScale) DropdownMenuItem(
                            text = { Text(stringResource(R.string.history_chart_settings)) },
                            onClick = {
                                overflowMenu = false
                                editChart("settings")
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.history_chart_zoom_in)) },
                            enabled = lineData != null,
                            onClick = {
                                overflowMenu = false
                                zoomViewport(1.4f)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.history_chart_zoom_out)) },
                            enabled = lineData != null,
                            onClick = {
                                overflowMenu = false
                                zoomViewport(0.7f)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.history_chart_reset)) },
                            enabled = lineData != null,
                            onClick = {
                                overflowMenu = false
                                fitViewport()
                            },
                        )
                        if (!showScale) {
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.history_chart_scale)) },
                                onClick = {
                                    overflowMenu = false
                                    editChart("scale")
                                },
                            )
                        }
                    }
                }
            }
        }
    }) { insets ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(insets),
        ) {
            if (state.comparison != null) FlowRow(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = BatterySpacing.normal),
                horizontalArrangement = Arrangement.spacedBy(BatterySpacing.normal),
                verticalArrangement = Arrangement.spacedBy(BatterySpacing.xs),
            ) {
                metrics.forEach { metric ->
                    val color = if (metric == state.metric) colors.primary else colors.tertiary
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(BatterySpacing.xs),
                    ) {
                        Canvas(
                            Modifier
                                .width(20.dp)
                                .height(12.dp),
                        ) {
                            if (state.style == ChartDrawingStyle.POINTS) {
                                if (metric == state.metric) drawCircle(color, 3.dp.toPx())
                                else drawCircle(color, 3.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                            } else drawLine(
                                color,
                                androidx.compose.ui.geometry.Offset(0f, size.height / 2),
                                androidx.compose.ui.geometry.Offset(size.width, size.height / 2),
                                strokeWidth = 2.dp.toPx(),
                                pathEffect = if (metric == state.metric) null else PathEffect.dashPathEffect(
                                    floatArrayOf(5.dp.toPx(), 3.dp.toPx()),
                                ),
                            )
                        }
                        Text(
                            "${metricLabel(metric, state.componentChannels)} (${
                                historyUnit(
                                    metric,
                                    fahrenheit,
                                )
                            })",
                            style = typography.labelSmall,
                            color = color,
                        )
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(BatterySpacing.xs),
            ) {
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .padding(horizontal = BatterySpacing.sm, vertical = BatterySpacing.sm),
            ) {
                if (lineData != null || chartView != null) LineChart(
                    data = lineData,
                    state = chartState,
                    contentDescription = chartDescription,
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { chartWidth = it.width.coerceAtLeast(1) }
                        .semantics {
                            customActions = listOf(
                                CustomAccessibilityAction(previousLabel) { stepSelection(true) },
                                CustomAccessibilityAction(nextLabel) { stepSelection(false) },
                                CustomAccessibilityAction(panPreviousLabel) { panWindow(true) },
                                CustomAccessibilityAction(panNextLabel) { panWindow(false) },
                            )
                        }
                        .onKeyEvent { event ->
                            event.type == KeyEventType.KeyDown && when (event.key) {
                                Key.DirectionLeft -> stepSelection(true)
                                Key.DirectionRight -> stepSelection(false)
                                Key.PageUp -> panWindow(true)
                                Key.PageDown -> panWindow(false)
                                else -> false
                            }
                        }
                        .focusable(),
                    marker = null,
                    setup = {
                        chartView = this
                        rendererXAxis = FullscreenEventRenderer(this)
                        onChartGestureListener = motion
                        noDataText = ""
                        isNoDataIconEnabled = false
                        description.isEnabled = false
                        legend.isEnabled = false
                        axisRight.isEnabled = false
                        isDrawGridBackgroundEnabled = false
                        isPinchZoomEnabled = false
                        isDoubleTapToZoomEnabled = true
                        isScaleXEnabled = true
                        isHighlightPerDragEnabled = true
                        isKeepPositionOnRotation = true
                        xAxis.position = XAxis.XAxisPosition.BOTTOM
                        xAxis.isDrawGridLinesEnabled = false
                        xAxis.isDrawAxisLineEnabled = false
                        xAxis.isAvoidFirstLastClippingEnabled = true
                        axisLeft.isDrawAxisLineEnabled = false
                        axisLeft.labelCount = 4
                        minOffset = 8f
                    },
                    update = update@{
                        if (motion.active) return@update
                        val explicitCommand =
                            appliedCommand != state.viewportCommand || appliedRevision != viewportRevision
                        if (explicitCommand &&
                            (state.viewport.start < coordinateRange.start || state.viewport.end > coordinateRange.end)
                        ) {
                            viewportReady = false
                            return@update
                        }
                        val restoreViewport =
                            explicitCommand || appliedCoordinates != coordinateRange || appliedLineData !== lineData ||
                                appliedYBounds != yBounds
                        val restoreTarget = if (explicitCommand || !viewportReady) state.viewport
                        else pendingViewport ?: appliedCoordinates?.let {
                            fullscreenVisibleViewport(this, it, state.range)
                        } ?: state.viewport
                        if (restoreViewport && viewportReady && state.scaleMode == ChartScaleMode.MANUAL) {
                            pendingTopY = fullscreenChartTopY(this)
                        }
                        val preservedTopY = pendingTopY
                        if (restoreViewport) viewportReady = false
                        setBackgroundColor(colors.background.toArgb())
                        isDragXEnabled = true
                        isDragYEnabled = state.scaleMode == ChartScaleMode.MANUAL
                        isScaleYEnabled = state.scaleMode == ChartScaleMode.MANUAL
                        isAutoScaleMinMaxEnabled = false
                        onChartValueSelectedListener = object : OnChartValueSelectedListener {
                            override fun onValueSelected(e: Entry<*>, h: Highlight) {
                                if (!viewportReady) return
                                val key = e.data as? HistoryKey ?: return
                                val set = data?.dataSets?.getOrNull(h.dataSetIndex) ?: return
                                if (!set.isVisible) return
                                val metric =
                                    metrics.firstOrNull { it.savedName() == set.label } ?: return
                                selectPoint(key, metric)
                            }

                            override fun onNothingSelected() {
                                if (viewportReady) selectPoint(null, null)
                            }
                        }
                        xAxis.axisMinimum = 0f
                        xAxis.axisMaximum = timeAxis.x(coordinateRange.end).coerceAtLeast(0.001f)
                        xAxis.textColor = colors.onSurfaceVariant.toArgb()
                        xAxis.typeface = typeface
                        xAxis.textSize = chartTextSize
                        xAxis.labelCount = (chartWidth / xLabelWidth).toInt().coerceIn(2, 4)
                        xAxis.valueFormatter = IAxisValueFormatter { value, _ ->
                            axisFormatter.format(Instant.ofEpochMilli(timeAxis.time(value)))
                        }
                        axisRight.isEnabled = state.comparison != null
                        axisRight.isDrawGridLinesEnabled = false
                        metrics.forEach { metric ->
                            val axis = if (metric == state.metric) axisLeft else axisRight
                            val bounds = yBounds.getValue(metric)
                            axis.textColor =
                                (if (metric == state.metric) colors.primary else colors.tertiary).toArgb()
                            axis.gridColor = colors.outlineVariant.toArgb()
                            axis.typeface = typeface
                            axis.textSize = chartTextSize
                            axis.labelCount = 4
                            axis.isDrawAxisLineEnabled = false
                            axis.axisMinimum = bounds.minimum.toFloat()
                            axis.axisMaximum = bounds.maximum.toFloat()
                            axis.granularity = ((bounds.maximum - bounds.minimum) / 8).toFloat()
                                .coerceAtLeast(0.0001f)
                            axis.valueFormatter = IAxisValueFormatter { value, _ ->
                                historyValue(
                                    fullscreenRawValue(
                                        value.toDouble(),
                                        metric,
                                        fahrenheit,
                                        currentMultiplier,
                                        valueScale,
                                    ),
                                    metric,
                                    fahrenheit,
                                    locale,
                                    currentMultiplier,
                                )
                            }
                        }
                        lineData?.dataSets?.forEach { set ->
                            (set as? LineDataSet<*>)?.apply {
                                val primary = label == state.metric.savedName()
                                isVisible = metrics.any { it.savedName() == label }
                                axisDependency =
                                    if (primary) YAxis.AxisDependency.LEFT else YAxis.AxisDependency.RIGHT
                                val seriesColor =
                                    (if (primary) colors.primary else colors.tertiary).toArgb()
                                color =
                                    if (state.style ==
                                        ChartDrawingStyle.POINTS
                                    ) android.graphics.Color.TRANSPARENT else seriesColor
                                circleColor = seriesColor
                                circleHoleColor = colors.background.toArgb()
                                highlightColor = seriesColor
                            }
                        }
                        (rendererXAxis as FullscreenEventRenderer).updateEvents(
                            eventTimes,
                            timeAxis,
                            colors,
                            timeline,
                        )
                        notifyDataSetChanged()
                        setVisibleXRangeMinimum(minOf(1f, xAxis.axisMaximum))
                        setVisibleXRangeMaximum(xAxis.axisMaximum)
                        viewPortHandler.setMaximumScaleY(if (state.scaleMode == ChartScaleMode.MANUAL) 100f else 1f)
                        if (restoreViewport && lineData != null) {
                            val initial = appliedCoordinates == null
                            appliedCoordinates = coordinateRange
                            appliedViewport = restoreTarget
                            appliedCommand = state.viewportCommand
                            appliedRevision = viewportRevision
                            appliedLineData = lineData
                            appliedYBounds = yBounds
                            val restoringRevision = viewportRevision
                            val restoringMotion = motion.revision
                            val restoringCommand = state.viewportCommand
                            val restore = {
                                if (!motion.active && motion.revision == restoringMotion &&
                                    appliedCommand == restoringCommand &&
                                    appliedCoordinates == coordinateRange &&
                                    appliedViewport == restoreTarget &&
                                    appliedRevision == restoringRevision &&
                                    appliedLineData === lineData &&
                                    appliedYBounds == yBounds
                                ) {
                                    restoreFullscreenViewport(
                                        this,
                                        coordinateRange,
                                        restoreTarget,
                                        preservedTopY ?: fullscreenChartTopY(this),
                                    )
                                    viewportReady = true
                                    pendingTopY = null
                                    pendingViewport = null
                                }
                            }
                            if (initial) addViewportJob { post { restore() } } else restore()
                        }
                        val selectedMetric = state.selectedMetric
                        val highlight = state.selectedKey?.let { key ->
                            lineData?.dataSets?.withIndex()?.firstNotNullOfOrNull { (index, set) ->
                                (set as? LineDataSet<*>)?.takeIf {
                                    it.isVisible && (selectedMetric == null || it.label == selectedMetric.savedName())
                                }?.entries?.firstOrNull { it.data == key }
                                    ?.let { Highlight(it.x, it.y, index) }
                            }
                        }
                        highlightValue(highlight, callListener = false)
                    },
                )
                if (state.error) Column(
                    Modifier
                        .align(Alignment.Center)
                        .padding(BatterySpacing.normal),
                ) {
                    Text(stringResource(R.string.history_load_failed), color = colors.error)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.diag_action_refresh)) }
                } else if (!state.loading && points.isEmpty()) {
                    Text(
                        stringResource(R.string.current_unavailable),
                        Modifier.align(Alignment.Center),
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = BatterySpacing.normal, vertical = BatterySpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChartIcon(
                    R.drawable.ui_back,
                    if (points.isEmpty() ||
                        selectedIndex == 0
                    ) R.string.history_chart_pan_left else R.string.history_previous_point,
                    (points.isNotEmpty() && selectedIndex != 0) || state.viewport.start > state.range.start,
                ) {
                    stepSelection(true)
                }
                Column(
                    Modifier
                        .weight(1f)
                        .padding(horizontal = BatterySpacing.sm)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    val key = state.selectedKey
                    if (key == null) Text(
                        stringResource(R.string.history_chart_select_point),
                        style = typography.labelLarge,
                        color = colors.onSurfaceVariant,
                    )
                    else {
                        metrics.forEach { metric ->
                            Text(
                                "${metricLabel(metric, state.componentChannels)}: ${
                                    historyValue(
                                        reading(metric, key),
                                        metric,
                                        fahrenheit,
                                        locale,
                                        currentMultiplier,
                                    )
                                }",
                                style = typography.labelLarge,
                                color = if (metric == state.metric) colors.primary else colors.tertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            formatter.format(Instant.ofEpochMilli(readingTime(key))),
                            style = typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (timeline !=
                        null
                    ) HistoryActivityCaption(timeline, key?.let(::readingTime), compact = true)
                }
                ChartIcon(
                    R.drawable.ui_forward,
                    if (points.isEmpty() ||
                        selectedIndex == points.lastIndex
                    ) R.string.history_chart_pan_right else R.string.history_next_point,
                    (points.isNotEmpty() && selectedIndex != points.lastIndex) || state.viewport.end < state.range.end,
                ) {
                    stepSelection(false)
                }
                if (canPickApps && chartWidth >= with(LocalDensity.current) { 480.dp.roundToPx() }) {
                    ChartIcon(R.drawable.ui_layers, R.string.analysis_history_pick_apps, true) { pickingApps = true }
                }
                val events = model?.events.orEmpty()
                if (events.isNotEmpty()) Box {
                    ChartIcon(
                        R.drawable.ui_info,
                        R.string.history_chart_events,
                        true,
                    ) { eventsMenu = true }
                    DropdownMenu(eventsMenu, onDismissRequest = { eventsMenu = false }) {
                        Text(
                            stringResource(
                                R.string.history_event_counts,
                                events.filter { it.code == HistoryEvent.CONNECTED }
                                    .sumOf { it.count },
                                events.filter { it.code == HistoryEvent.DISCONNECTED }
                                    .sumOf { it.count },
                                events.filter { it.code == HistoryEvent.REBOOT }
                                    .sumOf { it.count },
                            ),
                            Modifier
                                .width(280.dp)
                                .padding(
                                    horizontal = BatterySpacing.normal,
                                    vertical = BatterySpacing.sm,
                                ),
                            style = typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryAppPicker(
    timeline: HistoryActivity,
    onDismiss: () -> Unit,
    onApply: (HistoryActivityFilter) -> Unit,
) {
    val options = remember(timeline) {
        timeline.byApp.values.sortedWith(
            compareBy<HistoryActivity.AppBand> { it !in timeline.highlights }.thenBy { it.name.lowercase() },
        )
    }
    var draft by rememberSaveable { mutableStateOf(timeline.highlights.map { it.id }) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.analysis_history_pick_apps)) },
        text = {
            LazyColumn {
                item {
                    Text(
                        if (options.isEmpty()) stringResource(R.string.analysis_history_no_app)
                        else stringResource(R.string.analysis_history_pick_hint, MAX_HIGHLIGHTED_APPS),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                items(options) { app ->
                    val index = draft.indexOf(app.id)
                    val checked = index >= 0
                    val enabled = checked || draft.size < MAX_HIGHLIGHTED_APPS
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = BatterySpacing.touch)
                            .toggleable(checked, enabled, Role.Checkbox) {
                                draft = if (it) draft + app.id else draft - app.id
                            },
                        horizontalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, onCheckedChange = null, enabled = enabled)
                        if (checked) Text(
                            "${index + 1}.",
                            color = MaterialTheme.colorScheme.appBandColor(index),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(app.name, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(HistoryActivityFilter(draft.filter { it in timeline.byApp })) }) {
                Text(stringResource(R.string.history_component_apply))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private data class PreparedChartData(
    val coordinates: HistoryRangeState,
    val range: HistoryRangeState,
    val metrics: List<HistorySelection>,
    val style: ChartDrawingStyle,
    val valueScale: ChartValueScale,
    val fahrenheit: Boolean,
    val currentMultiplier: Int,
    val models: Map<out HistorySelection, DetailedHistoryChartModel>,
    val data: LineData,
)

private class FullscreenChartMotion : OnChartGestureListener {
    var active by mutableStateOf(false)
    var touching = false
    var revision = 0L

    override fun onChartGestureStart(me: MotionEvent, lastPerformedGesture: ChartTouchListener.ChartGesture) {
        touching = true
        active = true
        revision++
    }

    override fun onChartGestureEnd(me: MotionEvent, lastPerformedGesture: ChartTouchListener.ChartGesture) {
        touching = false
    }

    override fun onChartTranslate(me: MotionEvent, dX: Float, dY: Float) {
        revision++
    }

    override fun onChartScale(me: MotionEvent, scaleX: Float, scaleY: Float) {
        revision++
    }

    override fun onChartFling(me1: MotionEvent?, me2: MotionEvent, velocityX: Float, velocityY: Float) = Unit

    override fun onChartLongPressed(me: MotionEvent) = Unit
    override fun onChartDoubleTapped(me: MotionEvent) = Unit
    override fun onChartSingleTapped(me: MotionEvent) = Unit
}

private class FullscreenEventRenderer(private val chart: LineChartView) :
    XAxisRenderer(
        chart.viewPortHandler,
        chart.xAxis,
        chart.getTransformer(YAxis.AxisDependency.LEFT),
    ) {
    private val position = FloatArray(2)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val bandPaint = Paint()
    private var activity: HistoryActivity? = null
    private lateinit var palette: androidx.compose.material3.ColorScheme

    private val connectedLine = powerLine(ConnectedMarkerDash.value)
    private val disconnectedLine = powerLine(DisconnectedMarkerDash.value)
    private var times: Map<Int, List<Long>> = emptyMap()
    private var timeAxis: DetailedHistoryTimeAxis? = null

    private fun powerLine(dashDp: Float) = LimitLine(0f).apply {
        val density = chart.resources.displayMetrics.density
        lineWidth = PowerMarkerStrokeWidth.value
        enableDashedLine(dashDp * density, PowerMarkerGap.value * density, 0f)
    }

    fun updateEvents(
        times: Map<Int, List<Long>>,
        timeAxis: DetailedHistoryTimeAxis,
        colors: androidx.compose.material3.ColorScheme,
        activity: HistoryActivity?,
    ) {
        this.activity = activity
        palette = colors
        val eventColor = colors.onSurfaceVariant.toArgb()
        this.times = times
        this.timeAxis = timeAxis
        connectedLine.lineColor = eventColor
        disconnectedLine.lineColor = eventColor
        dotPaint.color = eventColor
    }

    private companion object {
        const val BAND_ALPHA = 180
        const val BAND_HEIGHT_DP = 4
        const val BAND_OFFSET_DP = 6
    }

    private fun drawActivity(
        c: NativeCanvas,
        timeline: HistoryActivity,
        axis: DetailedHistoryTimeAxis,
        x: (Long) -> Float,
    ) {
        val density = chart.resources.displayMetrics.density
        val baseline = chart.viewPortHandler.contentRect.bottom
        val start = axis.time(chart.lowestVisibleX)
        val end = axis.time(chart.highestVisibleX)
        fun band(intervals: List<HistoryRangeState>, color: Int, bottom: Float) {
            bandPaint.color = color
            bandPaint.alpha = BAND_ALPHA
            val first = intervals.binarySearch { if (it.end <= start) -1 else 1 }.inv()
            for (i in first until intervals.size) {
                val span = intervals[i]
                if (span.start >= end) break
                c.drawRect(
                    x(maxOf(start, span.start)),
                    bottom - BAND_HEIGHT_DP * density,
                    x(minOf(end, span.end)),
                    bottom,
                    bandPaint,
                )
            }
        }
        val step = BAND_OFFSET_DP * density
        val screen = baseline - maxOf(1, timeline.highlights.size) * step
        band(timeline.off, palette.outlineVariant.toArgb(), screen)
        band(timeline.on, palette.primary.toArgb(), screen)
        if (timeline.highlights.isEmpty()) band(timeline.foreground, palette.tertiary.toArgb(), baseline)
        timeline.highlights.forEachIndexed { index, app ->
            val bottom = screen + (index + 1) * step
            band(timeline.foreground, palette.outlineVariant.toArgb(), bottom)
            band(app.spans, palette.appBandColor(index).toArgb(), bottom)
        }
    }

    override fun renderLimitLines(c: NativeCanvas) {
        super.renderLimitLines(c)
        if (times.isEmpty() && activity == null) return
        val axis = timeAxis ?: return
        val transform = transformer ?: return
        val plot = chart.viewPortHandler.contentRect
        if (plot.isEmpty) return
        val density = chart.resources.displayMetrics.density
        val dotRadius = RebootMarkerRadius.value * density
        val dotSpacing = RebootMarkerSpacing.value * density
        c.withClip(plot) {
            // Read the native transform every frame, including while the viewport is in motion.
            fun x(time: Long): Float {
                position[0] = axis.x(time)
                position[1] = 0f
                transform.pointValuesToPixel(position)
                return position[0]
            }
            activity?.let { drawActivity(c, it, axis, ::x) }
            forEachHistoryEventMarker(
                times,
                plot.left,
                plot.right,
                dotRadius,
                connectedLine.lineWidth * density,
                screenX = ::x,
            ) { code, x ->
                when (code) {
                    HistoryEvent.REBOOT -> forEachRebootDot(
                        plot.top,
                        plot.bottom,
                        dotRadius,
                        dotSpacing,
                    ) { y ->
                        c.drawCircle(x, y, dotRadius, dotPaint)
                    }

                    HistoryEvent.CONNECTED, HistoryEvent.DISCONNECTED -> {
                        position[0] = x
                        val line =
                            if (code == HistoryEvent.CONNECTED) connectedLine else disconnectedLine
                        renderLimitLineLine(c, line, position)
                    }
                }
            }
        }
    }
}

internal fun fullscreenCoordinatesNeedRebase(
    coordinates: HistoryRangeState,
    range: HistoryRangeState,
    viewport: HistoryRangeState,
): Boolean {
    val span = viewport.end - viewport.start
    val coordinateSpan = coordinates.end - coordinates.start
    return coordinates.start < range.start || coordinates.end > range.end || viewport.start < coordinates.start ||
        viewport.end > coordinates.end ||
        span < coordinateSpan / 10 ||
        span > coordinateSpan / 2 ||
        (coordinates.start > range.start && viewport.start - coordinates.start < span) ||
        (coordinates.end < range.end && coordinates.end - viewport.end < span)
}

internal fun fullscreenVisibleViewport(
    chart: LineChartView,
    coordinates: HistoryRangeState,
    range: HistoryRangeState,
): HistoryRangeState {
    val timeAxis = DetailedHistoryTimeAxis(coordinates)
    val start = timeAxis.time(chart.lowestVisibleX).coerceIn(range.start, range.end - 1)
    return HistoryRangeState(
        start,
        timeAxis.time(chart.highestVisibleX).coerceIn(start + 1, range.end),
    )
}

internal fun fullscreenChartTopY(chart: LineChartView): Float {
    val topLeft = MPPointD(0.0, 0.0)
    chart.getValuesByTouchPoint(
        chart.viewPortHandler.contentLeft,
        chart.viewPortHandler.contentTop,
        YAxis.AxisDependency.LEFT,
        topLeft,
    )
    return topLeft.y.toFloat()
}

internal fun restoreFullscreenViewport(
    chart: LineChartView,
    coordinates: HistoryRangeState,
    viewport: HistoryRangeState,
    preservedTopY: Float,
) {
    val timeAxis = DetailedHistoryTimeAxis(coordinates)
    val span = (viewport.end - viewport.start).toDouble() / 1000
    val targetScale = (chart.xAxis.axisRange / span).toFloat().coerceAtLeast(1f)
    chart.zoomToCenter(targetScale / chart.viewPortHandler.scaleX, 1f)
    MoveViewJob.getInstance(
        chart.viewPortHandler,
        timeAxis.x(viewport.start),
        preservedTopY,
        chart.getTransformer(YAxis.AxisDependency.LEFT),
        chart,
    ).run()
}

internal fun fullscreenLineData(
    charts: Map<out HistorySelection, DetailedHistoryChartModel>,
    primary: HistorySelection,
    comparison: HistorySelection?,
    coordinateRange: HistoryRangeState,
    style: ChartDrawingStyle,
    valueScale: ChartValueScale,
    fahrenheit: Boolean,
    currentMultiplier: Int,
    pixelWidth: Int,
): LineData {
    require(comparison != primary)
    val timeAxis = DetailedHistoryTimeAxis(coordinateRange)
    val sets = listOfNotNull(primary, comparison).flatMap { metric ->
        val chart = charts[metric] ?: return@flatMap emptyList()
        chart.points.filter { it.value != null }.groupBy { it.segment }.values.map { segment ->
            LineDataSet(
                segment.map { point ->
                    Entry(
                        timeAxis.x(point.sampleTime),
                        fullscreenChartValue(
                            point.value!!,
                            metric,
                            fahrenheit,
                            currentMultiplier,
                            valueScale,
                        ).toFloat(),
                        data = point.key,
                    )
                },
                metric.savedName(),
            ).apply {
                axisDependency =
                    if (metric == primary) YAxis.AxisDependency.LEFT else YAxis.AxisDependency.RIGHT
                lineWidth = 2f
                mode = LineDataSet.Mode.LINEAR
                isDrawValuesEnabled = false
                isDrawCirclesEnabled =
                    style == ChartDrawingStyle.POINTS || segment.size == 1 ||
                    (chart.raw && chart.count <= pixelWidth / 10)
                isDrawCircleHoleEnabled = metric != primary && style == ChartDrawingStyle.POINTS
                circleRadius = if (chart.count <= pixelWidth / 4) 2.5f else 1.5f
                circleHoleRadius = circleRadius / 2
                isDrawHighlightCircleEnabled = true
                highlightCircleRadius = 4f
                isHorizontalHighlightIndicatorEnabled = false
                if (metric != primary) enableDashedLine(7f, 4f, 0f)
                if (style == ChartDrawingStyle.POINTS) color = android.graphics.Color.TRANSPARENT
            }
        }
    }
    return LineData(*sets.toTypedArray())
}

@Composable
private fun ChartIcon(drawable: Int, label: Int, enabled: Boolean, onClick: () -> Unit) {
    val text = stringResource(label)
    TooltipIconButton(
        label = text,
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(BatterySpacing.touch),
    ) {
        Icon(painterResource(drawable), text, Modifier.size(24.dp))
    }
}

@Composable
private fun ChartSelector(
    label: String,
    expanded: Boolean,
    onClick: () -> Unit,
    leadingPlus: Boolean = false,
    description: String = label,
) {
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = BatterySpacing.touch)
            .semantics {
                stateDescription = description
                selected = expanded
            },
    ) {
        Row(
            Modifier.padding(horizontal = BatterySpacing.sm),
            horizontalArrangement = Arrangement.spacedBy(BatterySpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingPlus) Icon(painterResource(R.drawable.ui_plus), null, Modifier.size(18.dp))
            Text(
                label,
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(painterResource(R.drawable.ui_down), null, Modifier.size(18.dp))
        }
    }
}

@Composable
private fun ChartRadioItem(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        modifier = Modifier.semantics { this.selected = selected },
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
private fun primaryMetricLabel(
    metric: HistorySelection,
    channels: List<HistoryPowerMonitorChannel> = emptyList(),
): String = if (metric == HistoryMetric.LEVEL) stringResource(R.string.history_battery_level)
else metricLabel(metric, channels)

@Composable
private fun ChartSeriesRadioItems(
    channels: List<HistoryPowerMonitorChannel>,
    selected: HistorySelection?,
    excluded: HistorySelection?,
    primary: Boolean,
    onSelect: (HistorySelection) -> Unit,
) {
    for (metric in HistoryMetric.entries) {
        if (metric == excluded) continue
        ChartRadioItem(
            if (primary) primaryMetricLabel(metric) else metricLabel(metric),
            metric == selected,
        ) { onSelect(metric) }
    }
    for ((type, group) in channels.sortedWith(historyChannelOrder).groupBy { it.channel.type }) {
        val series = group.flatMap { entry ->
            HistoryComponentQuantity.entries.filter(entry::availableFor).map {
                HistoryComponentSeries(entry.channel, it)
            }
        }.filter { it != excluded }
        if (series.isEmpty()) continue
        Text(
            stringResource(
                if (type == PowerMonitorChannel.TYPE_CONSUMER) R.string.history_component_subsystems
                else R.string.history_component_rails,
            ),
            Modifier.padding(start = BatterySpacing.normal, top = BatterySpacing.sm),
            style = MaterialTheme.typography.labelMedium,
        )
        for (component in series) {
            ChartRadioItem(metricLabel(component, channels), selected == component) {
                onSelect(
                    component,
                )
            }
        }
    }
}

@Composable
private fun scaleLabel(mode: ChartScaleMode): String = stringResource(
    when (mode) {
        ChartScaleMode.AUTOMATIC -> R.string.history_chart_scale_auto
        ChartScaleMode.FIXED -> R.string.history_chart_scale_fixed
        ChartScaleMode.MANUAL -> R.string.history_chart_scale_manual
    },
)
