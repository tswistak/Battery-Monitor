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
package codes.swistak.batterymonitor.common

import android.os.BatteryManager
import android.os.Build

internal fun BatteryManager.getIntPropertyCompat(
    id: Int, useLongForIntProperties: Boolean = false
): Int {
    if (!useLongForIntProperties && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        return getIntProperty(id)
    }

    return getLongProperty(id).takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        ?: Int.MIN_VALUE
}
