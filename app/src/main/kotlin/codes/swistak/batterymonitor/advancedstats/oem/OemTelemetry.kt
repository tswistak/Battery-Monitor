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

import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.FULL_BATTERY_PERCENT
import codes.swistak.batterymonitor.advancedstats.MAX_BATTERY_CAPACITY_MAH
import codes.swistak.batterymonitor.advancedstats.MAX_BATTERY_CAPACITY_UAH
import codes.swistak.batterymonitor.advancedstats.oem.providers.ComponentPac1934Provider
import codes.swistak.batterymonitor.advancedstats.oem.providers.ComponentQcomSleepProvider
import codes.swistak.batterymonitor.advancedstats.oem.providers.ComponentQtiEpmProvider
import codes.swistak.batterymonitor.advancedstats.oem.providers.ComponentRpmhProvider
import codes.swistak.batterymonitor.advancedstats.oem.providers.ComponentSamsungPmicProvider
import codes.swistak.batterymonitor.advancedstats.oem.providers.MediaTekMt6375Source
import codes.swistak.batterymonitor.advancedstats.oem.providers.MediaTekMt6878SwpmSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.MediaTekMt6895SwpmSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.MotorolaBatteryLogSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OnePlusQpnpSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OplusBatteryLogSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OplusChargeTimeLogSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OplusConfigfsSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OplusLifecycleSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OplusTermCoefficientSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherAsusRog7Source
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherAsusZenfone9Source
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherFairphone5Source
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherHuaweiDpmSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherHuaweiKirin980Source
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherLenovoSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherLgSm8150Source
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherNubiaNx679sSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherSonyHealthSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherSonyToneSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.PixelBatteryLifecycleSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.PixelBatterySource
import codes.swistak.batterymonitor.advancedstats.oem.providers.PixelOdpmSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.PixelResidencySource
import codes.swistak.batterymonitor.advancedstats.oem.providers.SamsungBatterySource
import codes.swistak.batterymonitor.advancedstats.oem.providers.SamsungFrameworkSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.SamsungSc27xxSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.VivoBatterySource
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiBatteryLogSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiChargePumpSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiLegacyGaugeSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiMtkChargerSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiMtkGaugeSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiQcomBatterySource
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiXmPowerMetadataSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.XiaomiXmPowerSource
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime

internal object OemTelemetry {
    // Keep the diagnostic payload comfortably below the shared Binder transaction limit.
    private const val MAX_READINGS = 360

    private const val MAX_PAYLOAD_CHARS = 100_000
    private const val OUTCOME_ALLOWANCE = 128

    private const val STATIC_TTL_MS = 10 * 60 * 1000L

    private data class StaticKey(val device: OemDevice, val uid: Int?, val id: String, val schema: String)

    private data class Cached(val saved: Long, val rows: List<OemReading>)

    private val appMetadata = LinkedHashMap<StaticKey, Cached>()

    fun collect(
        snapshot: AdvancedBatterySnapshot,
        access: OemReadTransport,
        providers: List<OemDataSource> = oemSources,
        frameworkOnly: Boolean = false,
        additional: List<OemDataSource> = emptyList(),
    ) {
        val readings = mutableListOf<OemReading>()
        var chars = 0
        val uid = snapshot.remoteUid.takeIf { it >= 0 }
        val backend = snapshot.accessMethod
        for (provider in (providers + additional).filter {
            (!frameworkOnly || it.frameworkDump) && it.matches(
                access.device,
            )
        }) {
            if (!access.active) {
                readings += collectionOutcome(
                    provider,
                    backend,
                    uid,
                    access.nowMillis,
                    OemAvailability.TRUNCATED,
                )
                break
            }
            val rows = collectProvider(provider, access, backend, uid)
            for (row in rows) {
                chars += row.raw.path.length + (
                    row.raw.value?.length
                        ?: 0
                    ) + row.measurements.sumOf {
                    it.metric.length + it.value.length + (it.note?.length ?: 0)
                }
                if (readings.size >= MAX_READINGS - 1 || chars > MAX_PAYLOAD_CHARS - OUTCOME_ALLOWANCE) {
                    readings += collectionOutcome(
                        provider,
                        backend,
                        uid,
                        access.nowMillis,
                        OemAvailability.TRUNCATED,
                    )
                    snapshot.oemReadings = readings
                    return
                }
                readings += row.checkRemainingCharge(snapshot)
            }
        }
        snapshot.oemReadings = readings
    }

