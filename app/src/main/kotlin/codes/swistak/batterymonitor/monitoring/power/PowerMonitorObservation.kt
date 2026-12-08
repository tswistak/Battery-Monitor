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
package codes.swistak.batterymonitor.monitoring.power

import java.util.UUID

data class PowerMonitorChannel @JvmOverloads constructor(
    val type: Int,
    val name: String,
    val discriminator: String? = null,
) {
    companion object {
        const val TYPE_CONSUMER = 0
        const val TYPE_MEASUREMENT = 1
    }
}

data class PowerMonitorObservation @JvmOverloads constructor(
    val channel: PowerMonitorChannel,
    val segment: String,
    val energyMicroJoules: Long,
    val sourceElapsedMillis: Long,
    val sourceTimeMillis: Long,
    val intervalMillis: Long? = null,
    val intervalMicroJoules: Long? = null,
) {
    val averagePowerMilliwatts: Double?
        get() = intervalMicroJoules?.let { energy -> intervalMillis?.let { energy.toDouble() / it } }
}

internal data class PowerMonitorSample(
    val channel: PowerMonitorChannel,
    val energyMicroJoules: Long,
    val sourceElapsedMillis: Long,
    val identity: String? = null,
)

internal data class PowerMonitorBatch(
    val samples: List<PowerMonitorSample>,
    val collectedElapsedMillis: Long,
    val collectedTimeMillis: Long,
    val channels: List<PowerMonitorChannel> = samples.map { it.channel },
    val rawSamples: List<PowerMonitorSample> = samples,
) {
    companion object {
        fun fromRaw(
            rawSamples: List<PowerMonitorSample>,
            collectedElapsedMillis: Long,
            collectedTimeMillis: Long,
            channels: List<PowerMonitorChannel>,
        ): PowerMonitorBatch {
            val validSamples = rawSamples.filter {
                it.energyMicroJoules >= 0 && it.sourceElapsedMillis in 0..collectedElapsedMillis
            }
            val sourceTime = validSamples.firstOrNull()?.sourceElapsedMillis
            val unconfirmedZeros =
                sourceTime != null && sourceTime > 0 &&
                    validSamples.all { it.energyMicroJoules == 0L && it.sourceElapsedMillis == sourceTime } &&
                    validSamples.any { it.channel.type == PowerMonitorChannel.TYPE_CONSUMER } &&
                    validSamples.any { it.channel.type == PowerMonitorChannel.TYPE_MEASUREMENT }
            return PowerMonitorBatch(
                if (unconfirmedZeros) emptyList() else validSamples,
                collectedElapsedMillis,
                collectedTimeMillis,
                channels,
                rawSamples,
            )
        }
    }
}

internal class PowerMonitorBaseline(
    previous: List<PowerMonitorObservation> = emptyList(),
    private val segmentPrefix: String = "",
) {
    private val latest = previous.associateByTo(mutableMapOf()) { it.channel }

    fun preview(batch: PowerMonitorBatch): List<PowerMonitorObservation> = batch.samples.mapNotNull { sample ->
        val prefix = "$segmentPrefix${sample.identity ?: "known"}:"
        val previous = latest[sample.channel]?.takeIf { it.segment.startsWith(prefix) }
        if (previous?.sourceElapsedMillis == sample.sourceElapsedMillis) return@mapNotNull null

        val continuous = previous?.takeIf {
            sample.sourceElapsedMillis > it.sourceElapsedMillis && sample.energyMicroJoules >= it.energyMicroJoules
        }
        PowerMonitorObservation(
            channel = sample.channel,
            segment = continuous?.segment ?: "$prefix${UUID.randomUUID()}",
            energyMicroJoules = sample.energyMicroJoules,
            sourceElapsedMillis = sample.sourceElapsedMillis,
            sourceTimeMillis =
            batch.collectedTimeMillis - (batch.collectedElapsedMillis - sample.sourceElapsedMillis),
            intervalMillis = continuous?.let { sample.sourceElapsedMillis - it.sourceElapsedMillis },
            intervalMicroJoules = continuous?.let { sample.energyMicroJoules - it.energyMicroJoules },
        )
    }

    fun commit(readings: List<PowerMonitorObservation>) {
        readings.forEach { latest[it.channel] = it }
    }
}
