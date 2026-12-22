/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.diagnostics

import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.diagnostics.PowerProfileComponent
import codes.swistak.batterymonitor.diagnostics.PowerProfileSource
import codes.swistak.batterymonitor.diagnostics.PowerProfileUnit
import codes.swistak.batterymonitor.diagnostics.SystemPowerProfileSnapshot
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorDiscovery
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import java.text.NumberFormat
import java.util.Locale

internal enum class FinePowerPermission { UNCHECKED, UNDEFINED, NOT_GRANTED, GRANTED }

internal data class ComponentMonitorState(
    val channels: List<PowerMonitorChannel> = emptyList(),
    val readings: Map<PowerMonitorChannel, PowerMonitorObservation> = emptyMap(),
    val latestChannels: Set<PowerMonitorChannel> = emptySet(),
    val failed: Boolean = false,
    val checkedAtMillis: Long = 0,
    val rawBatch: PowerMonitorBatch? = null,
    val rawReadFailed: Boolean = false,
    val discovery: PowerMonitorDiscovery = PowerMonitorDiscovery(),
    val finePermission: FinePowerPermission = FinePowerPermission.UNCHECKED,
)

private const val POWER_MONITOR_SOURCE = "Android Power Monitor"

private val channelOrder = compareBy<PowerMonitorChannel>(
    { it.type },
    { it.name.lowercase(Locale.ROOT) },
    { it.name },
    { it.discriminator },
)

private fun List<PowerMonitorChannel>.duplicateChannelOrdinals(): Map<PowerMonitorChannel, Int> =
    groupBy { it.type to it.name }.values.filter { it.size > 1 }
        .flatMap { duplicates -> duplicates.mapIndexed { index, channel -> channel to index + 1 } }
        .toMap()

private fun PowerMonitorChannel.diagnosticKey(duplicate: Int?): String {
    val typeName = when (type) {
        PowerMonitorChannel.TYPE_MEASUREMENT -> "rail"
        PowerMonitorChannel.TYPE_CONSUMER -> "subsystem"
        else -> "type=$type"
    }
    val suffix = duplicate?.let { "[$it]" }.orEmpty()
    return "$typeName$suffix/$name"
}

internal fun componentMonitorGroups(
    state: ComponentMonitorState,
    locale: Locale,
    label: (Int) -> String,
): List<DiagnosticGroup> {
    val format = diagnosticNumberFormat(locale)
    return state.channels.sortedWith(channelOrder).groupBy { it.type }.map { (type, channels) ->
        val duplicateNames = channels.duplicateChannelOrdinals()
        val rows = channels.flatMap { channel ->
            val observation = state.readings[channel]
            val available = channel in state.latestChannels && !state.failed
            val name = listOfNotNull(channel.name, duplicateNames[channel]?.let { "#$it" }).joinToString(" ")
            val prefix = channel.diagnosticKey(duplicateNames[channel])
            val energy = observation?.energyMicroJoules
            val power = observation?.averagePowerMilliwatts
            val row = DiagnosticRow(
                label = 0,
                rawKey = "$prefix/energy",
                value = energy?.let { "${format.format(it)}\u00A0µJ" },
                rawValue = energy?.toString(),
                unit = "µJ",
                source = POWER_MONITOR_SOURCE,
                observedAtMillis = observation?.sourceTimeMillis ?: 0,
                accessMethod = "Android",
                observedElapsedMillis = observation?.sourceElapsedMillis,
                checkedAtMillis = state.checkedAtMillis,
                checkFailed = state.failed,
                retained = observation != null && !available,
                titleOverride = name,
            )
            listOfNotNull(
                row,
                power?.let {
                    row.copy(
                        rawKey = "$prefix/average_power",
                        value = "${format.format(it)}\u00A0mW",
                        rawValue = it.toString(),
                        unit = "mW",
                        titleOverride = "$name · ${label(R.string.history_component_average_power)}",
                        intervalMillis = observation.intervalMillis,
                    )
                },
            )
        }
        val heading =
            if (type == PowerMonitorChannel.TYPE_MEASUREMENT) R.string.history_component_rails
            else R.string.history_component_subsystems
        DiagnosticGroup(heading, rows, DiagnosticSection.COMPONENTS)
    }
}

