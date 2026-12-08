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
package codes.swistak.batterymonitor.advancedstats

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

internal enum class AdbBatteryPermission(val permissionName: String) {
    BATTERY_STATS(Manifest.permission.BATTERY_STATS),
    DUMP(Manifest.permission.DUMP),
    ;

    fun isGranted(context: Context): Boolean =
        context.checkSelfPermission(permissionName) == PackageManager.PERMISSION_GRANTED

    companion object {
        fun granted(context: Context): Set<AdbBatteryPermission> =
            entries.filterTo(mutableSetOf()) { it.isGranted(context) }
    }
}
