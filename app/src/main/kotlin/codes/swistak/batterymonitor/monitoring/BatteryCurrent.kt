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
package codes.swistak.batterymonitor.monitoring

import android.content.Context
import android.os.BatteryManager
import android.util.Log
import codes.swistak.batterymonitor.advancedstats.PowerSupplyReadPolicy
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherHuaweiKirin980Source
import codes.swistak.batterymonitor.common.getIntPropertyCompat
import codes.swistak.batterymonitor.common.readBoundedSysfsText
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageValidator
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.io.File
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10

internal data class BatteryCurrentReading(
    val microAmps: Long,
    val source: String?,
    val acquiredAt: BatteryMeasurementTime? = null,
)

private val powerSupplyDevice by lazy { OemDevice.current() }
internal val isHuaweiKirin980Battery: Boolean by lazy {
    OtherHuaweiKirin980Source.matches(powerSupplyDevice)
}

internal object BatteryCurrent {
    private const val LOG_TAG = "codes.swistak.batterymonitor - BatteryCurrent"
    private const val SYSFS_ROOT = "/sys/class/power_supply"
    private const val MAX_DISPLAY_DIGITS = 6
    private const val MAX_DECIMAL_PLACES = 3

    private var batteryManager: BatteryManager? = null
    private var multiplier = 1
    internal val appliedMultiplier get() = multiplier
    private var currentNowFile: File? = null
    private var currentAverageFile: File? = null

    private val huaweiGaugeVisible by lazy {
        runCatching { File(OtherHuaweiKirin980Source.GAUGE_IDENTITY_PATH).isFile }.getOrDefault(
            false,
        )
    }

    fun setContext(context: Context) {
        val appContext = context.applicationContext
        batteryManager = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    }

    fun setMultiplier(value: Int) {
        multiplier = value
    }

    internal fun readWithSource(
        average: Boolean,
        readAndroid: (Boolean) -> Long? = ::readAndroidSystem,
        readSysfs: (Boolean) -> BatteryCurrentReading? = ::readFileSystem,
        readPrivileged: () -> PrivilegedBatteryReading? = {
            if (PrivilegedAccess.isShellEnabled()) PrivilegedBatteryReader.shared.read() else null
        },
        readTime: () -> BatteryMeasurementTime = { BatteryMeasurementTime.now() },
    ): BatteryCurrentReading? {
        val acquiredAt = readTime()
        readAndroid(average)?.let {
            val property =
                if (average) "BATTERY_PROPERTY_CURRENT_AVERAGE" else "BATTERY_PROPERTY_CURRENT_NOW"
            return BatteryCurrentReading(it, "BatteryManager / $property", acquiredAt)
        }
        readSysfs(average)?.let { return it }
        val privileged = readPrivileged() ?: return null
        val value = if (average) privileged.currentAverageUa else privileged.currentNowUa
        val key = if (average) "current_average" else "current_now"
        return value?.let {
            BatteryCurrentReading(
                it,
                privileged.fieldSources[key],
                privileged.fieldMeasurementTimes[key],
            )
        }
    }

    internal suspend fun readVisibleCurrent(
        preferAverage: Boolean,
        read: (Boolean, () -> PrivilegedBatteryReading?) -> BatteryCurrentReading? = { average, privileged ->
            readWithSource(average, readPrivileged = privileged)
        },
        readPrivileged: () -> PrivilegedBatteryReading? = { PrivilegedBatteryReader.shared.read() },
        privilegedEnabled: () -> Boolean = PrivilegedAccess::isShellEnabled,
    ): BatteryCurrentReading? {
        val context = currentCoroutineContext()
        val privileged = {
            if (context.isActive && privilegedEnabled()) readPrivileged() else null
        }
        context.ensureActive()
        val average = if (preferAverage) read(true, privileged) else null
        context.ensureActive()
        val result = average ?: read(false, privileged)
        context.ensureActive()
        return result
    }

    internal fun readForMultiplierDetection(average: Boolean, onResult: (Double?) -> Unit) {
        val direct = readAndroidSystem(average) ?: readFileSystem(average)?.microAmps
        if (direct != null) {
            onResult(scaleMicroAmps(direct, appliedMultiplier = 1))
        } else if (PrivilegedAccess.isShellEnabled()) {
            PrivilegedBatteryReader.shared.readWhenReady { reading ->
                val raw = if (average) reading?.currentAverageUa else reading?.currentNowUa
                onResult(raw?.let { scaleMicroAmps(it, appliedMultiplier = 1) })
            }
        } else onResult(null)
    }

    private fun readAndroidSystem(average: Boolean): Long? {
        val manager = batteryManager ?: return null
        val property = if (average) {
            BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE
        } else {
            BatteryManager.BATTERY_PROPERTY_CURRENT_NOW
        }
        return try {
            manager.getIntPropertyCompat(property).takeUnless { it == Int.MIN_VALUE }?.toLong()
        } catch (error: RuntimeException) {
            Log.w(LOG_TAG, "Unable to read Android battery current", error)
            null
        }
    }

    private fun readFileSystem(average: Boolean): BatteryCurrentReading? {
        val cachedFile = if (average) currentAverageFile else currentNowFile
        val cachedValue = cachedFile?.let(::readCurrentFile)
        if (cachedValue != null) return cachedValue

        if (average) currentAverageFile = null else currentNowFile = null
        val discoveredFile = findCurrentFile(File(SYSFS_ROOT), average) ?: return null
        val reading = readCurrentFile(discoveredFile) ?: return null
        if (average) {
            currentAverageFile = discoveredFile
        } else {
            currentNowFile = discoveredFile
        }

        return reading
    }

