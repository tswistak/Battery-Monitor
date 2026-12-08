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

import android.content.res.Resources
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.settings.LongDurationFormat
import java.util.Locale

internal object DurationFormatter {
    fun formatCompact(locale: Locale, elapsedMilliseconds: Long, unitPattern: (Int) -> String): String {
        val totalSeconds = (elapsedMilliseconds / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = totalSeconds % 3600L / 60L
        val seconds = totalSeconds % 60L
        return buildList {
            if (hours > 0L) add(String.format(locale, unitPattern(R.string.unit_hours), hours))
            if (minutes > 0L) add(
                String.format(
                    locale,
                    unitPattern(R.string.unit_minutes),
                    minutes,
                ),
            )
            if (seconds > 0L || isEmpty()) {
                add(String.format(locale, unitPattern(R.string.unit_seconds), seconds))
            }
        }.joinToString(" ")
    }

    internal fun roundedDaysAndHours(days: Int, hours: Int, minutes: Int): Pair<Int, Int> {
        val roundedTotalHours = days * 24 + hours + if (minutes >= 30) 1 else 0
        return roundedTotalHours / 24 to roundedTotalHours % 24
    }

    fun formatRoundedDaysAndHours(resources: Resources, days: Int, hours: Int, minutes: Int): String {
        val (roundedDays, roundedHours) = roundedDaysAndHours(days, hours, minutes)
        return String.format(
            resources.getQuantityString(R.plurals.n_days, roundedDays),
            roundedDays,
        ) + String.format(
            resources.getQuantityString(R.plurals.n_hours, roundedHours),
            roundedHours,
        )
    }

    fun formatShort(resources: Resources, totalMinutes: Int, longDurationFormat: LongDurationFormat): String {
        val safeMinutes = totalMinutes.coerceAtLeast(0)
        val totalHours = safeMinutes / 60
        val minutes = safeMinutes % 60

        if (longDurationFormat == LongDurationFormat.DAYS_AND_HOURS && totalHours >= 24) {
            val days = totalHours / 24
            val hours = totalHours % 24
            return buildList {
                add(String.format(resources.getString(R.string.unit_days), days))
                if (hours > 0) {
                    add(String.format(resources.getString(R.string.unit_hours), hours))
                }
                if (minutes > 0) {
                    add(String.format(resources.getString(R.string.unit_minutes), minutes))
                }
            }.joinToString(" ")
        }

        return String.format(
            resources.getQuantityString(R.plurals.n_hours_short, totalHours),
            totalHours,
        ) + String.format(
            resources.getQuantityString(R.plurals.n_minutes_short, minutes),
            minutes,
        )
    }

    fun formatNotificationStatusDuration(
        resources: Resources,
        status: String,
        totalHours: Int,
        longDurationFormat: LongDurationFormat,
    ): String {
        if (longDurationFormat != LongDurationFormat.DAYS_AND_HOURS || totalHours < 24) {
            return String.format(
                resources.getQuantityString(
                    R.plurals.notification_status_duration_hours,
                    totalHours,
                ),
                totalHours,
                status,
            )
        }

        val duration = formatShort(
            resources,
            totalHours * 60,
            LongDurationFormat.DAYS_AND_HOURS,
        )
        return resources.getString(R.string.notification_status_duration, status, duration)
    }
}
