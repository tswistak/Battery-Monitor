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
package codes.swistak.batterymonitor.settings

import android.content.SharedPreferences

internal data class PrivilegedAccessSettings(
    val root: Boolean = false,
    val shizuku: Boolean = false,
    val adb: Boolean = false,
) {
    val shellEnabled: Boolean get() = root || shizuku
    val enabled: Boolean get() = shellEnabled || adb

    companion object {
        val keys = setOf(
            SettingsContract.KEY_USE_ROOT,
            SettingsContract.KEY_USE_SHIZUKU,
            SettingsContract.KEY_USE_ADB_PERMISSIONS,
        )

        fun read(preferences: SharedPreferences) = PrivilegedAccessSettings(
            root = preferences.getBoolean(SettingsContract.KEY_USE_ROOT, false),
            shizuku = preferences.getBoolean(SettingsContract.KEY_USE_SHIZUKU, false),
            adb = preferences.getBoolean(SettingsContract.KEY_USE_ADB_PERMISSIONS, false),
        )
    }
}
