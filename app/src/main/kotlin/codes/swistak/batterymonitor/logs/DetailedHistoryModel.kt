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
package codes.swistak.batterymonitor.logs

import kotlin.math.roundToLong

internal data class DetailedHistoryEvent(val key: HistoryKey, val last: Long, val count: Long, val code: Int)

internal data class DetailedHistoryBounds(val count: Long, val min: Double?, val max: Double?)

internal data class DetailedHistoryChartModel(
    val range: HistoryRangeState,
    val viewport: HistoryRangeState,
    val metric: HistorySelection,
    val count: Long,
    val points: List<HistoryPoint>,
    val events: List<DetailedHistoryEvent>,
    val min: Double?,
    val max: Double?,
    val raw: Boolean,
    val chargeWarning: Boolean = false,
)

internal fun detailedHistoryCoordinateRange(range: HistoryRangeState, viewport: HistoryRangeState): HistoryRangeState {
    require(viewport.start >= range.start && viewport.end <= range.end)
    val span = viewport.end - viewport.start
    val padding = if (span > Long.MAX_VALUE / 2) Long.MAX_VALUE else span * 2
    val before = minOf(padding, viewport.start - range.start)
    val after = minOf(padding, range.end - viewport.end)
    // A nearby origin keeps float chart coordinates precise when inspecting decades of history.
    return HistoryRangeState(viewport.start - before, viewport.end + after)
}

internal class DetailedHistoryTimeAxis(private val range: HistoryRangeState) {
    fun x(time: Long): Float = ((time - range.start).toDouble() / 1000.0).toFloat()

    // Selected observations keep their original HistoryKey; this inverse is only for the viewport.
    fun time(x: Float): Long {
        if (!x.isFinite()) return range.start
        val offset = (x.toDouble() * 1000.0).coerceIn(0.0, (range.end - range.start).toDouble())
        return range.start + offset.roundToLong().coerceAtMost(range.end - range.start)
    }
}

internal fun detailedHistoryBounds(
    metrics: List<HistoryMetric>,
    records: Sequence<HistoryRecord>,
): Map<HistoryMetric, DetailedHistoryBounds> {
    require(metrics.size in 1..2 && metrics.distinct().size == metrics.size)
    val minima = arrayOfNulls<Double>(metrics.size)
    val maxima = arrayOfNulls<Double>(metrics.size)
    var count = 0L
    for ((_, record) in records) {
        count++
        metrics.forEachIndexed { index, metric ->
            historyObservationValue(metric, record)?.let { value ->
                minima[index] = minima[index]?.let { minOf(it, value) } ?: value
                maxima[index] = maxima[index]?.let { maxOf(it, value) } ?: value
            }
        }
    }
    return metrics.withIndex().associate { (index, metric) ->
        metric to DetailedHistoryBounds(count, minima[index], maxima[index])
    }
}

internal fun detailedHistoryCharts(
    range: HistoryRangeState,
    viewport: HistoryRangeState,
    metrics: List<HistoryMetric>,
    pixelWidth: Int,
    records: Sequence<HistoryRecord>,
    gapThresholdMillis: Long? = DEFAULT_CHART_GAP_THRESHOLD_MS,
): Map<HistoryMetric, DetailedHistoryChartModel> {
    require(viewport.start >= range.start && viewport.end <= range.end)
    require(metrics.size in 1..2 && metrics.distinct().size == metrics.size)
    val reducers = metrics.associateWith {
        DetailedHistoryReducer(range, viewport, it, pixelWidth, gapThresholdMillis)
    }
    for (entry in records) {
        if (range.contains(entry.record.time)) reducers.values.forEach { it.add(entry) }
    }
    return reducers.mapValues { (_, reducer) -> reducer.model() }
}

internal fun detailedComponentChart(
    range: HistoryRangeState,
    viewport: HistoryRangeState,
    series: HistoryComponentSeries,
    pixelWidth: Int,
    points: Sequence<HistoryPoint>,
    events: Sequence<HistoryRecord>,
): DetailedHistoryChartModel {
    val reducer = DetailedHistoryReducer(range, viewport, series, pixelWidth, null)
    points.forEach { reducer.addPoint(it, null) }
    var previousStatus: Int? = null
    for (event in events) {
        historyEventCode(event.record.status, previousStatus)?.let { reducer.addEvent(event.key, it) }
        previousStatus = event.record.status
    }
    return reducer.model()
}

internal fun detailedComponentBounds(
    series: HistoryComponentSeries,
    samples: Sequence<HistoryPowerMonitorSample>,
): DetailedHistoryBounds {
    var count = 0L
    var min: Double? = null
    var max: Double? = null
    for ((_, observation) in samples) {
        val value = series.quantity.value(observation) ?: continue
        count++
        min = min?.let { minOf(it, value) } ?: value
        max = max?.let { maxOf(it, value) } ?: value
    }
    return DetailedHistoryBounds(count, min, max)
}

