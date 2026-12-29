/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.logs

import codes.swistak.batterymonitor.monitoring.BatteryCurrent
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageValidator
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.settings.SettingsContract
import java.time.LocalDate
import java.time.ZoneId

internal data class HistoryRangeState(val start: Long, val end: Long) {
    init {
        require(start in 0..<end)
    }

    val exportAfter: Long get() = start - 1
    val exportThrough: Long get() = if (end == Long.MAX_VALUE) end else end - 1
    val endOperator: String get() = if (end == Long.MAX_VALUE) "<=" else "<"

    fun contains(time: Long): Boolean = time >= start && (time < end || end == Long.MAX_VALUE)

    companion object {
        fun lastHours(hours: Int, now: Long = System.currentTimeMillis()) =
            HistoryRangeState((now + 1 - hours * 3_600_000L).coerceAtLeast(0), now + 1)

        fun days(first: LocalDate, last: LocalDate, zone: ZoneId): HistoryRangeState {
            require(!last.isBefore(first))
            return HistoryRangeState(
                first.atStartOfDay(zone).toInstant().toEpochMilli(),
                last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
            )
        }
    }
}

internal data class HistoryKey(val time: Long, val id: Long)
internal data class HistoryChanges(val revision: Long, val affectsRange: Boolean)

internal data class HistoryRecord(
    val id: Long,
    val record: LogRecord,
    val componentCount: Int = 0,
    val componentReadings: List<PowerMonitorObservation> = emptyList(),
) {
    val key get() = HistoryKey(record.time, id)
}

internal val historyFilterKeys = listOf(
    "plugged_in",
    "unplugged",
    "charging",
    "discharging",
    "not_charging",
    "fully_charged",
    "boot_completed",
    "unknown",
    "battery_measurement",
)

internal fun historyFilterKey(code: Int): String? {
    val decoded = LogDatabase.decodeStatus(code)
    if (decoded[2] == LogDatabase.STATUS_SAMPLE) return "battery_measurement"
    val status = decoded[0]
    return when {
        status == -1 -> "boot_completed"

        status == 5 -> "fully_charged"

        status == 4 -> "not_charging"

        status == 1 || status == 3 || status > 5 -> "unknown"

        status == 0 -> when (decoded[2]) {
            0 -> "unplugged"
            1 -> "discharging"
            else -> null
        }

        status == 2 -> when (decoded[2]) {
            0 -> "plugged_in"
            1 -> "charging"
            else -> null
        }

        else -> null
    }
}

internal fun historyExclusiveEnd(time: Long): Long = if (time == Long.MAX_VALUE) time else time + 1

internal fun historyEventCode(status: Int, previousStatus: Int? = null): Int? {
    val (current, source, age) = LogDatabase.decodeStatus(status)
    if (age != LogDatabase.STATUS_NEW) return null
    val before = previousStatus?.let { LogDatabase.decodeStatus(it) }
    return when (current) {
        LogDatabase.STATUS_BOOT_COMPLETED -> HistoryEvent.REBOOT

        BatteryInfo.STATUS_UNPLUGGED -> HistoryEvent.DISCONNECTED

        // Older versions also stored a NEW charging row when charging resumed on the same connection.
        BatteryInfo.STATUS_CHARGING -> {
            val resumed = before != null &&
                before[0] in BatteryInfo.STATUS_DISCHARGING..BatteryInfo.STATUS_FULLY_CHARGED &&
                BatteryInfo.isConnected(before[1]) && BatteryInfo.isConnected(source)
            if (resumed) null else HistoryEvent.CONNECTED
        }

        // A known power source after an unplug starts a session even before charging begins.
        else -> HistoryEvent.CONNECTED.takeIf {
            before?.get(0) == BatteryInfo.STATUS_UNPLUGGED && before[1] == BatteryInfo.PLUGGED_UNPLUGGED &&
                BatteryInfo.isConnected(source)
        }
    }
}

internal fun historyObservationValue(metric: HistoryMetric, record: LogRecord): Double? {
    if (record.status == LogDatabase.STATUS_BOOT_COMPLETED) return null
    if (metric == HistoryMetric.VOLTAGE &&
        record.voltage?.let(BatteryVoltageValidator::isValidBroadcastMillivolts) != true
    ) return null
    return metric.value(record)?.takeIf(Double::isFinite)
}

internal const val DEFAULT_CHART_GAP_THRESHOLD_MS = 20 * 60_000L

internal fun chartGapThresholdMillis(preference: String?): Long? =
    if (preference == SettingsContract.CHART_GAP_THRESHOLD_NEVER) null
    else SettingsContract.parseChartGapThresholdMinutes(preference)?.times(60_000L)
        ?: DEFAULT_CHART_GAP_THRESHOLD_MS

