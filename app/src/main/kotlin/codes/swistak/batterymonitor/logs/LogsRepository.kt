/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.logs

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.settings.SettingsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun SharedPreferences.historyCurrentMultiplier(): Int =
    getString(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER, "1")?.toIntOrNull() ?: 1

internal fun readChartGapThresholdMillis(context: Context): Long? = chartGapThresholdMillis(
    context.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
        .getString(SettingsContract.KEY_CHART_GAP_THRESHOLD_MINUTES, null),
)

internal class LogsRepository(context: Context) {
    private val appContext = context.applicationContext

    val chartGapMillis: Long? get() = readChartGapThresholdMillis(appContext)

    suspend fun historyChanges(since: Long?, range: HistoryRangeState?): HistoryChanges =
        withContext(Dispatchers.IO) { database { historyChanges(since, range) } }

    suspend fun chart(
        range: HistoryRangeState,
        selectedKey: HistoryKey? = null,
        metrics: Collection<HistoryMetric> = HistoryMetric.entries,
        gapThresholdMillis: Long? = chartGapMillis,
        component: HistoryComponentSeries? = null,
    ): HistoryChartModel = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        database {
            fun batteryChart(componentPoints: Sequence<HistoryPoint>? = null) = readHistory(historyQuery(range)) {
                historyChart(
                    range,
                    it.onEach { coroutine.ensureActive() },
                    selectedKey,
                    metrics,
                    gapThresholdMillis,
                    if (component != null && componentPoints != null) component to componentPoints
                    else null,
                )
            }
            if (component == null) batteryChart()
            else readPowerMonitorSeries(range, component.channel) {
                batteryChart(
                    historyComponentPoints(
                        component,
                        it.onEach { coroutine.ensureActive() },
                        gapThresholdMillis,
                    ),
                )
            }
        }
    }

    suspend fun componentChannels(range: HistoryRangeState): List<HistoryPowerMonitorChannel> =
        if (Build.VERSION.SDK_INT < 35) emptyList()
        else withContext(Dispatchers.IO) { database { powerMonitorChannels(range) } }

    suspend fun detailedCharts(
        range: HistoryRangeState,
        metrics: List<HistorySelection>,
        viewport: HistoryRangeState = range,
        pixelWidth: Int,
        gapThresholdMillis: Long? = chartGapMillis,
    ): Map<HistorySelection, DetailedHistoryChartModel> = withContext(Dispatchers.IO) {
        require(metrics.size in 1..2 && metrics.distinct().size == metrics.size)
        require(viewport.start >= range.start && viewport.end <= range.end)
        val coroutine = currentCoroutineContext()
        database {
            buildMap {
                val batteryMetrics = metrics.filterIsInstance<HistoryMetric>()
                val before = if (viewport.start > range.start) readHistory(
                    historyQuery(
                        HistoryRangeState(range.start, viewport.start),
                        ascending = false,
                        limit = 1,
                    ),
                ) { it.firstOrNull() } else null
                coroutine.ensureActive()
                if (batteryMetrics.isNotEmpty()) {
                    val after = if (viewport.end < range.end) readHistory(
                        historyQuery(HistoryRangeState(viewport.end, range.end), limit = 1),
                    ) { it.firstOrNull() } else null
                    coroutine.ensureActive()
                    readHistory(historyQuery(viewport)) { visible ->
                        putAll(
                            detailedHistoryCharts(
                                range,
                                viewport,
                                batteryMetrics,
                                pixelWidth,
                                sequence {
                                    before?.let { yield(it) }
                                    yieldAll(visible)
                                    after?.let { yield(it) }
                                }.onEach { coroutine.ensureActive() },
                                gapThresholdMillis,
                            ),
                        )
                    }
                }
                for (series in metrics.filterIsInstance<HistoryComponentSeries>()) {
                    val eventQuery = historyQuery(
                        viewport,
                        setOf(
                            "plugged_in",
                            "unplugged",
                            "boot_completed",
                            "not_charging",
                            "fully_charged",
                            "unknown",
                        ),
                    )
                    val chart = readPowerMonitorSeries(range, series.channel, viewport) { samples ->
                        readHistory(eventQuery) { events ->
                            detailedComponentChart(
                                range,
                                viewport,
                                series,
                                pixelWidth,
                                historyComponentPoints(
                                    series,
                                    samples.onEach { coroutine.ensureActive() },
                                    gapThresholdMillis,
                                ),
                                sequence {
                                    before?.let { yield(it) }
                                    yieldAll(events)
                                }.onEach { coroutine.ensureActive() },
                            )
                        }
                    }
                    put(series, chart)
                }
            }
        }
    }

    suspend fun detailedBounds(
        range: HistoryRangeState,
        metrics: List<HistorySelection>,
    ): Map<HistorySelection, DetailedHistoryBounds> = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        database {
            buildMap {
                val batteryMetrics = metrics.filterIsInstance<HistoryMetric>()
                if (batteryMetrics.isNotEmpty()) readHistory(historyQuery(range)) {
                    putAll(
                        detailedHistoryBounds(batteryMetrics, it.onEach { coroutine.ensureActive() }),
                    )
                }
                for (series in metrics.filterIsInstance<HistoryComponentSeries>()) {
                    put(
                        series,
                        readPowerMonitorSeries(range, series.channel) {
                            detailedComponentBounds(series, it.onEach { coroutine.ensureActive() })
                        },
                    )
                }
            }
        }
    }

    suspend fun historyRange(): HistoryRangeState? = withContext(Dispatchers.IO) {
        database { retainedHistoryRange(includeComponents = Build.VERSION.SDK_INT >= 35) }
    }

    suspend fun detailedSelection(key: HistoryKey, includeComponents: Boolean = false): HistoryRecord? =
        withContext(Dispatchers.IO) {
            database {
                val parent = readHistory(
                    HistoryQuery(
                        "SELECT $HISTORY_COLUMNS FROM logs WHERE _id = ? AND time = ?",
                        arrayOf(key.id.toString(), key.time.toString()),
                    ),
                ) { it.firstOrNull() }
                if (parent == null || !includeComponents) parent
                else parent.copy(
                    componentReadings = readPowerMonitorDetails(listOf(parent.id))[parent.id].orEmpty(),
                )
            }
        }

    suspend fun componentDetails(record: HistoryRecord): List<PowerMonitorObservation> =
        if (record.componentCount == 0) emptyList()
        else withContext(Dispatchers.IO) {
            database { readPowerMonitorDetails(listOf(record.id))[record.id].orEmpty() }
        }

    suspend fun page(
        range: HistoryRangeState,
        filters: Set<String>?,
        ascending: Boolean,
        anchor: HistoryKey?,
        backwards: Boolean = false,
        includeAnchor: Boolean = false,
        revealedId: Long? = null,
        revealOutsideRange: Boolean = false,
    ): List<HistoryRecord> = withContext(Dispatchers.IO) {
        database {
            readHistory(
                historyQuery(
                    range,
                    filters,
                    ascending != backwards,
                    anchor,
                    129,
                    includeAnchor,
                    revealedId,
                    revealOutsideRange,
                ),
                includeComponentCounts = true,
            ) { it.toList() }
        }
    }

    suspend fun hasRecordsBefore(
        range: HistoryRangeState,
        filters: Set<String>,
        ascending: Boolean,
        key: HistoryKey,
        revealedId: Long?,
        revealOutsideRange: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        database {
            readHistory(
                historyQuery(
                    range,
                    filters,
                    !ascending,
                    key,
                    1,
                    revealedId = revealedId,
                    revealOutsideRange = revealOutsideRange,
                ),
            ) {
                it.any()
            }
        }
    }

    suspend fun duration(record: HistoryRecord): Long? = withContext(Dispatchers.IO) {
        database { historyDuration(record) }
    }

    suspend fun deleteEntry(key: HistoryKey) = afterExport { deleteEntry(key) }

    suspend fun delete(range: HistoryRangeState?) = afterExport { deleteHistory(range) }

    private suspend fun afterExport(remove: LogDatabase.() -> Unit) = withContext(Dispatchers.IO) {
        check(AutoLogExporter.exportBeforeManualLogClearing(appContext)) {
            "Automatic export failed; history was retained"
        }
        database(remove)
    }

    private inline fun <T> database(block: LogDatabase.() -> T): T = LogDatabase(appContext).run {
        try {
            block()
        } finally {
            close()
        }
    }
}
