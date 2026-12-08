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

import android.os.SystemClock
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageValidator
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal data class PrivilegedBatteryReading(
    val percent: Int? = null,
    val status: Int? = null,
    val health: Int? = null,
    val plugged: Int? = null,
    val temperatureTenthsC: Int? = null,
    val voltageMillivolts: Int? = null,
    val remainingChargeUah: Long? = null,
    val currentNowUa: Long? = null,
    val currentAverageUa: Long? = null,
    val fieldSources: Map<String, String> = emptyMap(),
    val fieldMeasurementTimes: Map<String, BatteryMeasurementTime> = emptyMap(),
) {
    fun hasMeasurements(): Boolean =
        percent != null || status != null || health != null || plugged != null || temperatureTenthsC != null ||
            voltageMillivolts != null ||
            remainingChargeUah != null ||
            currentNowUa != null ||
            currentAverageUa != null
}

internal fun projectPrivilegedBatteryReading(snapshot: AdvancedBatterySnapshot): PrivilegedBatteryReading {
    val service = snapshot.serviceLabels.zip(snapshot.serviceValues).toMap()
    val sysfs = snapshot.sysfsLabels.zip(snapshot.sysfsValues).toMap()
    val supplies = AdvancedBatteryStatsCollector.batterySupplyNames(sysfs)
    val fieldSources = linkedMapOf<String, String>()
    fun <T : Any> batteryField(key: String, parse: (String) -> T?): Pair<T, String>? =
        supplies.firstNotNullOfOrNull { supply ->
            sysfs["$supply/$key"]?.let(parse)?.let { it to "/sys/class/power_supply/$supply/$key" }
        }

    fun <T : Any> selectedField(key: String, reading: Pair<T, String?>?): T? {
        reading?.second?.takeIf { it.isNotBlank() }?.let { fieldSources[key] = it }
        return reading?.first
    }

    fun percent(raw: String?): Int? = raw?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }
    fun temperature(raw: String?): Int? = raw?.trim()?.toIntOrNull()?.takeIf { it in -1000..2000 }
    fun charge(raw: String?): Long? = raw?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
    fun current(raw: String?): Long? = raw?.trim()?.toLongOrNull()?.takeIf(BatteryCurrent::isValidMicroAmps)

    val level = service["level"]?.trim()?.toLongOrNull()
    val scale = service["scale"]?.trim()?.toLongOrNull()
    val servicePercent = if (level != null && scale != null && scale > 0 && level in 0..scale) {
        (level.toDouble() * 100 / scale).toInt()
    } else null
    val serviceStatus = service["status"]?.trim()?.toIntOrNull()?.takeIf { it in 1..5 }
    val serviceHealth = service["health"]?.trim()?.toIntOrNull()?.takeIf { it in 1..7 }
        ?.let { it to "dumpsys battery / health" }
    val sysfsStatus = batteryField("status") {
        when (it.trim().lowercase(Locale.ROOT)) {
            "charging" -> BatteryInfo.STATUS_CHARGING
            "discharging" -> BatteryInfo.STATUS_DISCHARGING
            "not charging" -> BatteryInfo.STATUS_NOT_CHARGING
            "full" -> BatteryInfo.STATUS_FULLY_CHARGED
            "unknown" -> BatteryInfo.STATUS_UNKNOWN
            else -> null
        }
    }
    val sysfsHealth = batteryField("health") {
        when (it.trim().lowercase(Locale.ROOT)) {
            "good" -> 2
            "overheat" -> 3
            "dead" -> 4
            "over voltage", "overvoltage" -> 5
            "unspecified failure" -> 6
            "cold" -> 7
            "unknown" -> 1
            else -> null
        }
    }
    val powerSources =
        listOf("AC powered" to 1, "USB powered" to 2, "Wireless powered" to 4, "Dock powered" to 8)
    val plugged = service["plugged"]?.trim()?.toIntOrNull()?.takeIf { it in setOf(0, 1, 2, 4) }
        ?: powerSources.firstOrNull {
            service[it.first]?.trim().equals("true", ignoreCase = true)
        }?.second?.takeIf { it <= BatteryInfo.PLUGGED_MAX } ?: 0.takeIf {
        powerSources.take(3).all {
            service[it.first]?.trim().equals("false", ignoreCase = true)
        } && (
            service["Dock powered"] == null || service["Dock powered"]?.trim()
                .equals("false", ignoreCase = true)
            )
    }
    val chargeSource = snapshot.fieldSources["charge_counter"].orEmpty()
    val confirmedChargeSource =
        chargeSource.startsWith("BatteryManager /") || chargeSource.startsWith("cmd battery get ") ||
            chargeSource.startsWith(
                "/sys/class/power_supply/",
            )
    // Battery-service dumps can report zero when the charge counter is unsupported.
    val remainingCharge =
        snapshot.chargeCounterUah?.takeIf { it > 0 || (it == 0L && confirmedChargeSource) }
            ?.let { it to snapshot.fieldSources["charge_counter"] }
            ?: batteryField("charge_counter", ::charge)

    val accessName = when (snapshot.accessMethod) {
        AdvancedBatterySnapshot.ACCESS_ADB -> "ADB"
        AdvancedBatterySnapshot.ACCESS_ROOT -> "root"
        AdvancedBatterySnapshot.ACCESS_SHIZUKU -> "Shizuku"
        else -> null
    }

    val status = serviceStatus?.takeUnless { it == BatteryInfo.STATUS_UNKNOWN }
        ?: sysfsStatus?.first?.takeUnless { it == BatteryInfo.STATUS_UNKNOWN } ?: serviceStatus
        ?: sysfsStatus?.first
    val plugType = plugged ?: snapshot.metadataValues.getOrNull(
        snapshot.metadataLabels.indexOf("dumpsys power / mPlugType"),
    )?.toIntOrNull()?.takeIf { it in setOf(0, 1, 2, 4) }

    return PrivilegedBatteryReading(
        percent = selectedField(
            "level",
            snapshot.reportedCapacityPercent?.takeIf { it in 0..100 }
                ?.let { it to snapshot.fieldSources["capacity"] }
                ?: servicePercent?.let { it to "dumpsys battery / level / scale" }
                ?: batteryField("capacity", ::percent),
        ),
        status = status,
        health = selectedField(
            "health",
            serviceHealth?.takeUnless { it.first == BatteryInfo.HEALTH_UNKNOWN }
                ?: sysfsHealth?.takeUnless { it.first == BatteryInfo.HEALTH_UNKNOWN }
                ?: serviceHealth ?: sysfsHealth,
        ),
        plugged = plugType,
        temperatureTenthsC = selectedField(
            "temperature",
            temperature(service["temperature"])?.let { it to "dumpsys battery / temperature" }
                ?: snapshot.thermalBatteryTemperature() ?: batteryField("temp", ::temperature),
        ),
        voltageMillivolts = selectedField(
            "voltage",
            service["voltage"]?.trim()?.toIntOrNull()
                ?.takeIf(BatteryVoltageValidator::isValidBroadcastMillivolts)
                ?.let { it to "dumpsys battery / voltage" } ?: batteryField(
                "voltage_now",
                BatteryVoltageValidator::normalizeSysfsVoltage,
            ),
        ),
        remainingChargeUah = selectedField("charge_counter", remainingCharge),
        currentNowUa = selectedField(
            "current_now",
            snapshot.currentNowUa?.takeIf(BatteryCurrent::isValidMicroAmps)
                ?.let { it to snapshot.fieldSources["current_now"] } ?: batteryField(
                "current_now",
                ::current,
            ),
        ),
        currentAverageUa = selectedField(
            "current_average",
            snapshot.currentAverageUa?.takeIf(BatteryCurrent::isValidMicroAmps)
                ?.let { it to snapshot.fieldSources["current_average"] }
                ?: batteryField("current_avg", ::current),
        ),
        fieldSources = if (accessName == null) fieldSources
        else buildMap {
            fieldSources.forEach { (key, source) -> put(key, "$accessName / $source") }
            if (status != null) put("status", accessName)
            if (plugType != null) put("plugged", accessName)
        },
        fieldMeasurementTimes = fieldSources.mapNotNull { (field, source) ->
            snapshot.sourceReadTimes[source]?.let { field to it }
        }.toMap(),
    )
}

