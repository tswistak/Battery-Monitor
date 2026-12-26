/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.monitoring

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import codes.swistak.batterymonitor.analysis.AnalysisEnergy
import codes.swistak.batterymonitor.analysis.AppUsage
import codes.swistak.batterymonitor.analysis.ScreenReading
import codes.swistak.batterymonitor.analysis.ScreenUsage
import codes.swistak.batterymonitor.logs.HISTORY_SAMPLE_INTERVAL_MS
import java.util.concurrent.Executor

internal class ScreenUsageRecorder(
    private val context: Context,
    private val writes: Executor,
    private val collection: Executor,
) {
    private val power = context.getSystemService(PowerManager::class.java)
    private var last: ScreenReading? = null
    private var lastCollection: Long? = null

    fun observe(battery: Intent?, at: BatteryMeasurementTime, interactive: Boolean? = null) {
        val reading = read(battery, at, interactive)
        if (reading == null) {
            last?.let { persist(it, it, true) }
            last = null
            return
        }
        val previous = last
        val boundary = previous?.plugged != reading.plugged
        if (boundary || lastCollection?.let { reading.elapsed - it >= COLLECTION_INTERVAL_MS } != false) {
            lastCollection = reading.elapsed
            collection.execute {
                // Both readers check consent before querying any app-specific data.
                runCatching { AnalysisEnergy.collect(context, at.wallMillis) }
                    .onFailure { Log.w(TAG, "Power report unavailable", it) }
                runCatching { AppUsage.collect(context, at.wallMillis) }
                    .onFailure { Log.w(TAG, "Activity report unavailable", it) }
                notifyAnalysis()
            }
        }
        if (previous != null && !boundary && reading.repeats(previous)) return
        last = reading
        persist(previous, reading, false)
    }

    private fun read(battery: Intent?, at: BatteryMeasurementTime, interactive: Boolean?): ScreenReading? {
        val elapsed = at.elapsedMillis
        val on = interactive ?: power?.isInteractive
        if (battery == null || elapsed == null || on == null) return null
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 0)
        val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        return if (scale > 0 && level in 0..scale && plugged >= 0) {
            ScreenReading(at.wallMillis, elapsed, on, plugged != 0, (level * FULL_BATTERY / scale).toInt())
        } else null
    }

    private fun ScreenReading.repeats(previous: ScreenReading): Boolean {
        val unchanged = previous.on == on && previous.level == level
        return unchanged && follows(previous) && elapsed - previous.elapsed < HISTORY_SAMPLE_INTERVAL_MS
    }

    fun stop(now: BatteryMeasurementTime = BatteryMeasurementTime.now()) {
        val previous = last ?: return
        last = null
        val end = previous.copy(
            time = now.wallMillis,
            elapsed = now.elapsedMillis ?: previous.elapsed,
            measured = false,
        )
        persist(previous, end, true)
    }

    private fun persist(previous: ScreenReading?, reading: ScreenReading, stop: Boolean) {
        writes.execute {
            runCatching { ScreenUsage.record(context, previous, reading, stop) }
                .onSuccess { notifyAnalysis() }
                .onFailure { Log.w(TAG, "Could not record screen usage", it) }
        }
    }

    // Both queues write independently. Notify only after each write, without sharing any readings.
    private fun notifyAnalysis() {
        runCatching { context.sendBroadcast(Intent(ACTION_ANALYSIS_CHANGED).setPackage(context.packageName)) }
            .onFailure { Log.w(TAG, "Could not notify analysis screen", it) }
    }

    companion object {
        const val ACTION_ANALYSIS_CHANGED = "codes.swistak.batterymonitor.ANALYSIS_CHANGED"

        private const val FULL_BATTERY = 100L
        private const val TAG = "ScreenUsageRecorder"
        private const val COLLECTION_INTERVAL_MS = 15 * 60_000L
    }
}
