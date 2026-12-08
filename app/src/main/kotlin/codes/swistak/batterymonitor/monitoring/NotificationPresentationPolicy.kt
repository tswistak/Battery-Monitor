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

internal fun shouldRequestLiveUpdate(
    supported: Boolean,
    enabledInSystem: Boolean,
    mode: String,
    chargingOrFull: Boolean,
): Boolean = supported && enabledInSystem && when (mode) {
    "always" -> true
    "charging" -> chargingOrFull
    else -> false
}
