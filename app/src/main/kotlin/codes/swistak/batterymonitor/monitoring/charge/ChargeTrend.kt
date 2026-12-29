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
package codes.swistak.batterymonitor.monitoring.charge

import java.util.UUID
import kotlin.math.abs

internal enum class ChargeTrend { CONSISTENT, SUSPECT, FROZEN, INSUFFICIENT_DATA }

internal data class ChargePoint(val percent: Int, val uah: Long, val time: Long)

internal data class ChargeSession(
    val id: String,
    val source: String,
    val charging: Boolean,
    val trend: ChargeTrend,
    val representatives: List<ChargePoint>,
)

internal data class ChargeSample(
    val point: ChargePoint,
    val source: String,
    val connected: Boolean,
    val charging: Boolean,
    val elapsed: Long,
    val measured: Long,
)

internal object ChargeTrendEvaluator {
    const val MIN_SPAN = 10
    private const val MIN_PER_GROUP = 3
    private const val GROUPS = 3

    const val NOISE_UAH = 10_000L
    private const val MIN_FREEZE_MS = 600_000L
    private const val FULL_PERCENT = 100

    private const val MAX_DISCORDANT_FRACTION = 0.2

    fun evaluate(
        id: String,
        source: String,
        charging: Boolean,
        points: List<ChargePoint>,
        observedMillis: Long? = null,
    ): ChargeSession {
        val unknown = ChargeSession(id, source, charging, ChargeTrend.INSUFFICIENT_DATA, emptyList())
        val representatives = medians(points, charging) ?: return unknown
        val duration = observedMillis ?: (points.last().time - points.first().time)
        val frozen = duration >= MIN_FREEZE_MS && points.maxOf { it.uah } - points.minOf { it.uah } <= NOISE_UAH
        val changes = representatives.zipWithNext { a, b -> b.uah - a.uah }
        val increasing = changes.first() > 0
        val clear = changes.all { abs(it) > NOISE_UAH && (it > 0) == increasing }
        val trend = when {
            frozen -> ChargeTrend.FROZEN
            !clear || noisy(points, increasing) -> ChargeTrend.INSUFFICIENT_DATA
            charging == increasing -> ChargeTrend.CONSISTENT
            else -> ChargeTrend.SUSPECT
        }
        return if (trend == ChargeTrend.INSUFFICIENT_DATA) unknown
        else unknown.copy(trend = trend, representatives = representatives)
    }

    private fun medians(points: List<ChargePoint>, charging: Boolean): List<ChargePoint>? {
        val ordered = points.zipWithNext().all { (a, b) ->
            a.time <= b.time && a.percent != b.percent && (a.percent < b.percent) == charging
        }
        val supported = points.all { it.uah >= 0 && it.percent in 0..FULL_PERCENT }
        if (points.size < GROUPS * MIN_PER_GROUP || !ordered || !supported) return null
        val span = abs(points.last().percent - points.first().percent)
        val groups = points.groupBy { abs(it.percent - points.first().percent) * GROUPS / (span + 1) }
        return if (span < MIN_SPAN || groups.values.any { it.size < MIN_PER_GROUP } || groups.size != GROUPS) {
            null
        } else groups.values.map { group -> group.sortedBy { it.uah }[group.size / 2] }
    }

    private fun noisy(points: List<ChargePoint>, increasing: Boolean): Boolean {
        var reversed = 0
        for ((i, a) in points.withIndex()) {
            for (j in i + 1 until points.size) {
                val delta = points[j].uah - a.uah
                if (abs(delta) > NOISE_UAH && (delta > 0) != increasing) reversed++
            }
        }
        val pairs = points.size * (points.size - 1) / 2
        return reversed > pairs * MAX_DISCORDANT_FRACTION
    }
}

internal class ChargeTrendDetector {
    private companion object {
        const val MAX_AGE_MS = 120_000L
        const val MAX_GAP_MS = 3_600_000L
        const val MAX_STEP = 5
    }

    private class Leg(val rising: Boolean, first: ChargeSample) {
        val id = UUID.randomUUID().toString()
        val levels = mutableListOf(first.point)
        var supportedSteps = 0
        var disconnected = false
        val last get() = levels.last()
        var latest = first
            private set
        private var start = first.measured
        private var end = first.measured
        private var minimum = first.point.uah
        private var maximum = minimum

        val freezeMillis get() = if (maximum - minimum <= ChargeTrendEvaluator.NOISE_UAH) end - start else 0L

        fun add(sample: ChargeSample) {
            disconnected = disconnected || !sample.connected
            latest = sample
            minimum = minOf(minimum, sample.point.uah)
            maximum = maxOf(maximum, sample.point.uah)
            if (levels.size == 1 && sample.point.percent == last.percent) start = sample.measured
            if (sample.point.percent == last.percent) return
            end = sample.measured
            val supported = if (rising) sample.connected && sample.charging else !sample.connected ||
                !sample.charging
            if (supported) supportedSteps++
            levels.add(sample.point)
        }
    }

    private var previous: ChargeSample? = null
    private var active: Leg? = null
    private var reversal: Leg? = null
    val sessionId get() = (reversal ?: active)?.id
    val source get() = previous?.source

    fun reset() {
        previous = null
        active = null
        reversal = null
    }

    fun observe(sample: ChargeSample): ChargeSession? {
        val before = previous
        val valid = sample.point.percent in 0..100 && sample.point.uah >= 0 && sample.source.isNotBlank()
        val stale =
            sample.point.time <= 0 || sample.measured < 0 || sample.elapsed - sample.measured !in 0..MAX_AGE_MS
        val duplicate = before != null && sample.measured <= before.measured
        if (!valid || stale || duplicate) return null
        previous = sample
        return if (before == null || !continuous(before, sample)) {
            reversal = null
            active = Leg(sample.connected && sample.charging, sample)
            null
        } else advance(checkNotNull(active), sample)
    }

    private fun continuous(before: ChargeSample, sample: ChargeSample): Boolean {
        val gap = sample.elapsed - before.elapsed
        val step = abs(sample.point.percent - before.point.percent)
        val wallGap = sample.point.time - before.point.time
        val uninterrupted = gap in 0..MAX_GAP_MS && wallGap >= 0 && abs(wallGap - gap) <= MAX_AGE_MS
        return uninterrupted && before.source == sample.source && step <= MAX_STEP
    }

    private fun advance(leg: Leg, sample: ChargeSample): ChargeSession? {
        val delta = sample.point.percent - leg.last.percent
        return if (delta == 0 || (delta > 0) == leg.rising) {
            reversal = null
            leg.add(sample)
            null
        } else reverse(leg, sample, delta)
    }

    private fun reverse(leg: Leg, sample: ChargeSample, delta: Int): ChargeSession? {
        val point = sample.point
        val next = reversal ?: Leg(!leg.rising, leg.latest).also { reversal = it }
        if (point.percent == next.last.percent || (point.percent > next.last.percent) == next.rising) next.add(sample)
        val threshold = if (leg.rising && !next.disconnected) ChargeTrendEvaluator.MIN_SPAN else 2
        if (abs(delta) < threshold || next.supportedSteps == 0) return null
        active = next
        reversal = null
        return if (leg.supportedSteps >= 2) {
            ChargeTrendEvaluator.evaluate(leg.id, sample.source, leg.rising, leg.levels, leg.freezeMillis)
        } else ChargeSession(leg.id, sample.source, leg.rising, ChargeTrend.INSUFFICIENT_DATA, emptyList())
    }
}
