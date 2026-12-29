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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import codes.swistak.batterymonitor.settings.SettingsContract as Keys

class FrozenChargeTest {
    private val source = "counter"
    private val initial = ChargeVisibility(true, setOf(Keys.VITAL_SIGN_CHARGE), setOf(Keys.CHIP_CONTENT_CHARGE))
    private val visibility = setOf(42)
    private val flat = (61..71).mapIndexed { i, p -> ChargePoint(p, 2_200_000, 1 + i * 60_000L) }

    private fun evaluate(points: List<ChargePoint>) = ChargeTrendEvaluator.evaluate("one", source, true, points)

    @Test
    fun neitherTheOnePlus9ProSpanNorTheOnePlus2ZeroReadingCountIsSufficient() {
        val ninePro = List(33) { i -> ChargePoint(61 + i * 7 / 32, 2_200_000, i * 60_000L) }
        val two = List(66) { i -> ChargePoint(79 + i % 2, 0, i * 60_000L) }
        for (points in listOf(ninePro, ninePro.distinctBy { it.percent }, two, flat.dropLast(1))) {
            assertEquals(ChargeTrend.INSUFFICIENT_DATA, evaluate(points).trend)
        }
    }

    @Test
    fun fullRangeMustFitTheNoiseBandForTenMinutesAcrossTenPercentagePoints() {
        assertEquals(ChargeTrend.FROZEN, evaluate(flat).trend)
        assertEquals(ChargeTrend.FROZEN, evaluate(flat.map { it.copy(uah = 0) }).trend)
        assertEquals(ChargeTrend.FROZEN, evaluate(flat.mapIndexed { i, p -> p.copy(uah = i * 1_000L) }).trend)
        val short = flat.dropLast(1) + flat.last().copy(time = flat.last().time - 1)
        val delayed = flat.mapIndexed { i, p -> if (i < 9) p else p.copy(uah = p.uah + 150_000) }
        val moved = flat.mapIndexed { i, p -> if (i == 6) p.copy(uah = p.uah + 10_001) else p }
        for (points in listOf(short, delayed, moved, flat.filterIndexed { i, _ -> i % 2 == 0 })) {
            assertEquals(ChargeTrend.INSUFFICIENT_DATA, evaluate(points).trend)
        }
        val coarse = flat.map { it.copy(uah = (it.percent / 3) * 90_000L) }
        assertEquals(ChargeTrend.CONSISTENT, evaluate(coarse).trend)
    }

    @Test
    fun cachedSamplesPausesAndTimeChangesCannotCreateFrozenEvidence() {
        for (level in listOf(80, 100)) {
            val detector = ChargeTrendDetector()
            repeat(60) { i ->
                val point = ChargePoint(level, 0, 1 + i * 60_000L)
                assertNull(detector.observe(ChargeSample(point, source, true, false, point.time, point.time)))
            }
        }
        val stale = ChargeTrendDetector()
        val clockJump = ChargeTrendDetector()
        val repeated = ChargeTrendDetector()
        val points = flat + listOf(ChargePoint(70, 2_200_000, 660_001), ChargePoint(69, 2_200_000, 720_001))
        val sessions = points.mapIndexedNotNull { i, p ->
            val up = i < flat.size
            val sample = ChargeSample(p, source, up, up, p.time, p.time)
            assertNull(stale.observe(sample.copy(measured = 1)))
            val shifted = if (i < 6) sample else sample.copy(point = p.copy(time = p.time + 900_000))
            assertFalse(clockJump.observe(shifted)?.trend == ChargeTrend.FROZEN)
            if (i == 4) {
                repeated.observe(sample)
                repeated.observe(
                    sample.copy(point = p.copy(uah = p.uah + 50_000), measured = p.time + 1, elapsed = p.time + 1),
                )
                null
            } else repeated.observe(sample)
        }
        assertEquals(ChargeTrend.INSUFFICIENT_DATA, sessions.single().trend)
    }

    @Test
    fun independentlyConfirmedFreezeUsesExistingVisibilityOverridesWarningsAndTwoWayRecovery() {
        val first = evaluate(flat)
        val policy = ChargePolicy(source = source, consistent = true)
        val (pending, same) = policy.complete(first, initial, visibility)
        assertEquals(initial, same)
        assertNull(pending.notice)
        assertFalse(pending.unreliable)
        assertFalse(pending.consistent)
        assertEquals(pending, pending.complete(first, initial, visibility).first)
        assertNull(pending.changeSource("other").firstFrozen)
        val consistent = first.copy(id = "consistent", trend = ChargeTrend.CONSISTENT)
        val delayed = pending.complete(consistent, same, visibility).first
        assertTrue(delayed.consistent)
        assertNull(delayed.firstFrozen)
        val (hidden, values) = pending.complete(first.copy(id = "two"), same, visibility)
        assertTrue(hidden.unreliable)
        assertEquals(ChargeNotice.HIDDEN, hidden.notice)
        assertEquals(ChargeDisplay.entries.toSet(), hidden.hidden)
        assertTrue(hidden.suppressWidget(42))
        val manual = hidden.manual(ChargeDisplay.CURRENT, true).widget(42, selected = true, show = true)
        val enabled = values.copy(current = true)
        val (kept, current) = manual.complete(first.copy(id = "three"), enabled, visibility)
        assertTrue(current.current)
        assertFalse(kept.suppressWidget(42))
        var state = kept
        for (i in 1..4) {
            val leg = consistent.copy(id = "good$i", charging = i % 2 == 0)
            state = state.complete(leg, current, visibility).first
            assertEquals(i < 4, state.unreliable)
            assertEquals(i == 4, state.consistent)
        }
        assertNull(state.firstFrozen)
        assertEquals(ChargeNotice.RECOVERED, state.notice)
        assertEquals(initial, state.answer(current, true).second)
    }
}
