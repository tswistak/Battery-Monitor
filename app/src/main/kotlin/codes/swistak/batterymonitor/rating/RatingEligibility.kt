/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import codes.swistak.batterymonitor.BuildConfig
import java.time.Duration

internal class RatingThresholds private constructor(fastTest: Boolean) {
    val ageMillis = Duration.ofDays(if (fastTest) 0 else 14).toMillis()
    val usageDays = if (fastTest) 1 else 5
    val monitoringMillis = Duration.ofHours(if (fastTest) 0 else 168).toMillis()
    val updateMillis = Duration.ofHours(if (fastTest) 0 else 72).toMillis()
    val cooldownMillis = if (fastTest) Duration.ofSeconds(30).toMillis() else Duration.ofDays(60).toMillis()
    val maxAppearances = 2

    companion object {
        val production = RatingThresholds(fastTest = false)
        val active = if (BuildConfig.DEBUG && BuildConfig.FAST_RATING_TEST) RatingThresholds(fastTest = true)
        else production
    }
}

internal data class RatingState(
    val firstLaunch: Long = 0,
    val usageDays: Int = 0,
    val lastDay: Long = Long.MIN_VALUE,
    val appearances: Int = 0,
    val lastAppearance: Long = 0,
    val suppressed: Boolean = false,
) {
    fun canPrompt(thresholds: RatingThresholds = RatingThresholds.active) =
        !suppressed && appearances in 0 until thresholds.maxAppearances

    fun foreground(now: Long, day: Long): RatingState {
        // Ignore repeated dates and clock or time-zone rollbacks. Stop storing dates once qualified.
        val done = !canPrompt() || usageDays >= RatingThresholds.production.usageDays
        if (done || day <= lastDay || now <= 0) return this
        return copy(
            firstLaunch = if (firstLaunch > 0) firstLaunch else now,
            usageDays = usageDays + 1,
            lastDay = day,
        )
    }

    fun eligible(
        now: Long,
        lastUpdate: Long,
        monitoringMillis: Long,
        thresholds: RatingThresholds = RatingThresholds.active,
    ): Boolean = canPrompt(thresholds) &&
        firstLaunch > 0 && now - firstLaunch >= thresholds.ageMillis &&
        usageDays >= thresholds.usageDays && monitoringMillis >= thresholds.monitoringMillis &&
        lastUpdate > 0 && now - lastUpdate >= thresholds.updateMillis &&
        (appearances == 0 || (lastAppearance > 0 && now - lastAppearance >= thresholds.cooldownMillis))
}
