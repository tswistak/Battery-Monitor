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
package codes.swistak.batterymonitor.advancedstats.oem.providers

import android.annotation.SuppressLint
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import androidx.annotation.Keep
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import java.lang.reflect.InvocationTargetException
import java.util.Base64
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal object OtherLenovoSource : OemDataSource {
    override val id = "lenovo_battery_hal"
    override val schema = "aidl-v5"

    override fun matches(device: OemDevice) = device.isBrand("lenovo", "legion")
    override fun collect(access: OemReadAccess) = access.lenovoBattery()

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.mapNotNull {
        val value = it.successValue() ?: return@mapNotNull null
        val getter =
            lenovoGetters.firstOrNull { getter -> getter.path == it.path } ?: return@mapNotNull null
        getter.measurement(value)
    }

    fun readFrom(executor: CommandExecutor?, installedApk: String?): List<OemRaw> {
        if (executor == null) return readLenovoWithTimeout()
        if (installedApk == null) return lenovoOutcome(OemAvailability.UNSUPPORTED)
        val quotedApk = "'${installedApk.replace("'", "'\\''")}'"
        val command =
            "CLASSPATH=$quotedApk /system/bin/app_process /system/bin ${LenovoBatteryProcess::class.java.name}"
        val output = executor.runRaw(command) ?: return lenovoOutcome(OemAvailability.FAILED)
        return output.lineSequence().filter { it.startsWith(LENOVO_PREFIX) }
            .mapNotNull { decodeLenovoRecord(it.removePrefix(LENOVO_PREFIX)) }
            .take(lenovoGetters.size + 2).toList().ifEmpty { lenovoOutcome(OemAvailability.FAILED) }
    }
}

private const val LENOVO_DESCRIPTOR = "vendor.lenovo.hardware.battery.IBattery"
private const val LENOVO_INSTANCE = "$LENOVO_DESCRIPTOR/default"
private const val LENOVO_PATH = "binder:$LENOVO_INSTANCE"
private const val LENOVO_VERSION_CODE = IBinder.LAST_CALL_TRANSACTION
private const val LENOVO_HASH_CODE = IBinder.LAST_CALL_TRANSACTION - 1
private const val LENOVO_VERSION = "5"
private const val LENOVO_HASH = "7ecc7f65d867ea475e72a3598c065dd7e5c303dc"
private const val LENOVO_PREFIX = "LENOVO_BATTERY="
private const val MAX_HAL_STRING = 256
private val lenovoPaths by lazy {
    lenovoGetters.mapTo(mutableSetOf(LENOVO_PATH)) { it.path } + setOf(
        "$LENOVO_PATH/getInterfaceVersion",
        "$LENOVO_PATH/getInterfaceHash",
    )
}

private enum class ReplyType { INT, LONG, STRING }

private data class LenovoGetter(
    val code: Int,
    val name: String,
    val type: ReplyType = ReplyType.INT,
    val index: Int? = null,
    val metric: String = name,
    val unit: OemUnit = OemUnit.UNKNOWN,
    val kind: OemKind = OemKind.MEASUREMENT,
    val scope: OemScope = OemScope.BATTERY,
    val min: Long = 0,
    val max: Long = Int.MAX_VALUE.toLong(),
) {
    val path: String get() = "$LENOVO_PATH/$name" + (index?.let { "($it)" } ?: "")

    fun measurement(value: String): OemMeasurement? {
        val normalized = when {
            unit == OemUnit.UNKNOWN && scope == OemScope.BATTERY -> return null

            type == ReplyType.STRING -> value.takeIf(String::isNotBlank) ?: return null

            else -> {
                val number = value.toLongOrNull()?.takeIf { it in min..max } ?: return null
                if (unit == OemUnit.CELSIUS) number.toBigDecimal().movePointLeft(1).toPlainString()
                else number.toString()
            }
        }
        return OemMeasurement(
            metric,
            path,
            normalized,
            unit,
            kind,
            scope,
            index?.toString(),
            sensitivity = if (unit == OemUnit.UNKNOWN ||
                type == ReplyType.STRING
            ) OemSensitivity.RAW else OemSensitivity.PUBLIC,
        )
    }
}

