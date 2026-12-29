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
package codes.swistak.batterymonitor.settings.backup

import android.content.SharedPreferences
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.SettingsContract

internal object Version5SettingsImporter : SettingsImporter {
    const val VERSION = 5

    override val schema: Map<String, Class<*>> = buildMap {
        putAll(Version4SettingsImporter.schema)
        put(SettingsContract.KEY_COLOR_BATTERY_BY_LEVEL, Boolean::class.java)
        put(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER_AUTO, Boolean::class.java)
        remove(SettingsContract.KEY_USE_PRIVILEGED_ACCESS)
        PrivilegedAccessSettings.keys.forEach { put(it, Boolean::class.java) }
    }

    override fun restore(editor: SharedPreferences.Editor, settings: Map<String, Any>) =
        SettingsBackupCodec.restore(editor, settings)
}