internal class PrivilegedBatteryReader(
    private val collector: () -> AdvancedBatterySnapshot? = PrivilegedAccess::readBatterySnapshot,
    private val enabled: () -> Boolean = PrivilegedAccess::isMonitoringEnabled,
    private val accessRevision: () -> Long = { PrivilegedAccess.accessRevision },
    private val backgroundExecutor: Executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "PrivilegedBatteryReader").apply { isDaemon = true }
    },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    companion object {
        val shared by lazy { PrivilegedBatteryReader() }
        private const val REFRESH_INTERVAL_MS = 2_000L
        private const val CACHE_TTL_MS = 10_000L
    }

    private val lock = Any()
    private var revision: Long? = null
    private var cache: PrivilegedBatteryReading? = null
    private var cachedAtMillis = 0L
    private var lastRefreshAtMillis: Long? = null
    private var refreshInFlight = false
    private var requestId = 0L
    private val waiters = mutableListOf<(PrivilegedBatteryReading?) -> Unit>()

    fun read(): PrivilegedBatteryReading? = readInternal(null)

    fun cached(): PrivilegedBatteryReading? {
        val capturedRevision = accessRevision()
        val reading = synchronized(lock) {
            cache.takeIf {
                enabled() && revision == capturedRevision && clock() - cachedAtMillis in 0..CACHE_TTL_MS
            }
        }
        return reading?.takeIf { enabled() && capturedRevision == accessRevision() }
    }

    fun readWhenReady(allowCached: Boolean = true, onResult: (PrivilegedBatteryReading?) -> Unit) {
        readInternal(onResult, allowCached)
    }

    fun whenIdle(): CompletableFuture<Unit> {
        val result = CompletableFuture<Unit>()
        try {
            backgroundExecutor.execute { result.complete(Unit) }
        } catch (_: RuntimeException) {
            result.complete(Unit)
        }
        return result
    }

    private fun readInternal(
        onResult: ((PrivilegedBatteryReading?) -> Unit)?,
        allowCached: Boolean = true,
    ): PrivilegedBatteryReading? {
        var request: Pair<Long, Long>? = null
        var revoked = emptyList<(PrivilegedBatteryReading?) -> Unit>()
        var immediate = false
        var readingRevision = 0L
        val reading = synchronized(lock) {
            val currentRevision = accessRevision()
            readingRevision = currentRevision
            if (revision != currentRevision || !enabled()) revoked = invalidate(currentRevision)
            if (!enabled()) {
                immediate = onResult != null
                null
            } else {
                val now = clock()
                if (now - cachedAtMillis !in 0..CACHE_TTL_MS) cache = null
                val lastRefresh = lastRefreshAtMillis
                val refreshDue = lastRefresh == null || now - lastRefresh >= REFRESH_INTERVAL_MS
                if (onResult != null) {
                    if (cache == null || (!allowCached && (refreshInFlight || refreshDue))) waiters += onResult
                    else immediate = true
                }
                val mustResolve = onResult != null && cache == null
                if (!refreshInFlight &&
                    (mustResolve || lastRefresh == null || now - lastRefresh >= REFRESH_INTERVAL_MS)
                ) {
                    refreshInFlight = true
                    lastRefreshAtMillis = now
                    request = ++requestId to currentRevision
                }
                cache.takeIf { allowCached }
            }
        }
        deliver(revoked, null)
        if (immediate && onResult != null) deliver(listOf(onResult), reading, readingRevision)
        request?.let { (id, currentRevision) ->
            try {
                backgroundExecutor.execute { refresh(id, currentRevision) }
            } catch (_: RuntimeException) {
                val rejected = synchronized(lock) {
                    if (requestId != id) emptyList() else {
                        refreshInFlight = false
                        takeWaiters()
                    }
                }
                deliver(rejected, null)
            }
        }
        return reading?.takeIf { enabled() && accessRevision() == readingRevision }
    }

    private fun invalidate(currentRevision: Long): List<(PrivilegedBatteryReading?) -> Unit> {
        revision = currentRevision
        cache = null
        lastRefreshAtMillis = null
        refreshInFlight = false
        requestId++
        return takeWaiters()
    }

    private fun takeWaiters(): List<(PrivilegedBatteryReading?) -> Unit> = waiters.toList().also { waiters.clear() }

    private fun deliver(
        callbacks: List<(PrivilegedBatteryReading?) -> Unit>,
        reading: PrivilegedBatteryReading?,
        readingRevision: Long? = null,
    ) {
        for (callback in callbacks) {
            val available = reading?.takeIf {
                readingRevision == null || (enabled() && accessRevision() == readingRevision)
            }
            try {
                callback(available)
            } catch (_: RuntimeException) {
            }
        }
    }

    private fun refresh(id: Long, currentRevision: Long) {
        val allowed = synchronized(lock) {
            requestId == id && enabled() && accessRevision() == currentRevision
        }
        val collectedAtMillis = clock()
        val reading = if (allowed) {
            try {
                collector()?.let(::projectPrivilegedBatteryReading)
            } catch (_: Exception) {
                null
            }
        } else null
        var callbacks = emptyList<(PrivilegedBatteryReading?) -> Unit>()
        var result: PrivilegedBatteryReading? = null
        synchronized(lock) {
            if (requestId != id) return@synchronized
            refreshInFlight = false
            if (!enabled() || accessRevision() != currentRevision) {
                callbacks = invalidate(accessRevision())
                return@synchronized
            }
            val now = clock()
            lastRefreshAtMillis = now
            if (now - collectedAtMillis in 0..CACHE_TTL_MS && reading?.hasMeasurements() == true) {
                cache = reading
                cachedAtMillis = collectedAtMillis
                result = reading
            }
            callbacks = takeWaiters()
        }
        deliver(callbacks, result, currentRevision)
    }
}