// Getter signatures and transaction codes come from the pinned V5-ndk interface reconstruction.
// The backend documents direct power_supply forwarding for the aggregate and the two port readings.
private val lenovoGetters = listOf(
    LenovoGetter(18, "getBatterySOH"),
    LenovoGetter(
        27,
        "getBatteryCycleCount",
        metric = "cycle_count",
        unit = OemUnit.COUNT,
        kind = OemKind.COUNTER,
    ),
    LenovoGetter(
        26,
        "getBatteryTemperature",
        metric = "temperature",
        unit = OemUnit.CELSIUS,
        min = -1_000,
    ),
    LenovoGetter(28, "getBatteryVoltage", metric = "voltage", unit = OemUnit.UV, min = 1),
    LenovoGetter(
        29,
        "getBatteryCurrent",
        metric = "current_now",
        unit = OemUnit.UA,
        min = Int.MIN_VALUE.toLong() + 1,
    ),
    LenovoGetter(
        50,
        "getBatteryChargeFull",
        metric = "charge_full",
        unit = OemUnit.UAh,
        kind = OemKind.ESTIMATE,
        min = 1,
    ),
    LenovoGetter(
        51,
        "getBatteryChargeFullDesign",
        metric = "charge_full_design",
        unit = OemUnit.UAh,
        kind = OemKind.METADATA,
        min = 1,
    ),
    LenovoGetter(
        49,
        "getBatteryChargeCounter",
        metric = "charge_counter",
        unit = OemUnit.UAh,
        kind = OemKind.COUNTER,
    ),
    LenovoGetter(
        48,
        "getBatteryCapacity",
        metric = "gauge_soc",
        unit = OemUnit.PERCENT,
        kind = OemKind.ESTIMATE,
        max = 100,
    ),
    LenovoGetter(
        22,
        "getBatteryTimeToFullNow",
        ReplyType.LONG,
        metric = "time_to_full",
        unit = OemUnit.SECONDS,
        kind = OemKind.ESTIMATE,
        min = 1,
    ),
    LenovoGetter(
        23,
        "getBatteryTimeToEmptyNow",
        ReplyType.LONG,
        metric = "time_to_empty",
        unit = OemUnit.SECONDS,
        kind = OemKind.ESTIMATE,
        min = 1,
    ),
    LenovoGetter(
        41,
        "getBypassLevel",
        metric = "bypass_level",
        kind = OemKind.LIMIT,
        scope = OemScope.CHARGER,
    ),
    LenovoGetter(
        15,
        "getMaxBatteryChargingLevel",
        metric = "charging_level_limit",
        kind = OemKind.LIMIT,
        scope = OemScope.CHARGER,
    ),
) + (1..2).flatMap { pack ->
    listOf(
        LenovoGetter(
            33,
            "getBatterySOHForNum",
            index = pack,
            metric = "pack_soh",
            scope = OemScope.PACK,
        ),
        LenovoGetter(
            36,
            "getBatteryVoltageForNum",
            index = pack,
            metric = "pack_voltage",
            scope = OemScope.PACK,
        ),
        LenovoGetter(
            37,
            "getBatteryCurrentForNum",
            index = pack,
            metric = "pack_current",
            scope = OemScope.PACK,
            min = Int.MIN_VALUE.toLong() + 1,
        ),
        LenovoGetter(
            38,
            "getBatteryTemperatureForNum",
            index = pack,
            metric = "pack_temperature",
            scope = OemScope.PACK,
            min = Int.MIN_VALUE.toLong() + 1,
        ),
        LenovoGetter(
            39,
            "getBatteryManufacturerForNum",
            ReplyType.STRING,
            pack,
            "pack_manufacturer",
            OemUnit.NONE,
            OemKind.METADATA,
            OemScope.PACK,
        ),
        LenovoGetter(
            32,
            "getBatteryProduceDateForNum",
            ReplyType.STRING,
            pack,
            "pack_manufacture_date",
            OemUnit.NONE,
            OemKind.METADATA,
            OemScope.PACK,
        ),
        LenovoGetter(
            31,
            "getBatteryActivateDateForNum",
            ReplyType.STRING,
            pack,
            "pack_activation_date",
            OemUnit.NONE,
            OemKind.METADATA,
            OemScope.PACK,
        ),
    )
} + (1..2).flatMap { port ->
    listOf(
        LenovoGetter(
            20,
            "getPortxVoltageNow",
            index = port,
            metric = "input_voltage",
            unit = OemUnit.UV,
            scope = OemScope.INPUT_PORT,
        ),
        LenovoGetter(
            21,
            "getPortxCurrentNow",
            index = port,
            metric = "input_current",
            unit = OemUnit.UA,
            scope = OemScope.INPUT_PORT,
            min = Int.MIN_VALUE.toLong() + 1,
        ),
    )
}

private val lenovoWorker by lazy {
    ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "battery-lenovo-hal").apply { isDaemon = true }
    }
}

private fun lenovoOutcome(availability: OemAvailability) =
    listOf(OemRaw(LENOVO_PATH, availability = availability, time = BatteryMeasurementTime.now()))