private class DetailedHistoryReducer(
    private val range: HistoryRangeState,
    private val viewport: HistoryRangeState,
    private val metric: HistorySelection,
    pixelWidth: Int,
    private val gapThresholdMillis: Long?,
) {
    private val width = pixelWidth.coerceIn(1, 4096)
    private val bucketCount = (width / 3).coerceAtLeast(1)
    private val rawLimit = maxOf(256, width * 2)

    class Bucket {
        var first: HistoryPoint? = null
        var last: HistoryPoint? = null
        var minimum: HistoryPoint? = null
        var maximum: HistoryPoint? = null
        var missing: HistoryPoint? = null
        val eventFirst = arrayOfNulls<HistoryPoint>(HistoryEvent.TYPE_COUNT)
        val eventLast = arrayOfNulls<HistoryPoint>(HistoryEvent.TYPE_COUNT)
        val beforeEventFirst = arrayOfNulls<HistoryPoint>(HistoryEvent.TYPE_COUNT)
        val beforeEventLast = arrayOfNulls<HistoryPoint>(HistoryEvent.TYPE_COUNT)

        fun add(point: HistoryPoint, event: Int?, previous: HistoryPoint?) {
            first = first ?: point
            last = point
            if (event != null) {
                if (eventFirst[event] == null) {
                    eventFirst[event] = point
                    beforeEventFirst[event] = previous
                }
                eventLast[event] = point
                beforeEventLast[event] = previous
            }
            val value = point.value
            if (value == null) {
                missing = missing ?: point
            } else {
                if (minimum == null || value < minimum!!.value!!) minimum = point
                if (maximum == null || value > maximum!!.value!!) maximum = point
            }
        }

        fun points() = listOfNotNull(
            first,
            minimum,
            maximum,
            last,
            missing,
        ) + eventFirst.filterNotNull() + eventLast.filterNotNull() + beforeEventFirst.filterNotNull() +
            beforeEventLast.filterNotNull()
    }

    private val buckets = Array(bucketCount) { Bucket() }
    private val events = mutableMapOf<Pair<Int, Int>, DetailedHistoryEvent>()
    private val observations = ArrayList<HistoryPoint>(rawLimit + 2)
    private var raw = true

    private var chargeWarning = false

    private var count = 0L
    private var minimum: Double? = null
    private var maximum: Double? = null
    private var segment = 0L
    private var previous: HistoryPoint? = null

    private var previousStatus: Int? = null

    fun add(entry: HistoryRecord) {
        val record = entry.record
        val value = historyObservationValue(metric as HistoryMetric, record)
        val affected = metric == HistoryMetric.REMAINING_CHARGE && value != null && record.chargeWarning
        if (affected &&
            viewport.contains(record.time)
        ) {
            chargeWarning = true
        }
        if (value == null || historyHasTimeGap(
                previous?.sampleTime,
                record.time,
                gapThresholdMillis,
            )
        ) segment++
        addPoint(HistoryPoint(entry.key, value, segment), historyEventCode(record.status, previousStatus))
        previousStatus = record.status
    }

    private fun bucketIndex(time: Long): Int =
        (((time - viewport.start).toDouble() / (viewport.end - viewport.start)) * bucketCount).toInt()
            .coerceIn(0, bucketCount - 1)

    fun addEvent(key: HistoryKey, code: Int) {
        if (!viewport.contains(key.time)) return
        val bucket = bucketIndex(key.time) to code
        val old = events[bucket]
        events[bucket] = DetailedHistoryEvent(
            old?.key ?: key,
            key.time,
            (old?.count ?: 0) + 1,
            code,
        )
    }

    fun addPoint(point: HistoryPoint, eventCode: Int?) {
        val visible = viewport.contains(point.sampleTime)
        val value = point.value
        buckets[bucketIndex(point.sampleTime)].add(
            point,
            HistoryEvent.indexFor(eventCode),
            previous,
        )
        if (raw) {
            observations += point
            if (observations.size > rawLimit + 2) {
                observations.clear()
                raw = false
            }
        }
        if (visible) {
            count++
            if (value != null) {
                minimum = minimum?.let { minOf(it, value) } ?: value
                maximum = maximum?.let { maxOf(it, value) } ?: value
            }
            if (eventCode != null) addEvent(point.key, eventCode)
        }
        previous = point
    }

    fun model(): DetailedHistoryChartModel {
        val points =
            if (raw) observations else buckets.flatMap { it.points() }.distinctBy { it.key }
                .sortedWith(compareBy({ it.sampleTime }, { it.key.id }))
        return DetailedHistoryChartModel(
            range, viewport, metric, count, points,
            events.values.sortedWith(
                compareBy({ it.key.time }, { it.key.id }),
            ),
            minimum, maximum, raw, chargeWarning,
        )
    }
}
