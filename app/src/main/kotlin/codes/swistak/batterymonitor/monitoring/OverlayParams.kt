/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.monitoring

import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.view.Display
import codes.swistak.batterymonitor.settings.SettingsContract

data class OverlayParams(
    val enabled: Boolean = false,
    val textColor: Int = DEFAULT_TEXT_COLOR,
    val textSizeSp: Float = DEFAULT_TEXT_SIZE_SP,
    val showTop: Boolean = true,
    val showChip: Boolean = true,
) {
    companion object {
        const val DEFAULT_TEXT_COLOR: Int = -1 // 0xFFFFFFFF
        const val DEFAULT_TEXT_SIZE_SP: Float = 32f

        fun load(prefs: SharedPreferences): OverlayParams = OverlayParams(
            enabled = prefs.getBoolean(SettingsContract.KEY_AOD_TEXT_ENABLED, false),
            textColor = colorFromName(
                prefs.getString(SettingsContract.KEY_AOD_TEXT_COLOR, null),
            ),
            textSizeSp = prefs
                .getInt(SettingsContract.KEY_AOD_TEXT_SIZE_SP, DEFAULT_TEXT_SIZE_SP.toInt())
                .toFloat(),
            showTop = prefs.getBoolean(SettingsContract.KEY_AOD_TEXT_SHOW_TOP, true),
            showChip = prefs.getBoolean(SettingsContract.KEY_AOD_TEXT_SHOW_CHIP, true),
        )

        fun isAodActive(dm: DisplayManager, pm: PowerManager, displayId: Int = Display.DEFAULT_DISPLAY): Boolean {
            val display = dm.getDisplay(displayId) ?: return false
            val state = display.state

            var retVal = false

            if (state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND) {
                retVal = true
            }

            // fallback
            // device is non-interactive but the panel is not fully off
            if (state != Display.STATE_OFF && !pm.isInteractive) {
                retVal = true
            }

            return retVal
        }

        private fun colorFromName(name: String?): Int = when (name) {
            "amber" -> 0xFFFFC107.toInt()
            "green" -> 0xFF4CAF50.toInt()
            "cyan" -> 0xFF00BCD4.toInt()
            "blue" -> 0xFF2196F3.toInt()
            "magenta" -> 0xFFE91E63.toInt()
            else -> DEFAULT_TEXT_COLOR
        }
    }
}