private fun readLenovoWithTimeout(): List<OemRaw> {
    if (Thread.currentThread().isInterrupted) return lenovoOutcome(OemAvailability.FAILED)
    val pending =
        runCatching { lenovoWorker.submit(::readLenovoBinder) }.getOrNull() ?: return lenovoOutcome(
            OemAvailability.NOT_READY,
        )
    return try {
        pending.get(3, TimeUnit.SECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        lenovoOutcome(OemAvailability.FAILED)
    } catch (_: Exception) {
        lenovoOutcome(OemAvailability.FAILED)
    } finally {
        pending.cancel(true)
    }
}

@SuppressLint("PrivateApi")
private fun readLenovoBinder(): List<OemRaw> {
    val binder = try {
        Class.forName("android.os.ServiceManager").getMethod("checkService", String::class.java)
            .invoke(null, LENOVO_INSTANCE) as? IBinder
    } catch (failure: Exception) {
        return lenovoOutcome(
            when (if (failure is InvocationTargetException) failure.targetException else failure) {
                is SecurityException -> OemAvailability.INACCESSIBLE
                is ReflectiveOperationException -> OemAvailability.UNSUPPORTED
                else -> OemAvailability.FAILED
            },
        )
    } ?: return lenovoOutcome(OemAvailability.FAILED)
    return readLenovoService(binder)
}

internal fun readLenovoService(binder: IBinder): List<OemRaw> = buildList {
    val descriptor = try {
        binder.interfaceDescriptor
    } catch (_: SecurityException) {
        addAll(lenovoOutcome(OemAvailability.INACCESSIBLE))
        return@buildList
    } catch (_: Exception) {
        addAll(lenovoOutcome(OemAvailability.FAILED))
        return@buildList
    }
    if (descriptor != LENOVO_DESCRIPTOR) {
        addAll(lenovoOutcome(OemAvailability.UNSUPPORTED))
        return@buildList
    }
    val version = transactLenovo(
        binder,
        LENOVO_VERSION_CODE,
        "$LENOVO_PATH/getInterfaceVersion",
        ReplyType.INT,
    )
    add(version)
    if (version.successValue() != LENOVO_VERSION) {
        if (version.availability == OemAvailability.SUCCESS) addAll(lenovoOutcome(OemAvailability.UNSUPPORTED))
        return@buildList
    }
    val hash =
        transactLenovo(binder, LENOVO_HASH_CODE, "$LENOVO_PATH/getInterfaceHash", ReplyType.STRING)
    add(hash)
    if (hash.successValue() != LENOVO_HASH) {
        if (hash.availability == OemAvailability.SUCCESS) addAll(lenovoOutcome(OemAvailability.UNSUPPORTED))
        return@buildList
    }
    for (getter in lenovoGetters) {
        if (Thread.currentThread().isInterrupted) break
        if (!binder.isBinderAlive) {
            addAll(lenovoOutcome(OemAvailability.FAILED))
            break
        }
        add(transactLenovo(binder, getter.code, getter.path, getter.type, getter.index))
    }
}

private fun transactLenovo(binder: IBinder, code: Int, path: String, type: ReplyType, index: Int? = null): OemRaw {
    val time = BatteryMeasurementTime.now()
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    return try {
        data.writeInterfaceToken(LENOVO_DESCRIPTOR)
        index?.let(data::writeInt)
        if (!binder.transact(code, data, reply, 0)) {
            OemRaw(path, availability = OemAvailability.UNSUPPORTED, time = time)
        } else {
            reply.readException()
            val enoughData =
                reply.dataAvail() >= if (type == ReplyType.LONG) Long.SIZE_BYTES else Int.SIZE_BYTES
            val value = if (enoughData) when (type) {
                ReplyType.INT -> reply.readInt().toString()
                ReplyType.LONG -> reply.readLong().toString()
                ReplyType.STRING -> reply.readString()
            } else null
            when {
                !enoughData -> OemRaw(path, availability = OemAvailability.MALFORMED, time = time)

                value.isNullOrEmpty() -> OemRaw(
                    path,
                    availability = OemAvailability.NOT_READY,
                    time = time,
                )

                value.length > MAX_HAL_STRING -> OemRaw(
                    path,
                    availability = OemAvailability.TRUNCATED,
                    time = time,
                )

                else -> OemRaw(path, value, time = time)
            }
        }
    } catch (_: SecurityException) {
        OemRaw(path, availability = OemAvailability.INACCESSIBLE, time = time)
    } catch (_: UnsupportedOperationException) {
        OemRaw(path, availability = OemAvailability.UNSUPPORTED, time = time)
    } catch (_: Exception) {
        OemRaw(path, availability = OemAvailability.FAILED, time = time)
    } finally {
        data.recycle()
        reply.recycle()
    }
}

@Keep
internal object LenovoBatteryProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        check(args.isEmpty() && Process.myUid() == 0)
        for ((path, value1, availability, time) in readLenovoWithTimeout()) {
            val value =
                value1?.toByteArray(Charsets.UTF_8)?.let { Base64.getEncoder().encodeToString(it) }
                    .orEmpty()
            println(
                LENOVO_PREFIX + listOf(
                    path,
                    availability.name,
                    time?.wallMillis,
                    time?.elapsedMillis,
                    value,
                ).joinToString("\t"),
            )
        }
    }
}

private fun decodeLenovoRecord(line: String): OemRaw? {
    val fields = line.split('\t', limit = 5)
    if (fields.size != 5 || fields[0] !in lenovoPaths) return null
    val availability = OemAvailability.entries.firstOrNull { it.name == fields[1] } ?: return null
    val wall = fields[2].toLongOrNull() ?: return null
    val elapsed = fields[3].toLongOrNull()
    val value = fields[4].takeIf(String::isNotEmpty)?.let { encoded ->
        runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrNull()
    }
    if (availability == OemAvailability.SUCCESS && (value.isNullOrEmpty() || value.length > MAX_HAL_STRING)) return null
    return OemRaw(fields[0], value, availability, BatteryMeasurementTime(wall, elapsed))
}
