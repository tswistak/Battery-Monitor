/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import codes.swistak.batterymonitor.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

class RatingEligibilityTest {
    private val now = 1_800_000_000_000L
    private val day = Duration.ofDays(1).toMillis()
    private val limits = RatingThresholds.production
    private val ready = RatingState(firstLaunch = now - 14 * day, usageDays = 5)
    private fun eligible(state: RatingState = ready, duration: Long = 7 * day, update: Long = now - 3 * day) =
        state.eligible(now, update, duration, limits)

    @Test
    fun `each threshold is inclusive and independently necessary`() {
        for (delta in -1L..1L) {
            val qualifies = delta >= 0
            assertEquals(qualifies, eligible(ready.copy(firstLaunch = now - 14 * day - delta)))
            assertEquals(qualifies, eligible(ready.copy(usageDays = 5 + delta.toInt())))
            assertEquals(qualifies, eligible(duration = 7 * day + delta))
            assertEquals(qualifies, eligible(update = now - 3 * day - delta))
        }
    }

    @Test
    fun `previously recorded appearances use the full sixty day cooldown and count toward the limit`() {
        val seen = ready.copy(appearances = 1, lastAppearance = now)
        fun after(elapsed: Long, state: RatingState = seen) =
            state.eligible(now + elapsed, now - 3 * day, 7 * day, limits)

        assertFalse(after(30 * day))
        assertFalse(after(60 * day - 1))
        assertTrue(after(60 * day))
        assertTrue(after(60 * day + 1))
        for (count in 1..3) {
            assertEquals(count < 2, after(61 * day, seen.copy(appearances = count)))
        }
        assertFalse(after(61 * day, seen.copy(suppressed = true)))
    }

    @Test
    fun `neither a fresh install nor a long installed upgrade inherits usage`() {
        assertFalse(eligible(RatingState()))
        val first = RatingState().foreground(now, 10)
        assertFalse(eligible(first, update = now - 365 * day))
        assertEquals(1, first.usageDays)
        assertEquals(now, first.firstLaunch)
        assertFalse(eligible(ready.copy(firstLaunch = 0)))
        assertFalse(eligible(update = 0))
        assertFalse(eligible(ready.copy(appearances = 1)))
        assertFalse(eligible(ready.copy(suppressed = true)))
    }

    @Test
    fun `only distinct foreground dates count and obsolete dates never count twice`() {
        var state = RatingState()
        for (date in listOf(10L, 10L, 11L, 9L, 10L, 11L, 12L, 13L)) {
            state = state.foreground(now + (date - 10) * day, date)
        }
        assertEquals(4, state.usageDays)
        assertEquals(now, state.firstLaunch)
        val qualified = state.foreground(now + 4 * day, 14)
        assertEquals(5, qualified.usageDays)
        assertEquals(qualified, qualified.foreground(now + 5 * day, 15))
    }

    @Test
    fun `debug opt in affects timing only`() {
        if (!BuildConfig.FAST_RATING_TEST) {
            assertEquals(limits, RatingThresholds.active)
            return
        }
        assertTrue(BuildConfig.DEBUG)
        val first = RatingState().foreground(now, 10)
        assertTrue(first.eligible(now, now, 0))
        assertFalse(first.copy(usageDays = 0).eligible(now, now, 0))
        assertFalse(first.copy(suppressed = true).eligible(now, now, 0))
        val seen = first.copy(appearances = 1, lastAppearance = now)
        assertFalse(seen.eligible(now + 29_999, now, 0))
        assertTrue(seen.eligible(now + 30_000, now, 0))
        assertFalse(seen.copy(appearances = 2).eligible(now + 30_001, now, 0))
    }
}