    private fun OemReading.checkRemainingCharge(snapshot: AdvancedBatterySnapshot): OemReading {
        if (!raw.path.endsWith("/charge_now") || raw.value?.trim()?.toLongOrNull() != 0L) return this
        val supply = raw.path.removePrefix("/sys/class/power_supply/").substringBefore('/')
        val key = "$supply/capacity"
        val percent = snapshot.sysfsValues.getOrNull(snapshot.sysfsLabels.indexOf(key))?.trim()?.toIntOrNull()
        return if (percent !in 1..FULL_BATTERY_PERCENT) this else copy(
            measurements = measurements.map {
                if (it.metric != "charge_remaining") it else it.copy(
                    metric = "charge_now",
                    sensitivity = OemSensitivity.RAW,
                    note = "Excluded because the same gauge reported a nonzero battery level.",
                )
            },
        )
    }

    private fun collectProvider(
        provider: OemDataSource,
        access: OemReadTransport,
        backend: String?,
        uid: Int?,
    ): List<OemReading> {
        val key = StaticKey(access.device, uid, provider.id, provider.schema)
        val now = access.nowMillis
        val canCache = provider.static && backend == "App UID"
        if (canCache) synchronized(appMetadata) {
            appMetadata[key]?.takeIf { now - it.saved in 0 until STATIC_TTL_MS }
                ?.let { return it.rows }
        }
        val raw = try {
            provider.collect(access).distinctBy(OemRaw::path)
        } catch (_: RuntimeException) {
            return listOf(collectionOutcome(provider, backend, uid, now, OemAvailability.FAILED))
        }
        val parsed = try {
            provider.interpret(raw.filter { it.availability == OemAvailability.SUCCESS })
                .groupBy(OemMeasurement::path)
        } catch (_: RuntimeException) {
            return raw.map { entry ->
                val value = if (entry.availability == OemAvailability.SUCCESS) {
                    entry.copy(availability = OemAvailability.MALFORMED)
                } else entry
                OemReading(
                    provider.id,
                    provider.schema,
                    value,
                    emptyList(),
                    backend,
                    uid,
                    entry.time,
                )
            }
        }
        val rows = raw.map { entry ->
            OemReading(
                provider.id,
                provider.schema,
                entry,
                parsed[entry.path].orEmpty(),
                backend,
                uid,
                entry.time,
            )
        }
        if (canCache && rows.any { it.raw.availability == OemAvailability.SUCCESS } && rows.all {
                it.raw.availability in setOf(
                    OemAvailability.SUCCESS,
                    OemAvailability.MISSING,
                    OemAvailability.UNSUPPORTED,
                )
            }
        ) {
            synchronized(appMetadata) {
                if (appMetadata.size >= 8) appMetadata.remove(appMetadata.keys.first())
                appMetadata[key] = Cached(now, rows)
            }
        }
        return rows
    }

    private fun collectionOutcome(
        provider: OemDataSource,
        backend: String?,
        uid: Int?,
        now: Long,
        status: OemAvailability,
    ): OemReading {
        val time = BatteryMeasurementTime(now)
        val raw = OemRaw("collection / ${provider.id}", availability = status, time = time)
        return OemReading(provider.id, provider.schema, raw, emptyList(), backend, uid, time)
    }

