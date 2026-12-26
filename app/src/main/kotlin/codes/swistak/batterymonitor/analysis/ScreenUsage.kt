/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.analysis

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import kotlin.math.abs

private const val CLOCK_TOLERANCE_MS = 5_000L
private const val FRESH = 150_000L
private const val FULL_CHARGE = 100

internal data class ScreenAnchors(
    val sessionStart: Long?,
    val sessionEnd: Long?,
    val plugged: Boolean,
    val full: Long?,
    val idleStart: Long?,
    val idleEnd: Long?,
    val reset: Long?,
    val measurement: Long?,
)

internal data class ScreenTotals(val durationMs: Long = 0, val drain: Double = 0.0) {
    val rate: Double? get() = if (durationMs > 0 && drain > 0) drain * 3_600_000 / durationMs else null
}

internal data class ScreenSegment(
    val start: Long,
    val end: Long,
    val on: Boolean,
    val plugged: Boolean,
    val startLevel: Int,
    val endLevel: Int,
    val drain: Double = if (plugged) 0.0 else (startLevel - endLevel).coerceAtLeast(0).toDouble(),
    val measured: Boolean = true,
)

internal data class ScreenReport(
    val on: ScreenTotals = ScreenTotals(),
    val off: ScreenTotals = ScreenTotals(),
    val segments: List<ScreenSegment> = emptyList(),
    val partial: Boolean = true,
    val startLevel: Int? = null,
    val endLevel: Int? = null,
    val pluggedMs: Long = 0,
) {
    val drain: Double get() = on.drain + off.drain
}

internal data class ScreenReading(
    val time: Long,
    val elapsed: Long,
    val on: Boolean,
    val plugged: Boolean,
    val level: Int,
    val measured: Boolean = true,
) {
    fun follows(previous: ScreenReading) = time >= previous.time && elapsed >= previous.elapsed &&
        abs(time - previous.time - (elapsed - previous.elapsed)) < CLOCK_TOLERANCE_MS
}

internal object ScreenUsage {
    private const val DAY = 86_400_000L
    private const val RETENTION = 90 * DAY

