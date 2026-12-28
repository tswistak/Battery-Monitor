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

    fun observe(
        info: BatteryInfo,
        elapsed: Long,
        boot: Int,
        preferences: SharedPreferences,
        editor: SharedPreferences.Editor,
    ) {
        if (!initialized) {
            info.lastStatusElapsedMillis = null
            val values = preferences.all
            if (boot >= 0 && values[BOOT] == boot) {
                connected = PowerConnection.restore(values, elapsed)
                info.restoreStatus(values, elapsed)
            }
            if (connected == null) PowerConnection.clear(editor)
            editor.putInt(BOOT, boot)
            initialized = true
        }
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

    fun stop(preferences: SharedPreferences) {
        initialized = false
        unplugged = false
        connected = null
        preferences.edit().also {
            PowerConnection.clear(it)
            it.remove(BOOT)
        }.apply()
    }

    private companion object {
        const val BOOT = "battery_session_boot"
    }
}
