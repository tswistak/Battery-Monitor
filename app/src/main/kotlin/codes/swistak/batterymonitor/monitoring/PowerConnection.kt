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
package codes.swistak.batterymonitor.monitoring

import android.content.SharedPreferences
import android.os.Bundle
import codes.swistak.batterymonitor.logs.BatteryHistorySampler
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogRecord

internal data class PowerConnection(val elapsedMillis: Long, val percent: Int, val observedOnly: Boolean) {
    fun writeTo(bundle: Bundle) {
        bundle.putLong(START, elapsedMillis)
        bundle.putInt(PERCENT, percent)
        bundle.putBoolean(OBSERVED, observedOnly)
    }

    fun persist(editor: SharedPreferences.Editor) {
        editor.putLong(START, elapsedMillis).putInt(PERCENT, percent).putBoolean(OBSERVED, observedOnly)
    }

    companion object {
        private const val START = "connection_start_elapsed"
        private const val PERCENT = "connection_start_percent"
        private const val OBSERVED = "connection_observed_only"

        fun clear(editor: SharedPreferences.Editor) {
            editor.remove(START).remove(PERCENT).remove(OBSERVED)
        }

        fun fromBundle(bundle: Bundle): PowerConnection? = PowerConnection(
            bundle.getLong(START, -1L),
            bundle.getInt(PERCENT, -1),
            bundle.getBoolean(OBSERVED, true),
        ).takeIf { it.elapsedMillis >= 0 && it.percent in 0..BatteryInfo.FULL_PERCENT }

        fun restore(values: Map<String, *>, elapsed: Long): PowerConnection? {
            val start = values[START] as? Long ?: -1L
            val percent = values[PERCENT] as? Int ?: -1
            val observed = values[OBSERVED] as? Boolean ?: return null
            return PowerConnection(start, percent, observed)
                .takeIf { start in 0..elapsed && percent in 0..BatteryInfo.FULL_PERCENT }
        }
    }
}

internal class BatterySessions {
    private var initialized = false
    private var unplugged = false
    private var connected: PowerConnection? = null

    private var lookupTime: BatteryMeasurementTime? = null
    var recoveredUnplug: LogRecord? = null

    // Only the first reading may need the pre-upgrade history. A deliberate stop invalidates BOOT.
    fun unplugLookup(
        at: BatteryMeasurementTime,
        boot: Int,
        preferences: SharedPreferences,
    ): ((LogDatabase) -> LogRecord?)? {
        if (initialized || lookupTime != null) return null
        lookupTime = at
        val values = preferences.all
        val elapsed = at.elapsedMillis
        val sample = elapsed?.let { historySample(values, boot, it) }
        // 2.2.4 removed BOOT on an explicit stop but retained the elapsed time.
        val sameBoot = values[BOOT] == boot || isLegacy(values)
        val lastSource = values[BatteryInfo.KEY_LAST_PLUGGED] ?: BatteryInfo.PLUGGED_UNPLUGGED
        val eligible = sameBoot && BatteryInfo.KEY_STATUS_OBSERVED_ONLY !in values &&
            lastSource == BatteryInfo.PLUGGED_UNPLUGGED
        return if (eligible && sample != null) {
            val bootTime = at.wallMillis - elapsed
            { database -> database.recoverUnplug(at.wallMillis, bootTime, bootTime + sample) }
        } else null
    }

    fun observe(
        info: BatteryInfo,
        elapsed: Long,
        wall: Long,
        boot: Int,
        preferences: SharedPreferences,
        editor: SharedPreferences.Editor,
    ) {
        if (!initialized) {
            restore(info, elapsed, wall, boot, preferences.all, editor)
            if (lookupTime == BatteryMeasurementTime(wall, elapsed)) {
                recoveredUnplug?.let { restoreUnplug(info, it, elapsed, wall, editor) }
            }
            recoveredUnplug = null
            lookupTime = null
        }
        if (info.lastStatusElapsedMillis == null || info.lastStatus != info.status) {
            val unverifiedUnplug = info.status == BatteryInfo.STATUS_UNPLUGGED &&
                !BatteryInfo.isConnected(info.lastPlugged)
            info.statusObservedOnly = !initialized || unverifiedUnplug
        }
        initialized = true
        when {
            info.plugged == BatteryInfo.PLUGGED_UNPLUGGED -> {
                if (connected != null) PowerConnection.clear(editor)
                connected = null
                unplugged = true
            }

            BatteryInfo.isConnected(info.plugged) -> {
                if (connected == null && info.hasValidLevel && elapsed >= 0) {
                    connected = PowerConnection(elapsed, info.percent, observedOnly = !unplugged)
                    connected?.persist(editor)
                }
                unplugged = false
            }
        }
        info.connection = connected?.takeIf { BatteryInfo.isConnected(info.plugged) }
    }

