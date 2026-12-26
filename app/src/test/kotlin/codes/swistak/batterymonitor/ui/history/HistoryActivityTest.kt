/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.history

import codes.swistak.batterymonitor.analysis.AppInterval
import codes.swistak.batterymonitor.analysis.ScreenAnchors
import codes.swistak.batterymonitor.analysis.ScreenSegment
import codes.swistak.batterymonitor.logs.HistoryRangeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class HistoryActivityTest {
    private val zone = ZoneId.of("Europe/Warsaw")
    private fun time(iso: String) = Instant.parse(iso).toEpochMilli()

    @Test
    fun `closed sessions and idle periods never extend into the next state`() {
        val anchors = ScreenAnchors(
            sessionStart = 20,
            sessionEnd = 40,
            plugged = true,
            full = 10,
            idleStart = 21,
            idleEnd = 32,
            reset = 5,
            measurement = null,
        )
        fun range(label: String) = analysisRange(label, anchors, 60, zone)
        assertEquals(HistoryRangeState(20, 40), range("session"))
        assertEquals(HistoryRangeState(21, 32), range("idle"))
        assertEquals(HistoryRangeState(10, 61), range("full"))
        assertEquals(HistoryRangeState(5, 61), range("reset"))
        assertNull(range("measurement"))
        assertNull(analysisRange("session", null, 60, zone))
        assertNull(analysisRange("idle", anchors.copy(idleEnd = 20), 60, zone))
        assertEquals(HistoryRangeState(44, 61), analysisRange("measurement", anchors.copy(measurement = 44), 60, zone))
    }

    @Test
    fun `today begins at local midnight even on a short day`() {
        val now = time("2026-03-29T21:59:59.999Z")
        val today = checkNotNull(analysisRange("today", null, now, zone))
        assertEquals(23 * 3_600_000L, today.end - today.start)
        assertEquals(HistoryRangeState.lastHours(24, now), analysisRange("24h", null, now, zone))
    }

    @Test
    fun `custom local minutes include both endpoints and reject skipped or reversed clock times`() {
        fun minutes(date: String, from: Int, through: Int) =
            historyDraftRange("custom", date, date, "", "", zone, from, through).range
        assertEquals(
            HistoryRangeState(time("2026-03-29T00:59:00Z"), time("2026-03-29T01:01:00Z")),
            minutes("2026-03-29", 119, 180),
        )
        assertNull(minutes("2026-03-29", 120, 180))
        assertNull(minutes("2026-03-30", 150, 149))
        assertEquals(
            HistoryRangeState(time("2026-10-25T00:30:00Z"), time("2026-10-25T01:31:00Z")),
            minutes("2026-10-25", 150, 150),
        )
    }

    @Test
    fun `screen bands merge neighboring observations without covering gaps or changing app ownership`() {
        val screen = listOf(
            ScreenSegment(1, 3, on = true, plugged = false, startLevel = 90, endLevel = 90),
            ScreenSegment(3, 5, on = true, plugged = false, startLevel = 90, endLevel = 89),
            ScreenSegment(7, 9, on = true, plugged = true, startLevel = 89, endLevel = 90),
            ScreenSegment(9, 10, on = false, plugged = true, startLevel = 90, endLevel = 91),
        )
        val apps = listOf(
            AppInterval(1, 4, "mail", 123),
            AppInterval(2, 5, "mail", 1_000_123),
            AppInterval(7, 8, "chat", null),
        )
        val timeline = HistoryActivity(screen, apps, HistoryActivityFilter())
        assertEquals(listOf(HistoryRangeState(1, 5), HistoryRangeState(7, 9)), timeline.on)
        assertEquals(listOf(HistoryRangeState(9, 10)), timeline.off)
        assertEquals(listOf(HistoryRangeState(1, 5), HistoryRangeState(7, 8)), timeline.foreground)
        assertEquals(listOf("mail" to 0, "mail" to 10), timeline.appsAt(2))
        assertEquals(listOf("mail" to 10), timeline.appsAt(4))
        assertEquals(emptyList<Pair<String, Int>>(), timeline.appsAt(5))
        val filtered = HistoryActivity(screen, apps, HistoryActivityFilter("mail", 10))
        assertEquals(timeline.foreground, filtered.foreground)
        assertEquals(listOf(HistoryRangeState(2, 5)), filtered.highlighted)
        assertEquals(listOf("chat" to 0), filtered.appsAt(7))
    }

    @Test
    fun `highlights keep selection order and split screen overlaps while the cursor reports every profile`() {
        val intervals = listOf(
            AppInterval(1, 4, "mail", 123),
            AppInterval(2, 5, "mail", 1_000_123),
            AppInterval(4, 6, "mail", 123),
            AppInterval(6, 8, "chat", null),
        )
        val filter = HistoryActivityFilter(listOf("mail" to 10, "mail" to 0))
        var lookups = 0
        val history = HistoryActivity(emptyList(), intervals, filter) { pkg, user ->
            lookups++
            "$pkg-$user"
        }
        assertEquals(filter.apps, history.highlights.map { it.id })
        assertEquals(listOf(HistoryRangeState(2, 5)), history.highlights[0].spans)
        assertEquals(listOf(HistoryRangeState(1, 6)), history.highlights[1].spans)
        assertEquals("mail-0, mail-10", history.namesAt(3))
        assertEquals("mail-0", history.namesAt(5))
        assertEquals("chat-0", history.namesAt(6))
        assertNull(history.namesAt(8))
        assertEquals(3, lookups)
        val cleared = HistoryActivity(emptyList(), emptyList(), filter)
        assertEquals(emptyList<HistoryActivity.AppBand>(), cleared.highlights)
        assertNull(cleared.namesAt(3))
    }
}
