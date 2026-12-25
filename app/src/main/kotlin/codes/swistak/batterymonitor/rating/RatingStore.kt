/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import android.content.Context
import androidx.core.content.edit

internal class RatingStore(context: Context) {
    private val preferences = context.getSharedPreferences("rating_requests", Context.MODE_PRIVATE)

    fun read() = RatingState(
        firstLaunch = preferences.getLong("first_launch", 0),
        usageDays = preferences.getInt("usage_days", 0),
        lastDay = preferences.getLong("last_day", Long.MIN_VALUE),
        appearances = preferences.getInt("appearances", 0),
        lastAppearance = preferences.getLong("last_appearance", 0),
        suppressed = preferences.getBoolean("suppressed", false),
    )

    fun write(state: RatingState) {
        preferences.edit {
            putLong("first_launch", state.firstLaunch)
            putInt("usage_days", state.usageDays)
            putLong("last_day", state.lastDay)
            putInt("appearances", state.appearances)
            putLong("last_appearance", state.lastAppearance)
            putBoolean("suppressed", state.suppressed)
        }
    }
}