    fun fillBatteryStatistics(snapshot: AdvancedBatterySnapshot) {
        val populated = mutableSetOf<OemBatteryStatistic>()
        for (reading in snapshot.oemReadings) {
            if (reading.retained || reading.raw.availability != OemAvailability.SUCCESS ||
                reading.raw.sourceTimestampMillis != null
            ) continue
            val time = reading.raw.time ?: continue
            for (measurement in reading.measurements) {
                val statistic = measurement.batteryStatistic ?: continue
                if (statistic in populated || measurement.scope != OemScope.BATTERY || !reading.isPublicInterpretation(
                        measurement,
                    ) || measurement.sourceTimestampMillis != null || measurement.kind !in setOf(
                        OemKind.MEASUREMENT,
                        OemKind.METADATA,
                        OemKind.COUNTER,
                    )
                ) continue
                val value = measurement.value.toLongOrNull() ?: continue
                val field = when (statistic) {
                    OemBatteryStatistic.FULL_CHARGE -> {
                        if (snapshot.fullChargeUah != null) continue
                        snapshot.fullChargeUah =
                            positiveMicroAmpHours(value, measurement.unit) ?: continue
                        "charge_full"
                    }

                    OemBatteryStatistic.DESIGN_CHARGE -> {
                        if (snapshot.designChargeUah != null) continue
                        snapshot.designChargeUah =
                            positiveMicroAmpHours(value, measurement.unit) ?: continue
                        "charge_full_design"
                    }

                    OemBatteryStatistic.CYCLE_COUNT -> {
                        if (snapshot.cycleCount != null || value < 0 || measurement.unit != OemUnit.COUNT) continue
                        snapshot.cycleCount = value
                        "cycle_count"
                    }

                    OemBatteryStatistic.STATE_OF_HEALTH -> {
                        if (snapshot.stateOfHealthPercent != null || value !in 0..100 ||
                            measurement.unit != OemUnit.PERCENT
                        ) continue
                        snapshot.stateOfHealthPercent = value.toInt()
                        "state_of_health"
                    }
                }
                populated += statistic
                snapshot.fieldSources[field] = reading.raw.path
                snapshot.sourceReadTimes[reading.raw.path] = time
                snapshot.recordCheck(reading.raw.path, listOf(field), time, failed = false)
            }
        }
    }

    private fun positiveMicroAmpHours(value: Long, unit: OemUnit): Long? {
        if (value <= 0) return null
        return when (unit) {
            OemUnit.UAh -> value.takeIf { it <= MAX_BATTERY_CAPACITY_UAH }
            OemUnit.MAh -> value.takeIf { it <= MAX_BATTERY_CAPACITY_MAH }?.times(1000)
            else -> null
        }
    }

    private val oemSources = listOf(
        OnePlusQpnpSource.LEGACY,
        OnePlusQpnpSource.GEN3,
        OplusConfigfsSource,
        OplusLifecycleSource,
        OplusBatteryLogSource,
        OplusTermCoefficientSource,
        XiaomiQcomBatterySource,
        XiaomiChargePumpSource,
        XiaomiLegacyGaugeSource,
        XiaomiMtkGaugeSource,
        XiaomiMtkChargerSource,
        XiaomiXmPowerSource,
        XiaomiXmPowerMetadataSource,
        SamsungBatterySource,
        SamsungFrameworkSource,
        SamsungSc27xxSource,
        PixelBatterySource,
        PixelBatteryLifecycleSource,
        VivoBatterySource,
        MediaTekMt6375Source,
        OtherAsusZenfone9Source,
        OtherAsusRog7Source,
        OtherHuaweiKirin980Source,
        OtherLgSm8150Source,
        OtherSonyHealthSource,
        OtherSonyToneSource,
        OtherNubiaNx679sSource,
        OtherFairphone5Source,
        OtherLenovoSource,
        MotorolaBatteryLogSource,
        XiaomiBatteryLogSource,
        OplusChargeTimeLogSource,
        PixelOdpmSource,
        PixelResidencySource,
        ComponentQtiEpmProvider,
        ComponentPac1934Provider,
        ComponentRpmhProvider,
        ComponentQcomSleepProvider,
        ComponentSamsungPmicProvider,
        MediaTekMt6878SwpmSource,
        MediaTekMt6895SwpmSource,
        OtherHuaweiDpmSource,
    )
}