    private fun restore(
        info: BatteryInfo,
        elapsed: Long,
        wall: Long,
        boot: Int,
        values: Map<String, *>,
        editor: SharedPreferences.Editor,
    ) {
        info.lastStatusElapsedMillis = null
        if (boot >= 0 && values[BOOT] == boot) {
            connected = PowerConnection.restore(values, elapsed)
            info.restoreStatus(values, elapsed)
        } else if (isLegacy(values)) {
            val start = legacyStatusStart(values, boot, elapsed, wall)
            val sameStatus = values[BatteryInfo.KEY_LAST_STATUS] == info.status &&
                values[BatteryInfo.KEY_LAST_PLUGGED] == info.plugged
            if (start != null && sameStatus) {
                info.restoreStatus(values, elapsed, start)
                info.lastStatusElapsedMillis?.let {
                    editor.putLong(BatteryInfo.KEY_STATUS_ELAPSED, it)
                    editor.putBoolean(BatteryInfo.KEY_STATUS_OBSERVED_ONLY, false)
                }
            }
        }
        if (connected == null) PowerConnection.clear(editor)
        editor.putInt(BOOT, boot)
    }

    private fun isLegacy(values: Map<String, *>) = BOOT !in values && BatteryInfo.KEY_STATUS_ELAPSED !in values

    private fun restoreUnplug(
        info: BatteryInfo,
        record: LogRecord,
        elapsed: Long,
        wall: Long,
        editor: SharedPreferences.Editor,
    ) {
        val verified = info.lastStatusElapsedMillis != null && !info.statusObservedOnly
        if (verified || info.plugged != BatteryInfo.PLUGGED_UNPLUGGED || !info.hasValidLevel) return
        val start = elapsed - (wall - record.time)
        val percent = checkNotNull(record.charge)
        info.lastStatusElapsedMillis = start
        info.lastStatusCtm = record.time
        info.lastStatus = BatteryInfo.STATUS_UNPLUGGED
        info.lastPlugged = BatteryInfo.PLUGGED_UNPLUGGED
        info.lastPercent = percent
        info.statusObservedOnly = false
        editor.putLong(BatteryInfo.KEY_STATUS_ELAPSED, start)
            .putLong(BatteryInfo.KEY_LAST_STATUS_CTM, record.time)
            .putInt(BatteryInfo.KEY_LAST_STATUS, info.lastStatus)
            .putInt(BatteryInfo.KEY_LAST_PLUGGED, info.lastPlugged)
            .putInt(BatteryInfo.KEY_LAST_PERCENT, percent)
            .putBoolean(BatteryInfo.KEY_STATUS_OBSERVED_ONLY, false)
    }

    private fun historySample(values: Map<String, *>, boot: Int, elapsed: Long) = BatteryHistorySampler.restoreElapsed(
        values["history_sample_elapsed"] as? Long ?: -1L,
        values["history_sample_boot"] as? Int ?: -1,
        boot,
        elapsed,
    )

    // Before 2.2.4 the status had only a wall time. A later history sample anchors it to this boot.
    private fun legacyStatusStart(values: Map<String, *>, boot: Int, elapsed: Long, wall: Long): Long? {
        val sample = historySample(values, boot, elapsed) ?: return null
        val since = values[BatteryInfo.KEY_LAST_STATUS_CTM] as? Long ?: 0L
        val start = elapsed - (wall - since)
        return start.takeIf { since in 1..wall && it in 0..sample }
    }

    fun stop(preferences: SharedPreferences) {
        recoveredUnplug = null
        lookupTime = null
        initialized = false
        unplugged = false
        connected = null
        preferences.edit().also {
            PowerConnection.clear(it)
            it.putInt(BOOT, -1)
        }.apply()
    }

    private companion object {
        const val BOOT = "battery_session_boot"
    }
}
