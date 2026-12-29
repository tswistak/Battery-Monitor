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
package codes.swistak.batterymonitor.monitoring.charge

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.util.Log
import codes.swistak.batterymonitor.logs.AutoLogExportProvider
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.settings.monitoringSettings
import codes.swistak.batterymonitor.widgets.WidgetConfigurationStore
import codes.swistak.batterymonitor.widgets.WidgetFamily

internal class ChargeMonitor(private val context: Context, private val mark: (String) -> Boolean) {
    private val preferences = context.monitoringSettings()
    private val detector = ChargeTrendDetector()
    private var generation = preferences.getString(ChargeSettings.GENERATION, null)
    private var pending: Bundle? = null
    private var lastEncoding: String? = null
    private var policy = ChargePolicy()
    private var logged = false

    private var pendingMarks = ChargeSettings.read(preferences).let { state ->
        listOfNotNull(state.firstFrozen.takeIf { state.evidence?.trend == ChargeTrend.FROZEN }, state.evidence?.id)
    }

    fun observe(record: LogRecord, source: String?, elapsed: Long, measured: Long?, logging: Boolean): LogRecord {
        retryPending()
        val uah = record.remainingChargeMicroampHours
        if (uah == null || source.isNullOrBlank()) {
            detector.reset()
            return record
        }
        if (detector.source != null && detector.source != source) detector.reset()
        val point = record.charge?.let { ChargePoint(it, uah, record.time) }
        val session = if (point != null && measured != null) {
            sample(point, source, record.status, elapsed, measured)
        } else null
        val suspect = assess(source, session, logging)
        val warning = suspect || (policy.unreliable && policy.source == source)
        return record.copy(
            chargeSession = detector.sessionId.takeIf { !warning && detector.source == source },
            chargeWarning = warning,
        )
    }

    private fun assess(source: String, session: ChargeSession?, logging: Boolean): Boolean {
        val frozen = session?.trend == ChargeTrend.FROZEN
        val sameGauge = frozen && policy.source == source
        val prior = policy.firstFrozen.takeIf { sameGauge && !policy.unreliable }
        val confirmed = sameGauge && (policy.firstFrozen != null || policy.evidence?.trend == ChargeTrend.FROZEN)
        val suspect = session?.trend == ChargeTrend.SUSPECT || confirmed
        val progress = session?.trend == ChargeTrend.CONSISTENT && !policy.consistent
        val publishSession = suspect || frozen || progress
        if (source != policy.source || publishSession) publish(source, session, suspect)
        if (suspect) pendingMarks = listOfNotNull(prior, session.id)
        markHistory(logging)
        return suspect
    }

    private fun markHistory(logging: Boolean) {
        logged = logged || logging
        if (logged && pendingMarks.isNotEmpty()) pendingMarks = pendingMarks.filterNot(mark)
    }

    private fun sample(
        point: ChargePoint,
        source: String,
        encodedStatus: Int,
        elapsed: Long,
        measured: Long,
    ): ChargeSession? {
        val (status, plugged) = LogDatabase.decodeStatus(encodedStatus)
        if (plugged == BatteryInfo.PLUGGED_UNKNOWN) return null
        return detector.observe(
            ChargeSample(point, source, plugged != 0, status == BatteryInfo.STATUS_CHARGING, elapsed, measured),
        )
    }

    private fun retryPending() {
        val currentGeneration = preferences.getString(ChargeSettings.GENERATION, null)
        if (generation != currentGeneration) {
            detector.reset()
            pending = null
            pendingMarks = emptyList()
            generation = currentGeneration
        }
        pending?.let { if (AutoLogExportProvider.transition(context, it)) pending = null }
        refresh()
    }

    private fun publish(source: String, session: ChargeSession?, suspect: Boolean) {
        if (pending != null && session == null) return
        val request = Bundle().apply {
            putString("source", source)
            putString("generation", generation)
            if (session != null && session.trend != ChargeTrend.INSUFFICIENT_DATA) {
                putString("session", ChargeCodec.session(session).toString())
            }
            if (suspect) putIntArray("widgets", affectedWidgets())
        }
        if (!AutoLogExportProvider.transition(context, request)) {
            pending = request
            Log.w("ChargeMonitor", "Will retry charge assessment on the next observation")
        }
        refresh()
    }

    private fun refresh() {
        val encoded = preferences.getString(ChargeSettings.KEY, null)
        if (lastEncoding != encoded) {
            policy = ChargeSettings.read(preferences)
            lastEncoding = encoded
        }
    }

    private fun affectedWidgets(): IntArray {
        val manager = AppWidgetManager.getInstance(context)
        val store = WidgetConfigurationStore(context)
        return listOf(WidgetFamily.STATUS, WidgetFamily.MEASUREMENTS).flatMap { family ->
            manager.getAppWidgetIds(ComponentName(context.packageName, family.providerName))
                .filter { store.load(it, family).selectsCharge(family) }
        }.toIntArray()
    }
}
