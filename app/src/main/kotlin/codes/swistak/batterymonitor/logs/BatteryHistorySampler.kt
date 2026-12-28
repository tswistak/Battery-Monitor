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

import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBaseline
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation

internal const val HISTORY_SAMPLE_INTERVAL_MS = 120_000L
internal const val HISTORY_MAINTENANCE_INTERVAL_MS = 3_600_000L

internal class BatteryHistorySampler(lastRecordedElapsed: Long? = null) {
    @Volatile
    var lastRecordedElapsed: Long? = lastRecordedElapsed
        private set

    fun statusAge(previous: LogRecord?, observation: LogRecord, elapsed: Long, newStatus: Boolean = false): Int? {
        val before = previous?.let { LogDatabase.decodeStatus(it.status) }
        val current = LogDatabase.decodeStatus(observation.status)
        val changed = before == null || before[0] != current[0] || before[1] != current[1]
        val levelChanged = previous?.charge != observation.charge
        return when {
            changed || (newStatus && levelChanged) -> eventAge(before, current)

            levelChanged -> LogDatabase.STATUS_OLD

            lastRecordedElapsed == null ||
                elapsed - lastRecordedElapsed!! !in 0..<HISTORY_SAMPLE_INTERVAL_MS -> LogDatabase.STATUS_SAMPLE

            else -> null
        }
    }

    // NEW + CHARGING is the legacy physical connection event. A resume is still an immediate charging row.
    private fun eventAge(before: IntArray?, current: IntArray): Int {
        if (current[0] != BatteryInfo.STATUS_CHARGING) return LogDatabase.STATUS_NEW
        val started = before == null || before[1] == BatteryInfo.PLUGGED_UNPLUGGED
        return if (started && BatteryInfo.isConnected(current[1])) LogDatabase.STATUS_NEW else LogDatabase.STATUS_OLD
    }

    fun inserted(elapsed: Long) {
        lastRecordedElapsed = elapsed
    }

    fun powerMonitorReadings(
        batch: PowerMonitorBatch,
        segmentPrefix: String,
        preceding: (String, Collection<PowerMonitorChannel>) -> List<PowerMonitorObservation>,
    ): List<PowerMonitorObservation> {
        if (batch.samples.isEmpty()) return emptyList()
        val previous = preceding(segmentPrefix, batch.samples.map { it.channel })
        return PowerMonitorBaseline(previous, segmentPrefix).preview(batch)
    }

    fun nextUpdateDelay(elapsed: Long, observedElapsed: Long = elapsed): Long {
        val lastRecorded = lastRecordedElapsed ?: return HISTORY_SAMPLE_INTERVAL_MS
        val sinceLastRecord = elapsed - lastRecorded
        return when {
            sinceLastRecord in 0..<HISTORY_SAMPLE_INTERVAL_MS -> HISTORY_SAMPLE_INTERVAL_MS - sinceLastRecord

            sinceLastRecord >= HISTORY_SAMPLE_INTERVAL_MS &&
                observedElapsed - lastRecorded in 0..<HISTORY_SAMPLE_INTERVAL_MS -> 1L

            else -> HISTORY_SAMPLE_INTERVAL_MS
        }
    }

    companion object {
        fun restoreElapsed(savedElapsed: Long, savedBoot: Int, boot: Int, elapsed: Long): Long? =
            savedElapsed.takeIf { boot >= 0 && savedBoot == boot && it in 0..elapsed }
    }
}

internal fun maintainHistory(
    maxAgeHours: Int,
    hasExpired: (Int) -> Boolean,
    export: () -> Boolean,
    prune: (Int) -> Unit,
) {
    if (maxAgeHours >= 0 && hasExpired(maxAgeHours) && export()) prune(maxAgeHours)
}
