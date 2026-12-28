/*
    Copyright (c) 2009-2020 Darshan Computing, LLC
    Modified in 2026 by Tomasz Świstak <tomasz@swistak.codes> for the Battery Monitor fork.
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.monitoring

import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import codes.swistak.batterymonitor.common.readBoundedSysfsText
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageValidator
import codes.swistak.batterymonitor.monitoring.charginglimit.ResolvedTarget
import codes.swistak.batterymonitor.monitoring.charginglimit.TargetSource
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

internal class BatteryInfo(
    private val chargeCounterFile: File = File("/sys/class/power_supply/battery/charge_counter"),
) {
    companion object {
        const val LOG_TAG = "codes.swistak.batterymonitor - BatteryInfo"
        const val STATUS_UNPLUGGED: Int = 0
        const val STATUS_UNKNOWN: Int = 1
        const val STATUS_CHARGING: Int = 2
        const val STATUS_DISCHARGING: Int = 3
        const val STATUS_NOT_CHARGING: Int = 4
        const val STATUS_FULLY_CHARGED: Int = 5
        const val STATUS_MAX: Int = STATUS_FULLY_CHARGED
        const val PLUGGED_UNPLUGGED: Int = 0
        const val PLUGGED_USB: Int = 2
        const val PLUGGED_UNKNOWN: Int = 3
        const val PLUGGED_WIRELESS: Int = 4
        const val PLUGGED_MAX: Int = PLUGGED_WIRELESS

        const val FULL_PERCENT = 100

        fun isConnected(plugged: Int): Boolean =
            plugged == BatteryManager.BATTERY_PLUGGED_AC || plugged == PLUGGED_USB || plugged == PLUGGED_WIRELESS

        private const val FIELD_TARGET_SOURCE = "charging_target_source"
        private const val FIELD_CHARGING_TARGET = "charging_target_percent"
        private const val FIELD_TARGET_PENDING = "charging_target_pending"
        private const val FIELD_CHARGING_PROFILE = "android_charging_profile"
        internal const val KEY_STATUS_ELAPSED = "last_status_elapsed"

        const val HEALTH_UNKNOWN: Int = 1
        const val HEALTH_GOOD: Int = 2
        const val HEALTH_COLD: Int = 7
        const val HEALTH_MAX: Int = HEALTH_COLD
        const val KEY_LAST_STATUS_CTM: String = "last_status_cTM"
        const val KEY_LAST_STATUS: String = "last_status"
        const val KEY_LAST_PERCENT: String = "last_percent"
        const val KEY_LAST_PLUGGED: String = "last_plugged"
        private const val EXTRA_LEVEL = "level"
        private const val EXTRA_SCALE = "scale"
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_HEALTH = "health"
        private const val EXTRA_PLUGGED = "plugged"
        private const val EXTRA_TEMPERATURE = "temperature"
        internal const val EXTRA_VOLTAGE = "voltage"
        internal const val FIELD_PERCENT = "percent"

        private const val FIELD_STATUS = "status"
        private const val FIELD_HEALTH = "health"
        private const val FIELD_PLUGGED = "plugged"
        internal const val FIELD_TEMPERATURE = "temperature"

        internal const val FIELD_VOLTAGE = "voltage"
        private const val FIELD_LAST_STATUS = "last_status"
        private const val FIELD_LAST_PLUGGED = "last_plugged"
        private const val FIELD_LAST_PERCENT = "last_percent"
        private const val FIELD_LAST_STATUS_CTM = "last_status_cTM"
        private const val FIELD_PREDICTION_DAYS = "prediction_days"
        private const val FIELD_PREDICTION_HOURS = "prediction_hours"
        private const val FIELD_PREDICTION_MINUTES = "prediction_minutes"
        private const val FIELD_PREDICTION_WHAT = "prediction_what"
        private const val FIELD_PREDICTION_WHEN = "prediction_when"
        private const val FIELD_PREDICTION_TARGET_PERCENT = "prediction_target_percent"
        private const val FIELD_EFFECTIVE_PREDICTION_TARGET = "effective_prediction_target"

        private const val FIELD_PREDICTION_TARGET_REACHED = "prediction_target_reached"
        private const val FIELD_FULL_RANGE_PREDICTION_DAYS = "full_range_prediction_days"
        private const val FIELD_FULL_RANGE_PREDICTION_HOURS = "full_range_prediction_hours"
        private const val FIELD_FULL_RANGE_PREDICTION_MINUTES = "full_range_prediction_minutes"
        private const val FIELD_FULL_RANGE_PREDICTION_WHAT = "full_range_prediction_what"
        private const val FIELD_FULL_RANGE_PREDICTION_WHEN = "full_range_prediction_when"
        private const val FIELD_FULL_RANGE_PREDICTION_TARGET_PERCENT =
            "full_range_prediction_target_percent"

        private const val FIELD_REMAINING_CHARGE_UAH = "remaining_charge_uah"
        private const val FIELD_SOURCES = "battery_field_sources"

        private fun attemptOnePercentHack(percent: Int, hackFile: File): Int {
            var percent = percent

            if (hackFile.exists()) {
                try {
                    var chargeCounter =
                        hackFile.readBoundedSysfsText(128)?.lineSequence()?.firstOrNull()?.toInt()
                            ?: return percent

                    if (chargeCounter < percent + 10 && chargeCounter > percent - 10) {
                        if (chargeCounter > 100) chargeCounter = 100

                        if (chargeCounter < 0) chargeCounter = 0

                        percent = chargeCounter
                    } else {
                        Log.e(
                            LOG_TAG,
                            "charge_counter file exists but with value $chargeCounter which is inconsistent with percent: $percent",
                        )
                    }
                } catch (_: FileNotFoundException) {
                    Log.e(LOG_TAG, "charge_counter file doesn't exist")
                } catch (_: IOException) {
                    Log.e(LOG_TAG, "Error reading charge_counter file")
                } catch (_: NumberFormatException) {
                    Log.e(LOG_TAG, "Read charge_counter file but couldn't convert contents to int")
                }
            }

            return percent
        }
    }

    var percent: Int = 0
    var status: Int = 0
    var health: Int = 0
    var plugged: Int = 0
    var temperature: Int = 0

    var voltage: Int? = null

    var remainingChargeUah: Long? = null
    var fieldSources: Map<String, String> = emptyMap()
    var fieldMeasurementTimes: Map<String, BatteryMeasurementTime> = emptyMap()

    var lastStatus: Int = 0
    var lastPlugged: Int = 0
    var lastPercent: Int = 0
    var lastStatusCtm: Long = 0
    var prediction: Prediction = Prediction(this)
    var fullRangePrediction: Prediction = Prediction(this)

    var effectivePredictionTargetPercent: Int = 0

    var resolvedChargingTarget: ResolvedTarget? = null
    var chargingTargetPending = false
    var connection: PowerConnection? = null
    var lastStatusElapsedMillis: Long? = null
    var hasValidLevel = true
        private set
    var chargingProfile = AndroidChargingProfile.UNKNOWN
        private set
    val chargingRestriction: ChargingRestriction?
        get() = chargingRestriction(plugged, status, health, chargingProfile)
    val chargingRestricted: Boolean get() = chargingRestriction != null

    fun continuesHold(intent: Intent): Boolean {
        if (reachedDeviceLimit == null || intent.getIntExtra(EXTRA_PLUGGED, PLUGGED_UNKNOWN) != plugged) return false
        val level = intent.getIntExtra(EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(EXTRA_SCALE, 0)
        val unchanged = scale > 0 && level in 0..scale && level.toLong() * FULL_PERCENT / scale == percent.toLong()
        val nextStatus = intent.getIntExtra(EXTRA_STATUS, STATUS_UNKNOWN)
        val nextHealth = intent.getIntExtra(EXTRA_HEALTH, HEALTH_UNKNOWN)
        return unchanged && reachedDeviceLimit(
            resolvedChargingTarget,
            percent,
            plugged,
            nextStatus,
            chargingRestriction(plugged, nextStatus, nextHealth, intent.profile()),
        ) != null
    }

    val reachedDeviceLimit: Int?
        get() = reachedDeviceLimit(
            resolvedChargingTarget,
            percent.takeIf { hasValidLevel },
            plugged,
            status,
            chargingRestriction,
        )
    val presentedReachedTarget: Int?
        get() = reachedDeviceLimit ?: prediction.targetPercent.takeIf {
            hasValidLevel && !chargingRestricted && prediction.targetReached && (
                prediction.whatHappened == Prediction.UNTIL_DRAINED ||
                    resolvedChargingTarget?.source != TargetSource.DEVICE
                )
        }

    internal class Prediction(private val batteryInfo: BatteryInfo) {
        companion object {
            const val NONE: Int = 0
            const val UNTIL_DRAINED: Int = 1
            const val UNTIL_CHARGED: Int = 2
            private const val MIN_PREDICTION = 60 * 1000
        }

        var whatHappened: Int = 0
        var whenHappened: Long = 0
        var targetPercent: Int = 0
        var targetReached: Boolean = false

        var lastRTime: RelativeTime = RelativeTime()

        fun clear() {
            whenHappened = 0
            whatHappened = NONE
            targetPercent = 0
            targetReached = false
        }

        fun update(ts: Long, targetPercent: Int) {
            whenHappened = ts
            this.targetPercent = targetPercent
            targetReached = false

            whatHappened = when (batteryInfo.status) {
                STATUS_FULLY_CHARGED, STATUS_NOT_CHARGING, STATUS_UNKNOWN -> NONE
                STATUS_CHARGING -> UNTIL_CHARGED
                else -> UNTIL_DRAINED
            }
        }

        fun markTargetReached(targetPercent: Int) {
            whenHappened = 0
            whatHappened = NONE
            this.targetPercent = targetPercent
            targetReached = true
            lastRTime.update(0, 0)
        }

        fun markDischargingTargetReached(targetPercent: Int) {
            whenHappened = 0
            whatHappened = UNTIL_DRAINED
            this.targetPercent = targetPercent
            targetReached = true
            lastRTime.update(0, 0)
        }

        fun updateRelativeTime() {
            if (targetReached) {
                lastRTime.update(0, 0)
                return
            }
            val now = SystemClock.elapsedRealtime()

            if (whenHappened < now + MIN_PREDICTION) whenHappened = now + MIN_PREDICTION

            lastRTime.update(whenHappened, now)
        }
    }

    internal class RelativeTime {
        var days: Int = 0
        var hours: Int = 0
        var minutes: Int = 0

        fun update(to: Long, from: Long) {
            val seconds = ((to - from) / 1000).toInt()
            days = 0
            hours = seconds / (60 * 60)
            minutes = (seconds / 60) % 60

            if (hours >= 24) {
                days = hours / 24
                hours %= 24
            }
        }
    }

    fun load(
        intent: Intent?,
        sources: Map<String, String> = emptyMap(),
        measurementTimes: Map<String, BatteryMeasurementTime> = emptyMap(),
    ) {
        if (intent == null) return
        fieldSources = sources
        fieldMeasurementTimes = measurementTimes
        val level = intent.getIntExtra(EXTRA_LEVEL, 50)
        val scale = intent.getIntExtra(EXTRA_SCALE, 100)

        status = intent.getIntExtra(EXTRA_STATUS, STATUS_UNKNOWN)
        chargingProfile = intent.profile()
        health = intent.getIntExtra(EXTRA_HEALTH, HEALTH_UNKNOWN)
        plugged = intent.getIntExtra(EXTRA_PLUGGED, PLUGGED_UNKNOWN)
        temperature = intent.getIntExtra(EXTRA_TEMPERATURE, 0)
        val rawVoltage = intent.getIntExtra(EXTRA_VOLTAGE, 0)
        voltage =
            if (BatteryVoltageValidator.isValidBroadcastMillivolts(rawVoltage)) rawVoltage else null

        val reportedPercent =
            if (scale > 0) (level.toLong() * 100 / scale).coerceIn(0, 100).toInt() else percent
        val hasReportedLevel =
            intent.hasExtra(EXTRA_LEVEL) && intent.hasExtra(EXTRA_SCALE) && scale > 0 && level in 0..scale
        hasValidLevel = hasReportedLevel
        // The Kirin 980 BCI exposes accumulated coulomb charge in charge_counter.
        percent = if (hasReportedLevel && !isHuaweiKirin980Battery) {
            attemptOnePercentHack(reportedPercent, chargeCounterFile)
        } else reportedPercent
        if (percent != reportedPercent) {
            fieldSources += EXTRA_LEVEL to chargeCounterFile.path
            fieldMeasurementTimes += EXTRA_LEVEL to BatteryMeasurementTime.now()
        }

        if (percent > 100) percent = 100
        if (percent < 0) percent = 0
        if (plugged == PLUGGED_UNPLUGGED) status = STATUS_UNPLUGGED
        if (status > STATUS_MAX) status = STATUS_UNKNOWN
        if (health > HEALTH_MAX) health = HEALTH_UNKNOWN
        if (plugged > PLUGGED_MAX) plugged = PLUGGED_UNKNOWN

        if (lastStatusCtm == 0L) {
            lastStatus = status
            lastPlugged = plugged
            lastPercent = percent
            lastStatusCtm = System.currentTimeMillis()
        }
    }

    fun restoreStatus(values: Map<String, *>, elapsed: Long) {
        val start = values[KEY_STATUS_ELAPSED] as? Long ?: -1L
        val wall = values[KEY_LAST_STATUS_CTM] as? Long ?: 0L
        val previous = values[KEY_LAST_STATUS] as? Int ?: -1
        val source = values[KEY_LAST_PLUGGED] as? Int ?: -1
        val level = values[KEY_LAST_PERCENT] as? Int ?: -1
        val validTime = start in 0..elapsed && wall > 0
        val validStatus = previous in 0..STATUS_MAX && source in 0..PLUGGED_MAX
        if (!validTime || !validStatus || level !in 0..FULL_PERCENT) return
        lastStatusElapsedMillis = start
        lastStatusCtm = wall
        lastStatus = previous
        lastPlugged = source
        lastPercent = level
    }

    fun toBundle(missingFields: Set<String> = emptySet()): Bundle {
        val bundle = Bundle()

        if (hasValidLevel && EXTRA_LEVEL !in missingFields) bundle.putInt(FIELD_PERCENT, percent)
        if (EXTRA_TEMPERATURE !in missingFields) bundle.putInt(FIELD_TEMPERATURE, temperature)
        bundle.putInt(FIELD_STATUS, status)
        bundle.putInt(FIELD_HEALTH, health)
        bundle.putInt(FIELD_PLUGGED, plugged)
        writeVoltageField(bundle.asFieldAccessor(), voltage)
        bundle.putInt(FIELD_LAST_STATUS, lastStatus)
        bundle.putInt(FIELD_LAST_PLUGGED, lastPlugged)
        bundle.putInt(FIELD_LAST_PERCENT, lastPercent)

        bundle.putLong(FIELD_LAST_STATUS_CTM, lastStatusCtm)
        resolvedChargingTarget?.let {
            bundle.putString(FIELD_TARGET_SOURCE, it.source.name)
            bundle.putInt(FIELD_CHARGING_TARGET, it.percent)
        }
        bundle.putBoolean(FIELD_TARGET_PENDING, chargingTargetPending)
        bundle.putInt(FIELD_CHARGING_PROFILE, chargingProfile.code)
        lastStatusElapsedMillis?.let { bundle.putLong(KEY_STATUS_ELAPSED, it) }
        connection?.writeTo(bundle)

        bundle.putInt(FIELD_PREDICTION_DAYS, prediction.lastRTime.days)
        bundle.putInt(FIELD_PREDICTION_HOURS, prediction.lastRTime.hours)
        bundle.putInt(FIELD_PREDICTION_MINUTES, prediction.lastRTime.minutes)

        bundle.putInt(FIELD_PREDICTION_WHAT, prediction.whatHappened)
        bundle.putLong(FIELD_PREDICTION_WHEN, prediction.whenHappened)
        bundle.putInt(FIELD_PREDICTION_TARGET_PERCENT, prediction.targetPercent)
        bundle.putInt(FIELD_EFFECTIVE_PREDICTION_TARGET, effectivePredictionTargetPercent)
        bundle.putBoolean(FIELD_PREDICTION_TARGET_REACHED, prediction.targetReached)
        bundle.putInt(FIELD_FULL_RANGE_PREDICTION_DAYS, fullRangePrediction.lastRTime.days)
        bundle.putInt(FIELD_FULL_RANGE_PREDICTION_HOURS, fullRangePrediction.lastRTime.hours)
        bundle.putInt(FIELD_FULL_RANGE_PREDICTION_MINUTES, fullRangePrediction.lastRTime.minutes)
        bundle.putInt(FIELD_FULL_RANGE_PREDICTION_WHAT, fullRangePrediction.whatHappened)
        bundle.putLong(FIELD_FULL_RANGE_PREDICTION_WHEN, fullRangePrediction.whenHappened)
        bundle.putInt(
            FIELD_FULL_RANGE_PREDICTION_TARGET_PERCENT,
            fullRangePrediction.targetPercent,
        )

        remainingChargeUah?.let { bundle.putLong(FIELD_REMAINING_CHARGE_UAH, it) }
        bundle.putBundle(
            FIELD_SOURCES,
            Bundle().apply {
                fieldSources.forEach { (key, source) ->
                    if (key !in missingFields) putString(key, source)
                }
            },
        )
        bundle.putBundle(
            "field_measurement_times",
            Bundle().apply {
                fieldMeasurementTimes.forEach { (key, time) ->
                    if (key !in missingFields) putBundle(key, time.toBundle())
                }
            },
        )

        return bundle
    }

    private fun loadSession(bundle: Bundle) {
        hasValidLevel = bundle.containsKey(FIELD_PERCENT) && percent in 0..FULL_PERCENT
        chargingTargetPending = bundle.getBoolean(FIELD_TARGET_PENDING)
        chargingProfile = AndroidChargingProfile.fromCode(bundle.getInt(FIELD_CHARGING_PROFILE))
        val source = bundle.getString(FIELD_TARGET_SOURCE)
        val target = bundle.getInt(FIELD_CHARGING_TARGET)
        resolvedChargingTarget = TargetSource.entries.firstOrNull { it.name == source }
            ?.takeIf { target in 1..FULL_PERCENT && !chargingTargetPending }?.let { ResolvedTarget(target, it) }
        lastStatusElapsedMillis = bundle.getLong(KEY_STATUS_ELAPSED, -1L).takeIf { it >= 0L }
        connection = PowerConnection.fromBundle(bundle)?.takeIf { isConnected(plugged) }
    }

    fun loadBundle(bundle: Bundle) {
        fieldMeasurementTimes =
            BatteryMeasurementTime.readMap(bundle.getBundle("field_measurement_times"))
        fieldSources = bundle.getBundle(FIELD_SOURCES)?.let { sources ->
            sources.keySet().mapNotNull { key -> sources.getString(key)?.let { key to it } }.toMap()
        } ?: emptyMap()
        percent = bundle.getInt(FIELD_PERCENT)
        status = bundle.getInt(FIELD_STATUS)
        health = bundle.getInt(FIELD_HEALTH)
        plugged = bundle.getInt(FIELD_PLUGGED)
        temperature = bundle.getInt(FIELD_TEMPERATURE)
        voltage = readVoltageField(bundle.asFieldAccessor())
        lastStatus = bundle.getInt(FIELD_LAST_STATUS)
        lastPlugged = bundle.getInt(FIELD_LAST_PLUGGED)
        lastPercent = bundle.getInt(FIELD_LAST_PERCENT)

        lastStatusCtm = bundle.getLong(FIELD_LAST_STATUS_CTM)
        loadSession(bundle)

        prediction.lastRTime.days = bundle.getInt(FIELD_PREDICTION_DAYS)
        prediction.lastRTime.hours = bundle.getInt(FIELD_PREDICTION_HOURS)
        prediction.lastRTime.minutes = bundle.getInt(FIELD_PREDICTION_MINUTES)

        prediction.whatHappened = bundle.getInt(FIELD_PREDICTION_WHAT)
        prediction.whenHappened = bundle.getLong(FIELD_PREDICTION_WHEN)
        prediction.targetPercent = if (bundle.containsKey(FIELD_PREDICTION_TARGET_PERCENT)) {
            bundle.getInt(FIELD_PREDICTION_TARGET_PERCENT)
        } else if (prediction.whatHappened == Prediction.UNTIL_CHARGED) {
            100
        } else {
            0
        }
        prediction.targetReached = bundle.getBoolean(FIELD_PREDICTION_TARGET_REACHED, false)
        effectivePredictionTargetPercent = bundle.getInt(
            FIELD_EFFECTIVE_PREDICTION_TARGET,
            prediction.targetPercent,
        )

        if (bundle.containsKey(FIELD_FULL_RANGE_PREDICTION_WHAT)) {
            fullRangePrediction.lastRTime.days = bundle.getInt(FIELD_FULL_RANGE_PREDICTION_DAYS)
            fullRangePrediction.lastRTime.hours = bundle.getInt(FIELD_FULL_RANGE_PREDICTION_HOURS)
            fullRangePrediction.lastRTime.minutes = bundle.getInt(
                FIELD_FULL_RANGE_PREDICTION_MINUTES,
            )
            fullRangePrediction.whatHappened = bundle.getInt(FIELD_FULL_RANGE_PREDICTION_WHAT)
            fullRangePrediction.whenHappened = bundle.getLong(FIELD_FULL_RANGE_PREDICTION_WHEN)
            fullRangePrediction.targetPercent = bundle.getInt(
                FIELD_FULL_RANGE_PREDICTION_TARGET_PERCENT,
            )
            fullRangePrediction.targetReached = false
        } else {
            fullRangePrediction.clear()
        }

        remainingChargeUah = if (bundle.containsKey(FIELD_REMAINING_CHARGE_UAH)) {
            bundle.getLong(FIELD_REMAINING_CHARGE_UAH)
        } else {
            null
        }
    }
}

internal interface BundleFieldAccessor {
    fun containsKey(key: String): Boolean
    fun getInt(key: String): Int
    fun putInt(key: String, value: Int)
}

private fun Bundle.asFieldAccessor(): BundleFieldAccessor = object : BundleFieldAccessor {
    override fun containsKey(key: String): Boolean = this@asFieldAccessor.containsKey(key)

    override fun getInt(key: String): Int = this@asFieldAccessor.getInt(key)

    override fun putInt(key: String, value: Int) = this@asFieldAccessor.putInt(key, value)
}

internal fun writeVoltageField(accessor: BundleFieldAccessor, voltage: Int?) {
    voltage?.let { accessor.putInt(BatteryInfo.FIELD_VOLTAGE, it) }
}

internal fun readVoltageField(accessor: BundleFieldAccessor): Int? {
    return if (accessor.containsKey(BatteryInfo.FIELD_VOLTAGE)) {
        accessor.getInt(BatteryInfo.FIELD_VOLTAGE)
    } else {
        null
    }
}

private fun Intent.profile(): AndroidChargingProfile =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        AndroidChargingProfile.fromCode(getIntExtra(BatteryManager.EXTRA_CHARGING_STATUS, 0))
    } else AndroidChargingProfile.UNKNOWN

internal val BATTERY_READING_FIELDS = listOfNotNull(
    "level",
    "scale",
    "status",
    "health",
    "plugged",
    "temperature",
    "voltage",
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) BatteryManager.EXTRA_CHARGING_STATUS else null,
)

internal fun missingBatteryFields(fields: Map<String, Int>): Set<String> = buildSet {
    val level = fields["level"]
    val scale = fields["scale"]
    if (level == null || scale == null || scale <= 0 || level !in 0..scale) {
        add("level")
        add("scale")
    }
    if (fields["status"] !in 2..BatteryInfo.STATUS_MAX) add("status")
    if (fields["health"] !in 2..BatteryInfo.HEALTH_MAX) add("health")
    if (fields["plugged"] !in setOf(0, 1, 2, 4)) add("plugged")
    if (fields["temperature"] !in -1000..2000) add("temperature")
    if (fields["voltage"]?.let(BatteryVoltageValidator::isValidBroadcastMillivolts) != true) {
        add("voltage")
    }
}

internal fun mergeBatteryFields(fields: Map<String, Int>, fallback: PrivilegedBatteryReading?): Map<String, Int> {
    if (fallback == null) return fields
    val missing = missingBatteryFields(fields)
    return fields.toMutableMap().apply {
        fun fill(key: String, value: Int?) {
            if (key in missing && value != null) put(key, value)
        }
        if ("level" in missing && fallback.percent != null) {
            put("level", fallback.percent)
            put("scale", 100)
        }
        fill("status", fallback.status)
        fill("health", fallback.health)
        fill("plugged", fallback.plugged)
        fill("temperature", fallback.temperatureTenthsC)
        fill("voltage", fallback.voltageMillivolts)
    }
}

internal fun mergeBatteryFieldSources(
    fields: Map<String, Int>,
    fallback: PrivilegedBatteryReading?,
    voltageSource: String?,
): Map<String, String> {
    val missing = missingBatteryFields(fields)
    return buildMap {
        fun record(key: String, fallbackValue: Int?) {
            val source = if (key !in missing) {
                when (key) {
                    "voltage" -> voltageSource
                    "level" -> "ACTION_BATTERY_CHANGED / level / scale"
                    else -> "ACTION_BATTERY_CHANGED / $key"
                }
            } else fallback?.fieldSources?.get(key)?.takeIf { fallbackValue != null }
            source?.let { put(key, it) }
        }
        record("level", fallback?.percent)
        // The dashboard labels the operating status and power source only for a fallback.
        if ("status" in missing) record("status", fallback?.status)
        if ("plugged" in missing) record("plugged", fallback?.plugged)
        record("temperature", fallback?.temperatureTenthsC)
        record("health", fallback?.health)
        record("voltage", fallback?.voltageMillivolts)
    }
}

internal fun mergeBatteryFieldMeasurementTimes(
    fields: Map<String, Int>,
    fallback: PrivilegedBatteryReading?,
    direct: Map<String, BatteryMeasurementTime>,
): Map<String, BatteryMeasurementTime> {
    val missing = missingBatteryFields(fields)
    return buildMap {
        fun record(key: String, fallbackValue: Int?) {
            val time = if (key !in missing) direct[key]
            else fallback?.fieldMeasurementTimes?.get(key)?.takeIf { fallbackValue != null }
            time?.let { put(key, it) }
        }
        record("level", fallback?.percent)
        record("temperature", fallback?.temperatureTenthsC)
        record("health", fallback?.health)
        record("voltage", fallback?.voltageMillivolts)
    }
}
