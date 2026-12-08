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
package codes.swistak.batterymonitor.privileged

import android.os.BatteryManager
import android.os.Parcel
import android.os.Process
import androidx.annotation.Keep
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import java.util.Base64

internal fun collectBatteryManagerWithoutContext(snapshot: AdvancedBatterySnapshot, forMonitoring: Boolean = false) {
    val now = { BatteryMeasurementTime.now() }
    val manager = runCatching {
        BatteryManager::class.java.getDeclaredConstructor().newInstance()
    }.getOrElse {
        AdvancedBatteryStatsCollector.recordBatteryManagerFailure(
            snapshot,
            now,
            allowPrivilegedBatteryApi = !forMonitoring,
            forMonitoring = forMonitoring,
        )
        return
    }
    AdvancedBatteryStatsCollector.collectBatteryManagerFields(
        snapshot,
        manager,
        allowPrivilegedBatteryApi = !forMonitoring,
        now = now,
        forMonitoring = forMonitoring,
    )
}

@Keep
internal object RootBatteryManager {
    private const val PREFIX = "BATTERY_MANAGER_SNAPSHOT="

    @JvmStatic
    fun main(args: Array<String>) {
        check(Process.myUid() == 0)
        val snapshot = AdvancedBatterySnapshot()
        collectBatteryManagerWithoutContext(snapshot)
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(snapshot.toBundle())
            println(PREFIX + Base64.getEncoder().encodeToString(parcel.marshall()))
        } finally {
            parcel.recycle()
        }
    }

    fun collect(
        snapshot: AdvancedBatterySnapshot,
        executor: CommandExecutor,
        installedApk: String,
        now: () -> BatteryMeasurementTime = { BatteryMeasurementTime.now() },
    ) {
        val quotedApk = "'${installedApk.replace("'", "'\\''")}'"
        val output = executor.runRaw(
            "CLASSPATH=$quotedApk /system/bin/app_process /system/bin ${javaClass.name}",
        )
        val readings =
            output?.lineSequence()?.firstOrNull { it.startsWith(PREFIX) }?.removePrefix(PREFIX)
                ?.let(::decode)
        if (readings == null) {
            AdvancedBatteryStatsCollector.recordBatteryManagerFailure(snapshot, now)
            return
        }
        merge(snapshot, readings)
    }

    private fun decode(encoded: String): AdvancedBatterySnapshot? = runCatching {
        val bytes = Base64.getDecoder().decode(encoded)
        val parcel = Parcel.obtain()
        try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            parcel.readBundle(AdvancedBatterySnapshot::class.java.classLoader)
                ?.let(AdvancedBatterySnapshot::fromBundle)
        } finally {
            parcel.recycle()
        }
    }.getOrNull()

    private fun merge(snapshot: AdvancedBatterySnapshot, readings: AdvancedBatterySnapshot) {
        snapshot.checks.putAll(readings.checks.filterKeys { it.startsWith("BatteryManager / ") })
        snapshot.sourceReadTimes.putAll(readings.sourceReadTimes)
        snapshot.metadataLabels.addAll(readings.metadataLabels)
        snapshot.metadataValues.addAll(readings.metadataValues)

        fun <T> mergeField(key: String, current: T?, reading: T?, assign: (T) -> Unit) {
            if (current != null) return
            readings.checks[key]?.let { snapshot.checks[key] = it }
            if (reading == null) return
            readings.fieldSources[key]?.let { snapshot.fieldSources[key] = it }
            assign(reading)
        }
        mergeField("charge_counter", snapshot.chargeCounterUah, readings.chargeCounterUah) {
            snapshot.chargeCounterUah = it
        }
        mergeField("current_now", snapshot.currentNowUa, readings.currentNowUa) {
            snapshot.currentNowUa = it
        }
        mergeField("current_average", snapshot.currentAverageUa, readings.currentAverageUa) {
            snapshot.currentAverageUa = it
        }
        mergeField("energy_counter", snapshot.energyCounterNwh, readings.energyCounterNwh) {
            snapshot.energyCounterNwh = it
        }
        mergeField("capacity", snapshot.reportedCapacityPercent, readings.reportedCapacityPercent) {
            snapshot.reportedCapacityPercent = it
        }
        mergeField(
            "state_of_health",
            snapshot.stateOfHealthPercent,
            readings.stateOfHealthPercent,
        ) {
            snapshot.stateOfHealthPercent = it
        }
        mergeField(
            "charge_time_remaining",
            snapshot.chargeTimeRemainingMs,
            readings.chargeTimeRemainingMs,
        ) {
            snapshot.chargeTimeRemainingMs = it
        }
        mergeField("charging_policy", snapshot.chargingPolicy, readings.chargingPolicy) {
            snapshot.chargingPolicy = it
        }
    }
}
