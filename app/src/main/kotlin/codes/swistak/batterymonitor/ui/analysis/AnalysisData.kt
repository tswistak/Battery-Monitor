/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.analysis

import android.content.Context
import codes.swistak.batterymonitor.analysis.AnalysisEnergy
import codes.swistak.batterymonitor.analysis.AppUsage
import codes.swistak.batterymonitor.analysis.EnergyReport
import codes.swistak.batterymonitor.analysis.NamedUsage
import codes.swistak.batterymonitor.analysis.ScreenReport
import codes.swistak.batterymonitor.analysis.ScreenUsage
import codes.swistak.batterymonitor.analysis.UsageRow
import codes.swistak.batterymonitor.analysis.powerReportConfigured
import codes.swistak.batterymonitor.analysis.resolveApps
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.MonitorEnergy
import codes.swistak.batterymonitor.ui.history.analysisRange
import java.time.ZoneId

internal enum class AppSort(val value: (UsageRow) -> Double?) {
    TIME({ it.duration?.toDouble() }),
    ENERGY({ it.power?.totalMah }),
    DRAIN({ it.deviceDrain }),
}

internal data class AnalysisData(
    val range: HistoryRangeState,
    val label: String,
    val screen: ScreenReport,
    val apps: List<NamedUsage>,
    val energy: EnergyReport?,
    val monitors: List<MonitorEnergy>,
    val recording: Boolean,
    val access: Boolean,
    val source: String?,
    val partial: Boolean,
    val energyGap: EnergyGap? = null,
    val energyStatus: AnalysisEnergy.Status? = null,
    private val nextEnergyCheck: Long? = null,
) {
    val appSorts = AppSort.entries.filter { sort -> apps.any { sort.value(it.row) != null } }
    private val rankings = appSorts.associateWith { sort -> apps.sortedByDescending { sort.value(it.row) } }

    fun sortedApps(sort: AppSort) = rankings[sort].orEmpty()

    fun needsEnergyCheck(now: Long) =
        nextEnergyCheck != null && now >= nextEnergyCheck && (label != "custom" || now <= range.end)
}

internal fun defaultLabel(range: HistoryRangeState?) = if (range == null) "session" else "custom"

internal fun selectedRange(start: Long, end: Long) = if (start < end) HistoryRangeState(start, end) else null

internal enum class EnergyGap { PERIOD, RECORDING, ACCESS, CHECKING, WAITING, UNAVAILABLE }

private const val SYSTEM_REFRESH_MS = 60_000L

private fun nextEnergyCheck(reading: AnalysisEnergy.Status?, configured: Boolean, refreshing: Boolean) =
    if (configured && !refreshing) (reading?.time ?: 0L) + SYSTEM_REFRESH_MS else null

private fun activeGap(
    start: Long,
    energy: EnergyReport?,
    reading: AnalysisEnergy.Status?,
    refreshing: Boolean,
): EnergyGap? = when {
    refreshing -> if (energy == null) EnergyGap.CHECKING else null

    reading == null -> if (energy == null) EnergyGap.UNAVAILABLE else null

    reading.time < start -> if (energy == null) EnergyGap.PERIOD else null

    reading.lastSuccess != reading.time -> EnergyGap.UNAVAILABLE

    // The last interval may straddle the start of this range. Its end is still a usable baseline.
    reading.estimate == null || energy == null -> EnergyGap.WAITING

    else -> null
}

internal fun loadAnalysis(
    context: Context,
    label: String,
    custom: HistoryRangeState?,
    now: Long,
    refreshing: Boolean,
): AnalysisData {
    val anchors = ScreenUsage.anchors(context, now)
    val zone = ZoneId.systemDefault()
    val period = analysisRange(label, anchors, now, zone) ?: custom
    val range = period ?: requireNotNull(analysisRange("today", anchors, now, zone))
    val start = range.start
    val end = minOf(range.end, now)
    val screen = ScreenUsage.report(context, start, end)
    val energy = AnalysisEnergy.report(context, start, end)
    val apps = AppUsage.intervals(context, start, end)
    val status = AppUsage.status(context)
    // A snapshot at the exact end can still close an interval. Don't use today's status for past ranges.
    val current = now in range.start..range.end
    val authorized = status?.takeIf { current && it.authorized(context) }
    val reading = authorized?.let { AnalysisEnergy.status(context, it.epoch) }
    val configured = authorized != null && powerReportConfigured(context)
    val gap = when {
        !current -> if (energy == null) EnergyGap.PERIOD else null
        authorized == null -> if (energy == null) EnergyGap.RECORDING else null
        !configured -> EnergyGap.ACCESS
        else -> activeGap(start, energy, reading, refreshing)
    }
    return AnalysisData(
        range, if (period == null) "today" else label, screen,
        resolveApps(context, apps, energy, screen), energy,
        AnalysisEnergy.monitors(context, start, end), (status?.epoch ?: 0L) > 0,
        AppUsage.hasAccess(context), status?.source, AppUsage.partial(context, start, end),
        gap, reading, nextEnergyCheck(reading, configured, refreshing),
    )
}
