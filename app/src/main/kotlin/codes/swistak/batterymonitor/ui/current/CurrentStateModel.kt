/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.current

import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.charginglimit.TargetSource
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringAvailability
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringSnapshot
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringUiState
import codes.swistak.batterymonitor.monitoring.presentation.PredictionSnapshot

internal enum class CurrentMeasurement(val route: String) {
    TEMPERATURE("temperature"),
    VOLTAGE("voltage"),
    CURRENT("current"),
    POWER("power"),
    ANDROID_HEALTH(
        "android-health",
    ),
    LEVEL("level"),
    REMAINING_CHARGE("remaining-charge"),
    ;

    companion object {
        fun fromRoute(route: String?): CurrentMeasurement? = entries.firstOrNull { it.route == route }
    }
}

internal enum class CurrentCondition {
    WAITING,
    DISABLED,
    STALE,
    CHARGING,
    DISCHARGING,
    FULL,
    RESTRICTED,
    PAUSED,
    TARGET_REACHED,
    BELOW_TARGET,
    LOW,
    INSUFFICIENT,
    UNKNOWN,
}

internal fun currentMeasurementSource(
    measurement: CurrentMeasurement,
    snapshot: MonitoringSnapshot?,
    currentSource: String?,
): String? = when (measurement) {
    CurrentMeasurement.LEVEL -> snapshot?.fieldSources?.get("level")

    CurrentMeasurement.TEMPERATURE -> snapshot?.fieldSources?.get("temperature")

    CurrentMeasurement.VOLTAGE -> snapshot?.fieldSources?.get("voltage")

    CurrentMeasurement.ANDROID_HEALTH -> snapshot?.fieldSources?.get("health")

    CurrentMeasurement.REMAINING_CHARGE -> snapshot?.fieldSources?.get("charge_counter")

    CurrentMeasurement.CURRENT -> currentSource

    CurrentMeasurement.POWER -> snapshot?.fieldSources?.get("voltage")?.let { voltage ->
        currentSource?.let { "$voltage × $it" }
    }
}

internal data class CurrentStateModel(
    val snapshot: MonitoringSnapshot?,
    val condition: CurrentCondition,
    val prediction: PredictionSnapshot?,
    val hasAlternative: Boolean,
    val showingFullRange: Boolean,
    val notificationsDisabled: Boolean,
    val targetPercent: Int? = prediction?.targetPercent,
    val alternativeTargetPercent: Int? = null,
) {
    val unavailable: Boolean
        get() = condition == CurrentCondition.STALE || condition == CurrentCondition.DISABLED ||
            condition == CurrentCondition.WAITING

    val reachedDeviceLimit: Int?
        get() = if (condition == CurrentCondition.TARGET_REACHED) snapshot?.reachedDeviceLimit else null

    val showChargingIndicator: Boolean
        get() = !unavailable && condition != CurrentCondition.RESTRICTED &&
            snapshot?.status == BatteryInfo.STATUS_CHARGING && reachedDeviceLimit == null

    fun duration(wallMillis: Long, elapsedMillis: Long): CurrentDuration? {
        val reading = snapshot
        if (unavailable || reading == null || reading.levelPercent !in 0..FULL_PERCENT) return null
        val connectedAt = reading.connectionStartElapsedMillis?.takeIf { it in 0..elapsedMillis }
        val connectedPercent = reading.connectionStartPercent?.takeIf { it in 0..FULL_PERCENT }
        return if (BatteryInfo.isConnected(reading.plugged) && connectedAt != null && connectedPercent != null) {
            val kind = if (reading.connectionObservedOnly) {
                CurrentDurationKind.OBSERVED
            } else CurrentDurationKind.CONNECTED
            CurrentDuration(kind, connectedPercent, elapsedMillis - connectedAt)
        } else reading.statusDuration(wallMillis, elapsedMillis)
    }
}

private fun MonitoringSnapshot.statusDuration(wallMillis: Long, elapsedMillis: Long): CurrentDuration? {
    val start = lastStatusElapsedMillis ?: lastStatusTimeMillis.takeIf { it > 0 }
    val now = if (lastStatusElapsedMillis != null) elapsedMillis else wallMillis
    if (lastPercent !in 0..FULL_PERCENT || start == null || start !in 0..now) return null
    val unplugged = plugged == BatteryInfo.PLUGGED_UNPLUGGED &&
        (lastStatus == BatteryInfo.STATUS_UNPLUGGED || lastStatus == BatteryInfo.STATUS_DISCHARGING)
    val kind = when {
        statusObservedOnly -> CurrentDurationKind.OBSERVED
        unplugged -> CurrentDurationKind.UNPLUGGED
        else -> CurrentDurationKind.STATUS
    }
    return CurrentDuration(kind, lastPercent, now - start)
}

