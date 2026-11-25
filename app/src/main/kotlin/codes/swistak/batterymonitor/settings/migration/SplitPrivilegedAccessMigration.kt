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
package codes.swistak.batterymonitor.settings.migration

import android.content.SharedPreferences
import codes.swistak.batterymonitor.settings.SettingsContract

internal object SplitPrivilegedAccessMigration : SettingsMigration {
    override val version = 6

    override fun migrate(preferences: SharedPreferences, editor: SharedPreferences.Editor) {
        if (preferences.contains(SettingsContract.KEY_USE_PRIVILEGED_ACCESS)) {
            val enabled = preferences.getBoolean(SettingsContract.KEY_USE_PRIVILEGED_ACCESS, false)
            restoreLegacyChoice(editor, enabled)
        }
    }

    fun restoreLegacyChoice(editor: SharedPreferences.Editor, enabled: Boolean) {
        editor.putBoolean(SettingsContract.KEY_USE_ROOT, enabled)
            .putBoolean(SettingsContract.KEY_USE_SHIZUKU, enabled)
            .putBoolean(SettingsContract.KEY_USE_ADB_PERMISSIONS, false)
            .remove(SettingsContract.KEY_USE_PRIVILEGED_ACCESS)
    }
}
