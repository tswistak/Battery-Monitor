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
package codes.swistak.batterymonitor.advancedstats.oem

import android.os.Build
import codes.swistak.batterymonitor.advancedstats.oem.providers.GoogleBmsCharging
import codes.swistak.batterymonitor.advancedstats.oem.providers.OnePlusQpnpChargerSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OnePlusQpnpSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OplusConfigfsSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.PixelBatterySource
import codes.swistak.batterymonitor.advancedstats.oem.providers.SamsungProtectionSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.SamsungSm8550Source
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime

internal data class OemDevice(
    val manufacturer: String = "",
    val brand: String = "",
    val model: String = "",
    val device: String = "",
    val product: String = "",
    val board: String = "",
    val hardware: String = "",
    val soc: String = "",
) {
    fun isBrand(vararg names: String): Boolean = names.any { it.equals(manufacturer, true) || it.equals(brand, true) }

    fun matchesHardware(vararg names: String): Boolean =
        listOf(model, device, product, board, hardware, soc).any { field ->
            names.any { it.equals(field, true) }
        }

    companion object {
        fun current() = OemDevice(
            Build.MANUFACTURER.orEmpty(),
            Build.BRAND.orEmpty(),
            Build.MODEL.orEmpty(),
            Build.DEVICE.orEmpty(),
            Build.PRODUCT.orEmpty(),
            Build.BOARD.orEmpty(),
            Build.HARDWARE.orEmpty(),
            if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "",
        )
    }
}

internal interface OemDataSource {
    val id: String
    val schema: String get() = "1"
    val static: Boolean get() = false
    val frameworkDump: Boolean get() = false
    fun matches(device: OemDevice): Boolean
    fun collect(access: OemReadAccess): List<OemRaw>
    fun interpret(raw: List<OemRaw>): List<OemMeasurement>
}

internal const val BMS_DRIVER = "/sys/class/power_supply/bms/device/uevent"

internal interface OemReadAccess {
    val manualBatteryEntries: Set<String>? get() = null

    val bmsDriver: OemRaw?
        get() {
            val raw = files(listOf(BMS_DRIVER), multiline = true).singleOrNull() ?: return null
            if (raw.availability != OemAvailability.SUCCESS) return null
            val lines = raw.value?.trim()?.lines() ?: return null
            val identity = lines.firstOrNull { it.startsWith("DRIVER=") }
                ?: lines.firstOrNull { it.startsWith("OF_COMPATIBLE_0=") }
            return identity?.let { raw.copy(value = it) }
        }

    val device: OemDevice
    val nowMillis: Long get() = System.currentTimeMillis()
    fun files(paths: List<String>, multiline: Boolean = false): List<OemRaw>
    fun entries(path: String): List<String>
    fun binary(path: String): OemRaw = OemRaw(path, availability = OemAvailability.UNSUPPORTED)
    fun binaries(paths: List<String>): List<OemRaw> = paths.map(::binary)
    fun log(tags: List<String>): OemRaw = OemRaw("logcat", availability = OemAvailability.UNSUPPORTED)

    fun batteryDump(keys: Set<String>): List<OemRaw> = emptyList()
    fun probe(probe: DiagnosticProbe): List<OemRaw> = emptyList()

    fun batteryExtras(keys: Set<String>): List<OemRaw> = emptyList()
    fun lenovoBattery(): List<OemRaw> = emptyList()
}

internal enum class OemAvailability {
    SUCCESS,
    MISSING,
    INACCESSIBLE,
    UNSUPPORTED,
    MALFORMED,
    NOT_READY,
    EXCLUDED,
    FAILED,
    TRUNCATED,
    STALE,
}

internal enum class OemSensitivity { PUBLIC, RAW, IDENTIFIER }

internal enum class OemClock { WALL, BOOT }

internal enum class OemKind { MEASUREMENT, ESTIMATE, LIMIT, METADATA, COUNTER, STATE, MODEL }

internal enum class OemScope { BATTERY, PACK, CELL, INPUT_PORT, CHARGER, RAIL, COMPONENT }

internal val OemMeasurement.isComponentEnergyOrPower: Boolean
    get() = (scope == OemScope.RAIL || scope == OemScope.COMPONENT) && kind in componentReadingKinds &&
        unit in componentReadingUnits

private val componentReadingKinds = setOf(OemKind.MEASUREMENT, OemKind.ESTIMATE, OemKind.COUNTER)
private val componentReadingUnits = setOf(
    OemUnit.MICROWATTS,
    OemUnit.MILLIWATTS,
    OemUnit.WATTS,
    OemUnit.NANOJOULES,
    OemUnit.MICROJOULES,
    OemUnit.MILLIJOULES,
    OemUnit.JOULES,
    OemUnit.MWATT_HOURS,
    OemUnit.NWATT_HOURS,
)