internal enum class CurrentDurationKind { CONNECTED, OBSERVED, UNPLUGGED, STATUS }

private const val FULL_PERCENT = 100
private const val MILLIS_PER_MINUTE = 60_000L

internal data class CurrentDuration(val kind: CurrentDurationKind, val startPercent: Int, val millis: Long) {
    val minutes: Int get() = (millis / MILLIS_PER_MINUTE).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

internal fun MonitoringSnapshot.predictionSelectionContext(): Pair<Boolean, Int>? {
    if (levelPercent == null) return null
    val charging = when (status) {
        BatteryInfo.STATUS_DISCHARGING, BatteryInfo.STATUS_UNPLUGGED -> false

        BatteryInfo.STATUS_CHARGING -> true

        BatteryInfo.STATUS_NOT_CHARGING, BatteryInfo.STATUS_FULLY_CHARGED -> if (plugged !=
            BatteryInfo.PLUGGED_UNPLUGGED
        ) true else return null

        else -> return null
    }
    if (charging && chargingTargetPending) return null
    val target = effectivePredictionTargetPercent
    if ((charging && target !in 1..100) || (!charging && target !in 0..99)) return null
    return charging to target
}

internal fun currentStateModel(
    state: MonitoringUiState,
    showingFullRange: Boolean = false,
    monitoringEnabled: Boolean = true,
    notificationsEnabled: Boolean = true,
): CurrentStateModel {
    val snapshot = state.snapshot
    val measured = snapshot?.takeIf { it.levelPercent != null }
    val configured = measured?.configuredPrediction?.takeUnless {
        val deviceCharging = it.direction != BatteryInfo.Prediction.UNTIL_DRAINED &&
            measured.resolvedChargingTarget?.source == TargetSource.DEVICE
        deviceCharging && it.targetReached && measured.reachedDeviceLimit == null
    }
    val fullRange = measured?.fullRangePrediction
    val context = snapshot?.predictionSelectionContext()
    val configuredTarget = context?.second
    val fullTarget = context?.let { if (it.first) 100 else 0 }
    val alternative = if (context?.first == true) {
        configuredTarget in 1..99
    } else {
        context != null && configuredTarget in 1..99 &&
            (configured?.direction == BatteryInfo.Prediction.UNTIL_DRAINED || configured?.targetReached == true) &&
            fullRange?.direction == BatteryInfo.Prediction.UNTIL_DRAINED
    }
    val useFullRange = showingFullRange && alternative
    val prediction = if (useFullRange) fullRange else configured
    val target = if (useFullRange) fullTarget else configuredTarget
    val condition = when {
        !monitoringEnabled -> CurrentCondition.DISABLED

        state.availability == MonitoringAvailability.STALE -> CurrentCondition.STALE

        snapshot == null || state.availability == MonitoringAvailability.WAITING -> CurrentCondition.WAITING

        snapshot.status == BatteryInfo.STATUS_FULLY_CHARGED -> CurrentCondition.FULL

        snapshot.chargingRestriction != null -> CurrentCondition.RESTRICTED

        snapshot.reachedDeviceLimit != null -> CurrentCondition.TARGET_REACHED

        snapshot.status == BatteryInfo.STATUS_NOT_CHARGING -> CurrentCondition.PAUSED

        configured?.targetReached == true && configured.direction == BatteryInfo.Prediction.UNTIL_DRAINED &&
            snapshot.levelPercent in 0 until configured.targetPercent -> CurrentCondition.BELOW_TARGET

        configured?.targetReached == true -> CurrentCondition.TARGET_REACHED

        snapshot.levelPercent in 0..10 -> CurrentCondition.LOW

        configured?.direction == BatteryInfo.Prediction.NONE -> CurrentCondition.INSUFFICIENT

        snapshot.status == BatteryInfo.STATUS_CHARGING -> CurrentCondition.CHARGING

        snapshot.status == BatteryInfo.STATUS_DISCHARGING || snapshot
            .status == BatteryInfo.STATUS_UNPLUGGED -> CurrentCondition.DISCHARGING

        else -> CurrentCondition.UNKNOWN
    }
    return CurrentStateModel(
        snapshot,
        condition,
        prediction,
        alternative,
        useFullRange,
        !notificationsEnabled,
        target,
        if (useFullRange) configuredTarget else fullTarget,
    )
}
