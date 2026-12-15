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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeTrendTest {
    private fun sample(
        percent: Int,
        time: Long,
        rising: Boolean = true,
        source: String = "android",
        uah: Long = percent * 32_000L,
    ) = ChargeSample(ChargePoint(percent, uah, time), source, rising, rising, time, time)

    private fun trend(charging: Boolean = true, span: Int = 10, counter: (Int) -> Long): ChargeSession {
        val points = (20..20 + span).mapIndexed { i, value ->
            val percent = if (charging) value else 40 + span - value
            ChargePoint(percent, counter(percent), i.toLong())
        }
        return ChargeTrendEvaluator.evaluate("test", "android", charging, points)
    }

    @Test
    fun bothDirectionsUseRealPointsAndRejectReversedTrends() {
        for (up in listOf(true, false)) {
            assertEquals(ChargeTrend.CONSISTENT, trend(up) { it * 30_000L }.trend)
            val bad = trend(up) { (100 - it) * 30_000L }
            assertEquals(ChargeTrend.SUSPECT, bad.trend)
            assertEquals(3, bad.representatives.size)
            assertTrue(bad.representatives.all { it.uah == (100 - it.percent) * 30_000L })
            assertEquals(ChargeTrend.INSUFFICIENT_DATA, trend(up, 9) { it * 50_000L }.trend)
        }
    }

    @Test
    fun mediansIgnoreOutliersAndAllowDelayedOrCoarseUpdates() {
        assertEquals(ChargeTrend.CONSISTENT, trend { if (it == 26) 0 else it * 30_000L }.trend)
        assertEquals(ChargeTrend.CONSISTENT, trend { (it / 3) * 100_000L }.trend)
        assertEquals(ChargeTrend.CONSISTENT, trend { (it - 2) * 40_000L }.trend)
        assertEquals(ChargeTrend.INSUFFICIENT_DATA, trend { 42_000L }.trend)
        assertEquals(ChargeTrend.INSUFFICIENT_DATA, trend { (40 - it) * 1000L }.trend)
        assertEquals(ChargeTrend.INSUFFICIENT_DATA, trend { kotlin.math.abs(25 - it) * 50_000L }.trend)
        assertEquals(ChargeTrend.INSUFFICIENT_DATA, trend { it * 20_000L + (it % 2) * 3_000_000L }.trend)
    }

    @Test
    fun pausesAndBriefDisconnectionsDoNotSplitTheCycle() {
        val detector = ChargeTrendDetector()
        var t = 0L
        for (p in 60..80) {
            assertNull(detector.observe(sample(p, ++t)))
            if (p == 70 || p == 80) {
                repeat(5) { assertNull(detector.observe(sample(p, ++t).copy(charging = false))) }
                for (offset in 1..4) assertNull(detector.observe(sample(p - offset, ++t).copy(charging = false)))
                assertNull(detector.observe(sample(p - 1, ++t, false)))
                assertNull(detector.observe(sample(p, ++t)))
            }
        }
        assertNull(detector.observe(sample(79, ++t, false)))
        val completed = requireNotNull(detector.observe(sample(78, ++t, false)))
        assertTrue(completed.charging)
        assertEquals(ChargeTrend.CONSISTENT, completed.trend)
        assertNull(detector.observe(sample(78, ++t, false)))
    }

    @Test
    fun connectedButDischargingFollowsActualDirection() {
        val detector = ChargeTrendDetector()
        val finished = (80 downTo 66).mapNotNull { p ->
            detector.observe(sample(p, 100L - p, false).copy(connected = true))
        }.toMutableList()
        for (p in 67..70) detector.observe(sample(p, 100L + p))?.let(finished::add)
        assertEquals(1, finished.size)
        assertEquals(false, finished.single().charging)
        assertEquals(ChargeTrend.CONSISTENT, finished.single().trend)
    }

    @Test
    fun invalidDuplicateStaleAndIsolatedMeasurementsAreNotEvidence() {
        val detector = ChargeTrendDetector()
        val first = sample(70, 1, false)
        detector.observe(first)
        val session = detector.sessionId
        for (invalid in listOf(
            first,
            sample(71, 2, uah = -1),
            sample(102, 3),
            sample(-1, 4),
            sample(42, 5, source = ""),
            sample(41, 500_000).copy(measured = 2),
        )) {
            assertNull(detector.observe(invalid))
            assertEquals(session, detector.sessionId)
        }
        assertNull(detector.observe(sample(26, 500_001, false, uah = 1_531_000)))
        assertTrue(session != detector.sessionId)
    }

    @Test
    fun gapsRestartsAndSourceChangesDiscardIncompleteEvidence() {
        for (mode in 0..2) {
            var detector = ChargeTrendDetector()
            for (p in 20..35) detector.observe(sample(p, p.toLong()))
            if (mode == 0) detector = ChargeTrendDetector()
            val source = if (mode == 1) "sysfs" else "android"
            val offset = if (mode == 2) 4_000_000L else 100L
            val finished = listOf(36, 37, 38, 37, 36).mapIndexedNotNull { i, p ->
                detector.observe(sample(p, offset + i, i < 3, source))
            }
            assertTrue(finished.all { it.trend == ChargeTrend.INSUFFICIENT_DATA })
        }
    }
}
