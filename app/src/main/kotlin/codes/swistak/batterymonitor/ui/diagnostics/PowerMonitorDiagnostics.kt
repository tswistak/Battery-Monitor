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
package codes.swistak.batterymonitor.ui.diagnostics

import androidx.annotation.StringRes
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorDiscovery
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorStatus

@get:StringRes
internal val PowerMonitorStatus.label: Int
    get() = when (this) {
        PowerMonitorStatus.UNSUPPORTED -> R.string.diag_power_monitor_unsupported
        PowerMonitorStatus.UNCHECKED -> R.string.diag_power_monitor_unchecked
        PowerMonitorStatus.RUNNING -> R.string.diag_power_monitor_running
        PowerMonitorStatus.EMPTY -> R.string.diag_power_monitor_empty
        PowerMonitorStatus.FILTERED -> R.string.diag_power_monitor_filtered
        PowerMonitorStatus.AVAILABLE -> R.string.diag_power_monitor_available
        PowerMonitorStatus.TIMEOUT -> R.string.diag_power_monitor_timeout
        PowerMonitorStatus.PROVIDER_FAILED -> R.string.diag_power_monitor_provider_failed
        PowerMonitorStatus.PLATFORM_FAILED -> R.string.diag_power_monitor_platform_failed
        PowerMonitorStatus.DENIED -> R.string.diag_power_monitor_denied
        PowerMonitorStatus.READ_FAILED -> R.string.diag_component_unavailable
        PowerMonitorStatus.READ_TIMEOUT -> R.string.diag_power_monitor_read_timeout
    }

internal fun ComponentMonitorState.withDiscovery(result: PowerMonitorDiscovery): ComponentMonitorState {
    val retained = if (!result.available && result.channels.isEmpty()) {
        discovery.copy(available = false, status = result.status, detectionMillis = result.detectionMillis)
    } else result
    val current = retained.channels
    val failed = !retained.available || retained.readFailed
    return copy(
        discovery = retained,
        channels = current,
        readings = readings.filterKeys { it in current },
        failed = failed,
        rawBatch = rawBatch.takeIf { current.isNotEmpty() },
        rawReadFailed = rawReadFailed || failed,
        checkedAtMillis = if (failed) System.currentTimeMillis() else checkedAtMillis,
    )
}

internal fun ComponentMonitorState.monitorDetails(nowElapsedMillis: Long? = null): Map<String, String> = buildMap {
    put("status", discovery.status.name)
    put("fine_permission", finePermission.name)
    discovery.detectionMillis?.let { put("detection_ms", it.toString()) }
    discovery.lastDataElapsedMillis?.let {
        val age = (nowElapsedMillis ?: android.os.SystemClock.elapsedRealtime()) - it
        if (age >= 0) put("last_data_age_ms", age.toString())
    }
    if (discovery.available || discovery.typeCounts.isNotEmpty()) {
        val prefix = if (discovery.available) "" else "previous/"
        val counts = discovery.typeCounts
        put("${prefix}returned_count", counts.values.sum().toString())
        put("${prefix}supported_count", discovery.channels.size.toString())
        put("${prefix}consumer_count", (counts[PowerMonitorChannel.TYPE_CONSUMER] ?: 0).toString())
        put("${prefix}rail_count", (counts[PowerMonitorChannel.TYPE_MEASUREMENT] ?: 0).toString())
        for ((type, count) in counts.toSortedMap()) {
            if (type != PowerMonitorChannel.TYPE_CONSUMER && type != PowerMonitorChannel.TYPE_MEASUREMENT) {
                put("${prefix}unsupported_type_${type}_count", count.toString())
            }
        }
    }
}

internal fun ComponentMonitorState.monitorReport(nowElapsedMillis: Long): String =
    monitorDetails(nowElapsedMillis).entries.joinToString("\n") { (key, value) -> "PowerMonitor/$key: $value" }