    private class Database(context: Context) :
        SQLiteOpenHelper(
            context,
            context.noBackupFilesDir.resolve("screen-usage.db").absolutePath,
            null,
            1,
        ),
        java.io.Closeable {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE segments (
                    start INTEGER PRIMARY KEY, stop INTEGER, active INTEGER, plugged INTEGER,
                    initial INTEGER, final INTEGER, drain REAL
                )""",
            )
            db.execSQL("CREATE TABLE marks (name TEXT PRIMARY KEY, stamp INTEGER)")
            db.execSQL("CREATE TABLE archive (state INTEGER PRIMARY KEY, duration INTEGER, drain REAL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private fun SQLiteDatabase.marks(): Map<String, Long> =
        rawQuery("SELECT name, stamp FROM marks", null).use { rows ->
            buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getLong(1)) }
        }

    private fun SQLiteDatabase.mark(key: String, time: Long) =
        execSQL("INSERT OR REPLACE INTO marks VALUES (?, ?)", arrayOf<Any>(key, time))

    fun anchors(context: Context, now: Long): ScreenAnchors = Database(context).use { helper ->
        val marks = helper.readableDatabase.marks()
        val plugged = marks["plugged"] == 1L
        val on = marks["on"] == 1L
        val last = marks["last"]
        val end = if (last != null && marks["running"] == 1L && now - last in 0..FRESH) now else last
        ScreenAnchors(
            marks["session"],
            if (plugged) marks["connected"] else end,
            plugged,
            marks["full"],
            marks["idle"],
            if (on) marks["awake"] else end,
            marks["reset"],
            marks["measurement"],
        )
    }

    fun reset(context: Context, now: Long = System.currentTimeMillis()) = Database(context).use { helper ->
        helper.writableDatabase.transaction {
            mark("reset", now)
            execSQL("DELETE FROM archive")
        }
    }

    fun startMeasurement(context: Context, now: Long = System.currentTimeMillis()) = Database(context).use { helper ->
        helper.writableDatabase.mark("measurement", now)
    }

    internal fun record(context: Context, previous: ScreenReading?, reading: ScreenReading, stop: Boolean = false) {
        Database(context).use { helper ->
            helper.writableDatabase.transaction {
                val time = reading.time
                val marks = marksAt(time)
                val before = previous?.takeIf { it.time == marks["last"] && reading.follows(it) }
                appendSegment(before, reading, marks["low"]?.toInt())
                markTransitions(before, reading, marks)
                if (reading.level == FULL_CHARGE && marks["level"] != FULL_CHARGE.toLong()) mark("full", time)
                mark("last", time)
                mark("level", reading.level.toLong())
                mark("running", if (stop) 0 else 1)
                if (marks["reset"] == null) mark("reset", time)
                if (time - (marks["pruned"] ?: 0) >= DAY) {
                    archive(time - RETENTION, marks["reset"] ?: time)
                    mark("pruned", time)
                }
            }
        }
    }

    private fun SQLiteDatabase.marksAt(time: Long): Map<String, Long> {
        val saved = marks()
        if (time >= (saved["last"] ?: time)) return saved
        // The clock moved backwards. Remove invalid future intervals before
        // reusing those timestamps, so the same minutes cannot count twice.
        execSQL("DELETE FROM segments WHERE stop > ?", arrayOf(time))
        execSQL(
            "DELETE FROM marks WHERE name NOT IN ('reset', 'measurement', 'full') OR stamp > ?",
            arrayOf(time),
        )
        if ((saved["reset"] ?: time) > time || (saved["pruned"] ?: time) - RETENTION > time) {
            execSQL("DELETE FROM archive")
        }
        return marks()
    }

    private fun SQLiteDatabase.appendSegment(before: ScreenReading?, reading: ScreenReading, previousLow: Int?) {
        val time = reading.time
        // Ignore a rising percentage correction on battery when accounting for the next drop.
        val low = if (before == null || before.plugged) reading.level else previousLow ?: before.level
        if (before != null && time > before.time) {
            execSQL(
                "INSERT OR REPLACE INTO segments VALUES (?, ?, ?, ?, ?, ?, ?)",
                // NULL keeps elapsed screen time without inventing a battery reading at shutdown.
                arrayOf<Any?>(
                    before.time,
                    time,
                    before.on,
                    before.plugged,
                    before.level,
                    reading.level,
                    if (reading.measured) (low - reading.level).coerceAtLeast(0) else null,
                ),
            )
        }
        mark("low", if (reading.plugged) reading.level.toLong() else minOf(reading.level, low).toLong())
    }

    private fun SQLiteDatabase.markTransitions(
        before: ScreenReading?,
        reading: ScreenReading,
        marks: Map<String, Long>,
    ) {
        val time = reading.time
        val lastKnown = if (before == null) marks["last"] ?: time else time
        if (before?.plugged != reading.plugged) {
            if (!reading.plugged) {
                mark("session", time)
                mark("observed", if (before == null) 1 else 0)
            } else if (marks["plugged"] == 0L) {
                mark("connected", lastKnown)
            }
            mark("plugged", if (reading.plugged) 1 else 0)
        }
        if (before?.on != reading.on) {
            if (!reading.on) mark("idle", time)
            else if (marks["on"] == 0L) mark("awake", lastKnown)
            mark("on", if (reading.on) 1 else 0)
        }
    }

    private fun SQLiteDatabase.archive(cutoff: Long, reset: Long) {
        execSQL(
            """INSERT OR REPLACE INTO archive
                SELECT state, SUM(duration), SUM(drain) FROM (
                    SELECT * FROM archive
                    UNION ALL
                    SELECT CASE WHEN plugged THEN 2 ELSE active END,
                           stop - MAX(start, ?), drain * (stop - MAX(start, ?)) / (stop - start)
                    FROM segments WHERE start < ? AND stop <= ? AND stop > ?
                ) GROUP BY state""",
            arrayOf(reset, reset, cutoff, cutoff, reset),
        )
        execSQL("DELETE FROM segments WHERE start < ? AND stop <= ?", arrayOf(cutoff, cutoff))
    }

    fun report(context: Context, reportStart: Long, reportEnd: Long, includeSegments: Boolean = true): ScreenReport {
        if (reportEnd <= reportStart) return ScreenReport()
        return Database(context).use { helper ->
            helper.readableDatabase.transaction {
                val marks = marks()
                // 0 = non-interactive, 1 = interactive, 2 = connected to power.
                val duration = LongArray(3)
                val reportDrain = DoubleArray(3)
                if (reportStart == marks["reset"] && reportEnd >= (marks["pruned"] ?: 0) - RETENTION) {
                    rawQuery("SELECT * FROM archive", null).addTo(duration, reportDrain)
                }
                val segments = if (includeSegments) {
                    readSegments(reportStart, reportEnd)
                } else {
                    // Current state only needs the totals, even for many months since a reset.
                    rawQuery(
                        """SELECT state, SUM(span), SUM(drain * span / (stop - start)) FROM (
                            SELECT CASE WHEN plugged THEN 2 ELSE active END AS state, start, stop, drain,
                                   MIN(stop, CAST(? AS INTEGER)) - MAX(start, CAST(? AS INTEGER)) AS span
                            FROM segments WHERE start < ? AND stop > ?
                        ) GROUP BY state""",
                        arrayOf(
                            reportEnd.toString(),
                            reportStart.toString(),
                            reportEnd.toString(),
                            reportStart.toString(),
                        ),
                    ).addTo(duration, reportDrain)
                    mutableListOf()
                }
                marks.liveSegment(reportStart, reportEnd)?.let { segments += it }
                for (segment in segments) {
                    val state = if (segment.plugged) 2 else if (segment.on) 1 else 0
                    duration[state] += segment.end - segment.start
                    reportDrain[state] += segment.drain
                }
                val details: List<ScreenSegment> = if (includeSegments) segments else emptyList()
                ScreenReport(
                    ScreenTotals(duration[1], reportDrain[1]),
                    ScreenTotals(duration[0], reportDrain[0]),
                    details,
                    duration.sum() < reportEnd - reportStart ||
                        (marks["session"] == reportStart && marks["observed"] == 1L),
                    details.firstOrNull()?.takeIf { it.start == reportStart }?.startLevel,
                    details.lastOrNull()?.takeIf { it.end == reportEnd }?.endLevel,
                    duration[2],
                )
            }
        }
    }
}

private fun Cursor.addTo(duration: LongArray, drain: DoubleArray) = use { rows ->
    while (rows.moveToNext()) {
        val state = rows.getInt(0)
        duration[state] += rows.getLong(1)
        if (!rows.isNull(2)) drain[state] += rows.getDouble(2)
    }
}

private fun Map<String, Long>.liveSegment(start: Long, end: Long): ScreenSegment? {
    val last = this["last"]
    return if (last != null && this["running"] == 1L && end - last in 1..FRESH) {
        val level = getValue("level").toInt()
        // The live tail adds elapsed time while we wait for the next battery reading.
        ScreenSegment(maxOf(start, last), end, this["on"] == 1L, this["plugged"] == 1L, level, level, measured = false)
    } else null
}

private fun SQLiteDatabase.readSegments(start: Long, end: Long): MutableList<ScreenSegment> {
    val segments = mutableListOf<ScreenSegment>()
    rawQuery(
        """SELECT start, stop, active, plugged, initial, final, drain
           FROM segments WHERE start < ? AND stop > ? ORDER BY start""",
        arrayOf(end.toString(), start.toString()),
    ).use { rows ->
        val active = rows.getColumnIndexOrThrow("active")
        val plugged = rows.getColumnIndexOrThrow("plugged")
        val initial = rows.getColumnIndexOrThrow("initial")
        val finalLevel = rows.getColumnIndexOrThrow("final")
        val drain = rows.getColumnIndexOrThrow("drain")
        while (rows.moveToNext()) {
            val from = rows.getLong(0)
            val to = rows.getLong(1)
            val left = maxOf(from, start)
            val right = minOf(to, end)
            if (right <= left) continue
            val measured = !rows.isNull(drain)
            segments += ScreenSegment(
                left,
                right,
                rows.getInt(active) != 0,
                rows.getInt(plugged) != 0,
                rows.getInt(initial),
                rows.getInt(finalLevel),
                drain = if (measured) rows.getDouble(drain) * (right - left) / (to - from) else 0.0,
                measured = measured,
            )
        }
    }
    return segments
}
