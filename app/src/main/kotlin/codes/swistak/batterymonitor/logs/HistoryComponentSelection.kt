/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.logs

import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

internal sealed interface HistorySelection

internal enum class HistoryComponentQuantity {
    AVERAGE_POWER,
    CUMULATIVE_ENERGY,
    ;

    fun value(observation: PowerMonitorObservation): Double? = when (this) {
        AVERAGE_POWER -> observation.averagePowerMilliwatts
        CUMULATIVE_ENERGY -> observation.energyMicroJoules / 3_600_000.0
    }

    val unit: String
        get() = when (this) {
            AVERAGE_POWER -> "mW"
            CUMULATIVE_ENERGY -> "mWh"
        }
}

internal data class HistoryComponentSeries(val channel: PowerMonitorChannel, val quantity: HistoryComponentQuantity) :
    HistorySelection

internal fun List<HistoryPowerMonitorChannel>.containsSeries(series: HistoryComponentSeries): Boolean =
    any { it.channel == series.channel && it.availableFor(series.quantity) }

internal fun HistoryPowerMonitorChannel.availableFor(quantity: HistoryComponentQuantity): Boolean =
    quantity == HistoryComponentQuantity.CUMULATIVE_ENERGY || hasAveragePower

internal val historyChannelOrder = compareBy<HistoryPowerMonitorChannel>(
    { it.channel.type },
    { it.channel.name.lowercase(Locale.ROOT) },
    { it.channel.name },
    { it.channel.discriminator },
)

internal fun HistorySelection.savedName(): String = when (this) {
    is HistoryMetric -> name

    is HistoryComponentSeries -> listOf(
        "component",
        quantity.name,
        channel.type,
        URLEncoder.encode(channel.name, Charsets.UTF_8.name()),
        URLEncoder.encode(channel.discriminator.orEmpty(), Charsets.UTF_8.name()),
    ).joinToString("|")
}

internal fun savedHistorySelection(value: String?): HistorySelection? {
    if (value == null) return null
    HistoryMetric.entries.firstOrNull { it.name == value }?.let { return it }
    val parts = value.split('|', limit = 5)
    if (parts.size != 5 || parts[0] != "component") return null
    val quantity =
        HistoryComponentQuantity.entries.firstOrNull { it.name == parts[1] } ?: return null
    val type = parts[2].toIntOrNull() ?: return null
    if (type != PowerMonitorChannel.TYPE_CONSUMER && type != PowerMonitorChannel.TYPE_MEASUREMENT) return null
    return try {
        val name = URLDecoder.decode(parts[3], Charsets.UTF_8.name())
        val discriminator = URLDecoder.decode(parts[4], Charsets.UTF_8.name()).ifEmpty { null }
        HistoryComponentSeries(PowerMonitorChannel(type, name, discriminator), quantity)
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun historyComponentPoints(
    series: HistoryComponentSeries,
    samples: Sequence<HistoryPowerMonitorSample>,
    gapThresholdMillis: Long?,
): Sequence<HistoryPoint> = sequence {
    var segment = 0L
    var previous: HistoryPowerMonitorSample? = null
    for (sample in samples) {
        val observation = sample.observation
        val before = previous
        if (before != null) {
            val older = before.observation
            val reset =
                sample.bootId != before.bootId || observation.segment != older.segment ||
                    observation.sourceElapsedMillis < older.sourceElapsedMillis ||
                    observation.energyMicroJoules < older.energyMicroJoules
            if (!reset && observation.sourceElapsedMillis == older.sourceElapsedMillis) continue
            if (reset || historyHasTimeGap(
                    older.sourceElapsedMillis,
                    observation.sourceElapsedMillis,
                    gapThresholdMillis,
                ) || historyHasTimeGap(
                    older.sourceTimeMillis,
                    observation.sourceTimeMillis,
                    gapThresholdMillis,
                )
            ) {
                segment++
            }
        }
        val value = series.quantity.value(observation)
        if (value == null) segment++
        yield(HistoryPoint(sample.parent, value, segment, observation.sourceTimeMillis))
        previous = sample
    }
}
