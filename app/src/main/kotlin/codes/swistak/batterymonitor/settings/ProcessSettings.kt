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

import android.content.Context
import android.content.SharedPreferences
import codes.swistak.batterymonitor.app.BatteryMonitorApplication

internal fun Context.monitoringSettings(): SharedPreferences =
    getSharedPreferences(SettingsContract.MONITORING_SETTINGS_FILE, Context.MODE_PRIVATE)

internal fun Context.processSettings(): SharedPreferences =
    if ((applicationContext as? BatteryMonitorApplication)?.isMonitoringProcess == true) {
        monitoringSettings()
    } else {
        getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
    }
