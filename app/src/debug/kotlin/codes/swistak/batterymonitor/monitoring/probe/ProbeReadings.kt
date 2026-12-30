package codes.swistak.batterymonitor.monitoring.probe

import codes.swistak.batterymonitor.monitoring.BatteryCurrent
import codes.swistak.batterymonitor.monitoring.BatteryCurrentReading
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.CurrentSample
import codes.swistak.batterymonitor.monitoring.charge.ChargePolicy
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitReading
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitState
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorReadResult
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorStatus
import kotlin.math.abs
import kotlin.math.roundToLong

private const val MILLI_PER_UNIT = 1000.0

private fun source(label: String?): String = when {
    label == null -> "unknown"

    label.startsWith("BatteryManager / ") -> "battery_manager"

    label.startsWith("/sys/class/power_supply/") -> "sysfs"

    label.startsWith("root / ") -> "root"

    label.startsWith("Shizuku / ") -> "shizuku"

    label.startsWith("ADB / ") || label.startsWith("cmd battery ") ||
        label.startsWith("dumpsys battery / ") -> "shell"

    label.startsWith("ACTION_BATTERY_CHANGED / ") -> "broadcast"

    else -> "unknown"
}

internal fun ProbeFields.addCurrent(
    sample: CurrentSample,
    multiplier: Int,
    voltage: Int?,
    elapsedMs: Long,
    startedAt: Long,
) {
    fun selected(reading: BatteryCurrentReading?): Long? {
        val raw = reading?.microAmps?.takeIf(BatteryCurrent::isValidMicroAmps) ?: return null
        return if (reading.acquiredAt?.elapsedMillis in startedAt..elapsedMs) {
            runCatching { Math.multiplyExact(raw, multiplier.toLong()) }.getOrNull()
        } else null
    }

    val now = selected(sample.now)
    val average = selected(sample.average)
    if (now == null && average == null) return
    put("selectedCurrentUa", now)
    put("selectedAverageUa", average)
    val reading = if (now != null) sample.now else sample.average
    put("currentSource", source(reading?.source))
    reading?.acquiredAt?.elapsedMillis?.let { put("selectedCurrentAgeMs", elapsedMs - it) }
    put("currentScale", abs(multiplier.toDouble()))
    put("currentInverted", multiplier < 0)
    val watts = BatteryCurrent.powerWatts(voltage, now?.toDouble()?.div(MILLI_PER_UNIT))
    if (watts != null) put("powerMw", (watts * MILLI_PER_UNIT).roundToLong())
}

internal fun ProbeFields.addCounter(value: Long?, label: String?, age: Long?, policy: ChargePolicy) {
    if (value == null || value < 0) return
    put("remainingUah", value)
    put("counterSource", source(label))
    put("counterAgeMs", age)
    if (label != null && label == policy.source) {
        if (policy.unreliable) put("counterReliable", false)
        else if (policy.consistent) put("counterReliable", true)
    }
}

internal fun ProbeFields.addPresentation(
    info: BatteryInfo,
    missing: Set<String>,
    limit: ChargingLimitReading,
    elapsedMs: Long,
) {
    val complete = "status" !in missing && "plugged" !in missing && "health" !in missing
    if (complete) put("chargingRestricted", info.chargingRestricted)
    if (this["chargingStatus"] != null) put("chargingProfile", info.chargingProfile.code)
    if (!limit.awaitingResult) {
        put("targetPct", info.resolvedChargingTarget?.percent)
        put("targetSource", info.resolvedChargingTarget?.source?.name?.lowercase())
    }
    val knownLimit = addLimit(limit, elapsedMs)
    if (complete && info.hasValidLevel && knownLimit) put("limitReached", info.reachedDeviceLimit != null)
    if (!limit.awaitingResult || info.prediction.whatHappened == BatteryInfo.Prediction.UNTIL_DRAINED) {
        addPrediction(info.prediction, elapsedMs)
    }
}

private fun ProbeFields.addLimit(limit: ChargingLimitReading, elapsedMs: Long): Boolean {
    put("limitPending", limit.awaitingResult)
    val state = limit.state
    val fixed = (state as? ChargingLimitState.Fixed)?.takeIf { it.isValid }
    val kind = when {
        fixed != null -> "fixed"
        state is ChargingLimitState.NoFixedLimit -> "none"
        limit.awaitingResult -> "pending"
        else -> "unavailable"
    }
    put("limitState", kind)
    put("configuredLimitPct", fixed?.configuredPercent)
    put("effectiveLimitPct", fixed?.effectivePercent)
    limit.acquiredElapsedMs?.let { put("limitAgeMs", elapsedMs - it) }
    return fixed != null || state is ChargingLimitState.NoFixedLimit
}

private fun ProbeFields.addPrediction(prediction: BatteryInfo.Prediction, elapsedMs: Long) {
    val duration = when {
        prediction.targetReached -> 0L
        prediction.whenHappened > elapsedMs -> prediction.whenHappened - elapsedMs
        else -> return
    }
    when (prediction.whatHappened) {
        BatteryInfo.Prediction.UNTIL_CHARGED -> put("predictedChargeMs", duration)
        BatteryInfo.Prediction.UNTIL_DRAINED -> put("predictedDischargeMs", duration)
        else -> if (prediction.targetReached) put("predictedChargeMs", duration)
    }
}

internal fun ProbeFields.addMonitors(result: PowerMonitorReadResult, elapsedMs: Long) {
    val discovery = result.discovery
    if (!discovery.available) return
    val count = discovery.channels.size
    put("powerMonitorCount", count)
    put("powerMonitorsAvailable", count > 0)
    if (count != 1 || discovery.status != PowerMonitorStatus.AVAILABLE) return
    val counter = result.batch?.samples?.singleOrNull()
    if (counter != null && counter.channel == discovery.channels.single() &&
        elapsedMs - counter.sourceElapsedMillis in 0..MAX_AGE_MS
    ) {
        put("powerMonitorEnergyUws", counter.energyMicroJoules)
    }
}