    internal fun readCurrentFile(
        file: File,
        readTime: () -> BatteryMeasurementTime = { BatteryMeasurementTime.now() },
    ): BatteryCurrentReading? {
        val acquiredAt = readTime()
        return readLong(file)?.let { BatteryCurrentReading(it, file.path, acquiredAt) }
    }

    internal fun findCurrentFile(root: File, average: Boolean): File? {
        val fileName = if (average) "current_avg" else "current_now"
        val directories = try {
            root.listFiles()?.filter(File::isDirectory).orEmpty()
        } catch (e: SecurityException) {
            Log.d(LOG_TAG, "Unable to enumerate ${root.path}", e)
            emptyList()
        }

        return directories.asSequence().mapNotNull { directory ->
            val rank = batterySupplyRank(directory) ?: return@mapNotNull null
            RankedCurrentFile(File(directory, fileName), rank, directory.name.lowercase())
        }.sortedWith(compareBy<RankedCurrentFile> { it.rank }.thenBy { it.supplyName })
            .map { it.file }.firstOrNull { readLong(it) != null }
    }

    private fun batterySupplyRank(directory: File): Int? =
        batterySupplyRank(directory.name, readText(File(directory, "type")))

    internal fun batterySupplyRank(name: String, declaredType: String?): Int? {
        val supplyName = name.lowercase(Locale.ROOT)
        val hasBatteryType = declaredType.equals("Battery", ignoreCase = true)
        val hasFuelGaugeType = declaredType.equals("BMS", ignoreCase = true) || declaredType.equals(
            "Unknown",
            ignoreCase = true,
        )
        if (declaredType != null && !hasBatteryType && !hasFuelGaugeType) return null

        return when {
            supplyName == "battery" -> 0
            hasBatteryType -> 1
            supplyName == "bms" -> 2
            "battery" in supplyName -> 3
            "fuelgauge" in supplyName || "fuel-gauge" in supplyName -> 4
            supplyName.endsWith("_fg") || supplyName.endsWith("-fg") -> 5
            else -> null
        }
    }

    private fun readText(file: File): String? {
        return try {
            if (!file.isFile || !file.canRead()) return null
            file.readBoundedSysfsText(128)?.trim()?.takeIf(String::isNotEmpty)
        } catch (_: Exception) {
            null
        }
    }

    private fun readLong(file: File): Long? {
        return try {
            val legacyHuaweiCurrent =
                (file.path == "$SYSFS_ROOT/battery/current_now" || file.path == "$SYSFS_ROOT/Battery/current_now") &&
                    isHuaweiKirin980Battery
            if (legacyHuaweiCurrent && !huaweiGaugeVisible) return null
            if (!legacyHuaweiCurrent && file.path.startsWith("$SYSFS_ROOT/")) {
                val supply = file.parentFile?.name ?: return null
                if (!PowerSupplyReadPolicy.allows(supply, file.name, powerSupplyDevice)) return null
            }
            if (!file.isFile || !file.canRead()) return null
            val raw = file.readBoundedSysfsText(128)?.trim()?.toLongOrNull() ?: return null
            if (legacyHuaweiCurrent) OtherHuaweiKirin980Source.currentMicroAmps(raw)
            else raw.takeIf(::isValidMicroAmps)
        } catch (e: Exception) {
            Log.d(LOG_TAG, "Unable to read battery current from ${file.path}", e)
            null
        }
    }

    internal fun isValidMicroAmps(value: Long): Boolean = value != Int.MIN_VALUE.toLong() && value != Long.MIN_VALUE

    internal fun scaleMicroAmps(microAmps: Long, appliedMultiplier: Int = multiplier): Double {
        return microAmps.toDouble() * appliedMultiplier.toDouble() / 1000.0
    }

    internal fun powerWatts(millivolts: Int?, milliAmps: Double?): Double? {
        if (millivolts == null || !BatteryVoltageValidator.isValidBroadcastMillivolts(
                millivolts,
            ) || milliAmps == null ||
            !milliAmps.isFinite()
        ) return null
        return (millivolts.toDouble() * milliAmps / 1_000_000.0).takeIf { it.isFinite() }
    }

    internal fun formatWatts(watts: Double, locale: Locale, compact: Boolean = false): String {
        val sign = if (watts > 0) "+" else ""
        val format = if (compact) "%.1fW" else "%.2f\u00A0W"
        return sign + String.format(locale, format, if (watts == 0.0) 0.0 else watts)
    }

    internal fun formatMilliAmps(milliAmps: Double, locale: Locale = Locale.getDefault()): String {
        val absoluteValue = abs(milliAmps)
        val integerDigits = if (absoluteValue < 1.0) 1 else floor(log10(absoluteValue)).toInt() + 1
        val decimalPlaces = (MAX_DISPLAY_DIGITS - integerDigits).coerceIn(0, MAX_DECIMAL_PLACES)
        return DecimalFormat("0", DecimalFormatSymbols.getInstance(locale)).apply {
            isGroupingUsed = false
            minimumFractionDigits = 0
            maximumFractionDigits = decimalPlaces
            roundingMode = RoundingMode.HALF_UP
        }.format(if (milliAmps == 0.0) 0.0 else milliAmps)
    }

    private data class RankedCurrentFile(val file: File, val rank: Int, val supplyName: String)
}