internal enum class OemBatteryStatistic { FULL_CHARGE, DESIGN_CHARGE, CYCLE_COUNT, STATE_OF_HEALTH }

@Suppress("unused")
internal enum class OemUnit(val symbol: String?) {
    UNKNOWN(null),
    NONE(""),
    PERCENT("%"),
    UAh("µAh"),
    UA("µA"),
    UV("µV"),
    MV("mV"),
    MA("mA"),
    MAh("mAh"),
    MICRO_OHM(
        "µΩ",
    ),
    MILLI_OHM("mΩ"),
    OHM("Ω"),
    CELSIUS("°C"),
    SECONDS("s"),
    MILLISECONDS("ms"),
    MICROSECONDS("µs"),
    NANOSECONDS(
        "ns",
    ),
    MICROWATTS("µW"),
    MILLIWATTS("mW"),
    WATTS("W"),
    MICROJOULES("µJ"),
    MILLIJOULES("mJ"),
    NANOJOULES(
        "nJ",
    ),
    MWATT_HOURS("mWh"),
    NWATT_HOURS("nWh"),
    HERTZ("Hz"),
    KILOHERTZ("kHz"),
    JOULES("J"),
    BYTES("B"),
    COUNT(
        "",
    ),
    UNIX_SECONDS("s since Unix epoch"),
}

internal data class OemRaw(
    val path: String,
    val value: String? = null,
    val availability: OemAvailability = if (value == null) OemAvailability.FAILED else OemAvailability.SUCCESS,
    val time: BatteryMeasurementTime? = null,
    val sourceTimestampMillis: Long? = null,
    val sensitivity: OemSensitivity = OemSensitivity.RAW,
    val sourceClock: OemClock = OemClock.WALL,
)

internal data class OemMeasurement(
    val metric: String,
    val path: String,
    val value: String,
    val unit: OemUnit = OemUnit.UNKNOWN,
    val kind: OemKind = OemKind.MEASUREMENT,
    val scope: OemScope = OemScope.BATTERY,
    val channel: String? = null,
    val note: String? = null,
    val sensitivity: OemSensitivity = OemSensitivity.PUBLIC,
    val sourceTimestampMillis: Long? = null,
    val durationMillis: Long? = null,
    val counterEpochMillis: Long? = null,
    val batteryStatistic: OemBatteryStatistic? = null,
    val sourceClock: OemClock = OemClock.WALL,
)

private val chargingProviders =
    setOf(SamsungProtectionSource.id, SamsungSm8550Source().id, OnePlusQpnpChargerSource().id)

internal fun isChargingDiagnostic(provider: String, path: String): Boolean = when (provider) {
    PixelBatterySource.id -> path in GoogleBmsCharging.paths
    OplusConfigfsSource.id -> path == "/sys/class/oplus_chg/battery/charge_technology"
    else -> provider in chargingProviders
}

internal data class OemReading(
    val provider: String,
    val schema: String,
    val raw: OemRaw,
    val measurements: List<OemMeasurement>,
    val backend: String?,
    val uid: Int?,
    val attempt: BatteryMeasurementTime?,
    val retained: Boolean = false,
    val latestAvailability: OemAvailability = raw.availability,
) {
    val key: String get() = "$provider / $schema / $backend / $uid / ${raw.path}"

    val hasReading: Boolean get() = raw.value != null || measurements.isNotEmpty()

    val chargingDiagnostic: Boolean get() = isChargingDiagnostic(provider, raw.path)

    private val current: Boolean
        get() = !retained && latestAvailability == OemAvailability.SUCCESS &&
            raw.availability == OemAvailability.SUCCESS

    fun isPublicInterpretation(measurement: OemMeasurement): Boolean =
        measurement.sensitivity == OemSensitivity.PUBLIC && raw.sensitivity != OemSensitivity.IDENTIFIER &&
            measurement.unit != OemUnit.UNKNOWN && (!chargingDiagnostic || current)

    // Include unsuccessful reads when an earlier compatible sample can be retained.
    fun retaining(previous: OemReading?): OemReading {
        if (previous?.raw?.value == null ||
            previous.raw.path.startsWith("logcat / ") || previous.raw.availability != OemAvailability.SUCCESS
        ) return this
        // Keep the legacy gauge's startup values as evidence, even after an earlier good sample.
        val canRetain = latestAvailability == OemAvailability.FAILED ||
            (latestAvailability == OemAvailability.NOT_READY && provider != OnePlusQpnpSource.LEGACY.id)
        return if (canRetain && !chargingDiagnostic) {
            copy(raw = previous.raw, measurements = previous.measurements, retained = true)
        } else this
    }
}