internal fun historyHasTimeGap(previousTime: Long?, time: Long, gapThresholdMillis: Long?): Boolean =
    gapThresholdMillis != null && previousTime != null && time - previousTime > gapThresholdMillis

internal enum class HistoryMetric : HistorySelection {
    LEVEL,
    TEMPERATURE,
    VOLTAGE,
    CURRENT,
    POWER,
    REMAINING_CHARGE,
    ;

    fun value(record: LogRecord): Double? = when (this) {
        LEVEL -> record.charge?.takeIf { it in 0..100 }?.toDouble()
        TEMPERATURE -> record.temperature?.div(10.0)
        VOLTAGE -> record.voltage?.div(1000.0)
        CURRENT -> record.currentMicroAmps?.div(1000.0)
        POWER -> BatteryCurrent.powerWatts(record.voltage, record.currentMicroAmps?.div(1000.0))
        REMAINING_CHARGE -> record.remainingChargeMicroampHours?.div(1000.0)
    }
}

internal data class HistoryPoint(
    val key: HistoryKey,
    val value: Double?,
    val segment: Long = 0,
    val sampleTime: Long = key.time,
)

internal data class HistoryEvent(val first: Long, val last: Long, val count: Long, val code: Int) {
    companion object {
        const val CONNECTED = 2
        const val DISCONNECTED = 0
        const val REBOOT = LogDatabase.STATUS_BOOT_COMPLETED

        private const val CONNECTED_INDEX = 0
        private const val DISCONNECTED_INDEX = 1
        private const val REBOOT_INDEX = 2
        const val TYPE_COUNT = 3

        fun indexFor(code: Int?): Int? = when (code) {
            CONNECTED -> CONNECTED_INDEX
            DISCONNECTED -> DISCONNECTED_INDEX
            REBOOT -> REBOOT_INDEX
            else -> null
        }
    }
}

internal data class HistorySeries(val points: List<HistoryPoint>, val min: Double?, val max: Double?)

internal data class HistoryChartModel(
    val range: HistoryRangeState,
    val count: Long,
    val series: Map<HistorySelection, HistorySeries>,
    val events: List<HistoryEvent>,
    val chargeWarning: Boolean = false,
)

internal fun historyChart(
    range: HistoryRangeState,
    records: Sequence<HistoryRecord>,
    selectedKey: HistoryKey? = null,
    metrics: Collection<HistoryMetric> = HistoryMetric.entries,
    gapThresholdMillis: Long? = DEFAULT_CHART_GAP_THRESHOLD_MS,
    component: Pair<HistoryComponentSeries, Sequence<HistoryPoint>>? = null,
): HistoryChartModel {
    class Bucket {
        var selected: HistoryPoint? = null

        var first: HistoryPoint? = null
        var last: HistoryPoint? = null
        var min: HistoryPoint? = null
        var max: HistoryPoint? = null
        var missing: HistoryPoint? = null
        val eventFirst = arrayOfNulls<HistoryPoint>(HistoryEvent.TYPE_COUNT)
        val eventLast = arrayOfNulls<HistoryPoint>(HistoryEvent.TYPE_COUNT)

        fun add(point: HistoryPoint, event: Int?) {
            if (event != null) {
                eventFirst[event] = eventFirst[event] ?: point
                eventLast[event] = point
            }
            if (point.value == null) {
                missing = missing ?: point
                return
            }
            first = first ?: point
            last = point
            if (min == null || point.value < min!!.value!!) min = point
            if (max == null || point.value > max!!.value!!) max = point
        }

        fun points() = (
            listOfNotNull(
                first,
                min,
                max,
                last,
                missing,
                selected,
            ) + eventFirst.filterNotNull() + eventLast.filterNotNull()
            ).distinctBy { it.key }
    }

    val buckets = buildMap<HistorySelection, Array<Bucket>> {
        for (metric in metrics) put(metric, Array(42) { Bucket() })
        component?.first?.let { put(it, Array(42) { Bucket() }) }
    }

    fun bucketIndex(time: Long): Int =
        (((time - range.start).toDouble() / (range.end - range.start)) * 42).toInt().coerceIn(0, 41)

    val events = mutableMapOf<Pair<Int, Int>, HistoryEvent>()
    val segments = LongArray(HistoryMetric.entries.size)
    var count = 0L
    var chargeWarning = false
    var previousTime: Long? = null
    var previousStatus: Int? = null
    for (entry in records) {
        val record = entry.record
        if (!range.contains(record.time)) continue
        val timeGap = historyHasTimeGap(previousTime, record.time, gapThresholdMillis)
        previousTime = record.time
        count++
        if (record.chargeWarning && record.remainingChargeMicroampHours != null) chargeWarning = true
        val bucket = bucketIndex(record.time)
        val eventCode = historyEventCode(record.status, previousStatus)
        previousStatus = record.status
        val event = HistoryEvent.indexFor(eventCode)
        val key = entry.key
        for ((metric, metricBuckets) in buckets) {
            if (metric !is HistoryMetric) continue
            val value = historyObservationValue(metric, record)
            if (value == null || timeGap) segments[metric.ordinal]++
            val point = HistoryPoint(key, value, segments[metric.ordinal])
            metricBuckets[bucket].apply {
                add(point, event)
                if (key == selectedKey) selected = point
            }
        }
        if (eventCode != null) {
            val key = bucket to eventCode
            val old = events[key]
            events[key] = HistoryEvent(
                old?.first ?: record.time,
                record.time,
                (old?.count ?: 0) + 1,
                eventCode,
            )
        }
    }
    if (component != null) {
        val componentBuckets = buckets.getValue(component.first)
        for (point in component.second) {
            if (!range.contains(point.sampleTime)) continue
            componentBuckets[bucketIndex(point.sampleTime)].apply {
                add(point, event = null)
                if (point.key == selectedKey) selected = point
            }
        }
    }
    return HistoryChartModel(
        range,
        count,
        buckets.mapValues { (_, values) ->
            val points =
                values.flatMap { it.points() }.sortedWith(compareBy({ it.sampleTime }, { it.key.id }))
            HistorySeries(
                points,
                points.mapNotNull { it.value }.minOrNull(),
                points.mapNotNull { it.value }.maxOrNull(),
            )
        },
        events.values.sortedBy { it.first },
        chargeWarning,
    )
}