internal fun rawComponentMonitorGroups(
    state: ComponentMonitorState,
    details: Map<String, String> = emptyMap(),
): List<DiagnosticGroup> {
    val statusRows = details.map { (key, value) ->
        DiagnosticRow(
            label = 0,
            rawKey = "PowerMonitor/$key",
            value = value,
            rawValue = value,
            unit = if (key.endsWith("_ms")) "ms" else "",
            source = POWER_MONITOR_SOURCE,
            observedAtMillis = 0,
            accessMethod = "Android",
        )
    }
    val samples = state.rawBatch?.rawSamples.orEmpty().associateBy { it.channel }
    val channels = state.channels.sortedWith(channelOrder)
    val duplicates = channels.duplicateChannelOrdinals()
    val rows = statusRows + channels.flatMap { channel ->
        val sample = samples[channel] ?: return@flatMap emptyList()
        val prefix = "PowerMonitor/${channel.diagnosticKey(duplicates[channel])}"
        val energy = sample.energyMicroJoules.toString()
        val timestamp = sample.sourceElapsedMillis.toString()
        val energyRow = DiagnosticRow(
            label = 0,
            rawKey = "$prefix/energy_uj",
            value = energy,
            rawValue = energy,
            unit = "µJ",
            source = POWER_MONITOR_SOURCE,
            observedAtMillis = 0,
            accessMethod = "Android",
            observedElapsedMillis = sample.sourceElapsedMillis,
            checkedAtMillis = state.checkedAtMillis,
            checkFailed = state.rawReadFailed,
            retained = state.rawReadFailed,
        )
        listOf(
            energyRow,
            energyRow.copy(
                rawKey = "$prefix/timestamp_elapsed_ms",
                value = timestamp,
                rawValue = timestamp,
                unit = "ms",
            ),
        )
    }
    return if (rows.isEmpty()) emptyList()
    else listOf(DiagnosticGroup(R.string.diag_component_energy, rows, DiagnosticSection.RAW))
}

internal fun withNominalCapacity(
    groups: List<DiagnosticGroup>,
    profile: SystemPowerProfileSnapshot?,
    locale: Locale,
): List<DiagnosticGroup> {
    val capacity = profile?.nominalCapacityMah ?: return groups
    val row = DiagnosticRow(
        R.string.diag_profile_capacity,
        "battery.capacity",
        "${diagnosticNumberFormat(locale).format(capacity)}\u00A0mAh",
        capacity.toString(),
        "mAh",
        "Android PowerProfile",
        0L,
        "Android",
    )
    return if (groups.any { it.title == R.string.diag_section_capacity }) {
        groups.map { if (it.title == R.string.diag_section_capacity) it.copy(rows = it.rows + row) else it }
    } else listOf(DiagnosticGroup(R.string.diag_section_capacity, listOf(row))) + groups
}

internal fun profileComponentGroups(profile: SystemPowerProfileSnapshot?, locale: Locale): List<DiagnosticGroup> {
    val format = diagnosticNumberFormat(locale)
    return profile?.components.orEmpty().groupBy { it.component }.map { (component, parameters) ->
        DiagnosticGroup(
            component.title,
            parameters.map { parameter ->
                val key = indexedProfileKey(parameter.key, parameter.index)
                val unit = when (parameter.unit) {
                    PowerProfileUnit.MILLIAMPS -> "mA"
                    PowerProfileUnit.MILLIVOLTS -> "mV"
                    PowerProfileUnit.KILOHERTZ -> "kHz"
                    PowerProfileUnit.COUNT, PowerProfileUnit.UNITLESS -> ""
                }
                val value = format.format(parameter.value)
                DiagnosticRow(
                    0,
                    key,
                    if (unit.isEmpty()) value else "$value\u00A0$unit",
                    parameter.value.toString(),
                    unit,
                    "Android PowerProfile",
                    0L,
                    "Android",
                    titleOverride = key,
                )
            },
            DiagnosticSection.COMPONENTS,
        )
    }
}

internal fun profileRawGroups(profile: SystemPowerProfileSnapshot?): List<DiagnosticGroup> =
    profile?.raw.orEmpty().groupBy { it.source }.map { (source, observations) ->
        val resource = source == PowerProfileSource.FRAMEWORK_RESOURCE
        val title =
            if (resource) R.string.diag_profile_raw_resource else R.string.diag_profile_raw_effective
        DiagnosticGroup(
            title,
            observations.map { observation ->
                val key = indexedProfileKey(observation.key, observation.index)
                val provenance = observation.originKey
                    ?: if (resource) "android:xml/power_profile" else "Android PowerProfile"
                val value = observation.value?.toString() ?: "[]"
                DiagnosticRow(
                    0,
                    key,
                    value,
                    value,
                    "",
                    provenance,
                    0L,
                    "Android",
                    unconfirmedKey = !observation.presenceConfirmed,
                )
            },
            DiagnosticSection.RAW,
        )
    }

private val PowerProfileComponent.title: Int
    get() = when (this) {
        PowerProfileComponent.CPU -> R.string.diag_profile_cpu
        PowerProfileComponent.DISPLAY -> R.string.diag_profile_display
        PowerProfileComponent.WIFI -> R.string.diag_profile_wifi
        PowerProfileComponent.BLUETOOTH -> R.string.diag_profile_bluetooth
        PowerProfileComponent.MODEM -> R.string.diag_profile_modem
        PowerProfileComponent.GNSS -> R.string.diag_profile_gnss
        PowerProfileComponent.AUDIO -> R.string.diag_profile_audio
        PowerProfileComponent.VIDEO -> R.string.diag_profile_video
        PowerProfileComponent.CAMERA -> R.string.diag_profile_camera
        PowerProfileComponent.MEMORY -> R.string.diag_profile_memory
        PowerProfileComponent.OTHER -> R.string.diag_profile_other
    }

private fun indexedProfileKey(key: String, index: Int?): String = if (index == null) key else "$key[$index]"

private fun diagnosticNumberFormat(locale: Locale): NumberFormat = NumberFormat.getNumberInstance(locale).apply {
    maximumFractionDigits = 9
}