internal const val HISTORY_COLUMNS = "_id, status, charge, time, temperature, voltage, current, " +
    "remaining_charge_uah, charge_warning, charge_session, current_source, current_multiplier, " +
    "current_multiplier_auto"

internal data class HistoryQuery(val sql: String, val args: Array<String>) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as HistoryQuery

        if (sql != other.sql) return false
        if (!args.contentEquals(other.args)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = sql.hashCode()
        result = 31 * result + args.contentHashCode()
        return result
    }
}

internal fun historyQuery(
    range: HistoryRangeState,
    filters: Set<String>? = null,
    ascending: Boolean = true,
    anchor: HistoryKey? = null,
    limit: Int? = null,
    includeAnchor: Boolean = false,
    revealedId: Long? = null,
    revealOutsideRange: Boolean = false,
): HistoryQuery {
    val clauses = listOf(
        "(status >= 0 AND status % 10 = 2 AND status < 100)",
        "(status >= 0 AND status % 10 = 0 AND status < 100)",
        "(status >= 100 AND status < 200 AND status % 10 = 2)",
        "(status >= 100 AND status < 200 AND status % 10 = 0)",
        "(status >= 0 AND status < 200 AND status % 10 = 4)",
        "(status >= 0 AND status < 200 AND status % 10 = 5)",
        "status = -1",
        "(status >= 0 AND status < 200 AND (status % 10 IN (1,3,6,7,8,9)))",
        "(status >= 200 AND status < 300)",
    )
    val selected =
        historyFilterKeys.indices.filter { filters?.contains(historyFilterKeys[it]) == true }
            .map { clauses[it] }
    val args = mutableListOf(range.start.toString(), range.end.toString())
    val timeCondition = "time >= ? AND time ${range.endOperator} ?"
    val where = if (revealOutsideRange && revealedId != null) {
        args += revealedId.toString()
        mutableListOf("(($timeCondition) OR _id = ?)")
    } else mutableListOf(timeCondition)
    if (filters != null) {
        val selection = selected.joinToString(" OR ").ifEmpty { "0" }
        where += if (revealedId == null) "($selection)" else "($selection OR _id = ?)"
        revealedId?.let { args += it.toString() }
    }
    if (anchor != null) {
        val op = if (ascending) ">" else "<"
        val idOp = if (includeAnchor) "$op=" else op
        where += "(time $op ? OR (time = ? AND _id $idOp ?))"
        args += listOf(anchor.time.toString(), anchor.time.toString(), anchor.id.toString())
    }
    val order = if (ascending) "ASC" else "DESC"
    require(limit == null || limit in 1..129)
    return HistoryQuery(
        "SELECT $HISTORY_COLUMNS FROM logs WHERE ${where.joinToString(" AND ")} " +
            "ORDER BY time $order, _id $order" + (limit?.let { " LIMIT $it" } ?: ""),
        args.toTypedArray(),
    )
}
