/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.analysis

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import androidx.core.database.sqlite.transaction
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.MonitorEnergy
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class EnergyReport(
    val source: String,
    val start: Long,
    val end: Long,
    val coveredMillis: Long,
    val partial: Boolean,
    val totalMah: Double?,
    val uids: Map<Int, UidPower>,
    val components: Map<String, Double>,
    val unattributedMah: Double?,
    val durationsMillis: Map<String, Long> = emptyMap(),
)

internal object AnalysisEnergy {
    private const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000

    // Keep UID history out of the regular logs database and all its backup and export paths.
    private fun file(context: Context) = context.noBackupFilesDir.resolve("analysis-energy.db")

    private class Database(context: Context) :
        SQLiteOpenHelper(context, file(context).absolutePath, null, 2),
        java.io.Closeable {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE baseline (
                       id INTEGER PRIMARY KEY CHECK(id = 1), consent INTEGER, time INTEGER, reading TEXT,
                       last_success INTEGER, issue TEXT)""",
            )
            db.execSQL("CREATE TABLE intervals (start INTEGER NOT NULL, end INTEGER PRIMARY KEY, delta TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("ALTER TABLE baseline ADD COLUMN last_success INTEGER")
            db.execSQL("ALTER TABLE baseline ADD COLUMN issue TEXT")
            db.execSQL("UPDATE baseline SET last_success = time WHERE consent > 0 AND reading IS NOT NULL")
        }
    }

    fun collect(context: Context, now: Long, read: ((Context) -> PowerReport?)? = null) {
        val epoch = AppUsage.consentEpoch(context)
        if (now < epoch) return
        val current = try {
            when {
                epoch <= 0 -> null
                read == null -> readPowerReport(context)
                else -> EnergySample(read(context))
            }
        } catch (_: SecurityException) {
            EnergySample(null, EnergyIssue.ACCESS)
        } catch (_: RuntimeException) {
            EnergySample(null, EnergyIssue.UNAVAILABLE)
        }
        if (current == null && !file(context).exists()) return
        fun save() {
            Database(context).use { db ->
                db.writableDatabase.transaction {
                    prune(now)
                    if (current == null) {
                        // Revoked access breaks continuity without creating a record before opt-in.
                        execSQL(
                            "UPDATE baseline SET time=?, reading=NULL, issue=? WHERE time < ? AND reading IS NOT NULL",
                            arrayOf<Any>(now, EnergyIssue.ACCESS.name, now),
                        )
                    } else record(epoch, now, current)
                }
            }
        }
        if (current == null) save() else AppUsage.withConsent(context, epoch) { save() }
    }

    private fun SQLiteDatabase.record(epoch: Long, now: Long, current: EnergySample) {
        val report = current.report
        var issue = current.issue
        var lastSuccess = report?.let { now }
        val sql = "SELECT time, reading, last_success FROM baseline WHERE consent = ?"
        rawQuery(sql, arrayOf(epoch.toString())).use { previous ->
            if (!previous.moveToFirst()) return@use
            val start = previous.getLong(0)
            // A late reply from the other process must not replace a more recent attempt.
            if (start >= now) return
            if (report == null && !previous.isNull(2)) {
                lastSuccess = previous.getLong(2).takeIf { it >= now - RETENTION_MS }
            } else if (report != null) {
                val baseline = previous.getString(1)?.let(::decodePower)
                if (baseline != null) issue = recordInterval(start, now, baseline, report)
            }
        }
        // A failed attempt retains the previous success time but never its counters or failed command output.
        if (report == null && issue == null) issue = EnergyIssue.UNAVAILABLE
        execSQL(
            "INSERT OR REPLACE INTO baseline VALUES (1, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(epoch, now, report?.encode(), lastSuccess, issue?.name),
        )
    }

    private fun SQLiteDatabase.recordInterval(
        start: Long,
        now: Long,
        previous: PowerReport,
        current: PowerReport,
    ): EnergyIssue? {
        val delta = current.since(previous)
            ?: return if (current.source != previous.source) EnergyIssue.SOURCE_CHANGED else EnergyIssue.RESET
        // Keep the new baseline, but do not claim coverage for two disjoint readings.
        if (delta.totalMah != null || delta.uids.isNotEmpty() || delta.components.isNotEmpty()) {
            execSQL(
                "INSERT INTO intervals(start, end, delta) VALUES (?, ?, ?)",
                arrayOf<Any>(start, now, delta.encode()),
            )
        }
        return null
    }

    private fun SQLiteDatabase.prune(now: Long) {
        val cutoff = (now - RETENTION_MS).toString()
        delete("baseline", "time < ?", arrayOf(cutoff))
        delete("intervals", "start < ?", arrayOf(cutoff))
        execSQL("DELETE FROM intervals WHERE end <= (SELECT end FROM intervals ORDER BY end DESC LIMIT 1 OFFSET 4095)")
    }

    private inline fun <T> query(context: Context, read: (SQLiteDatabase) -> T): T? {
        if (!file(context).exists()) return null
        return try {
            Database(context).use { read(it.readableDatabase) }
        } catch (_: SQLiteException) {
            null
        }
    }

    fun report(context: Context, start: Long, end: Long): EnergyReport? {
        if (start >= end) return null
        return query(context) { db ->
            // Endpoints are snapshots of cumulative counters. Never prorate a partially selected interval.
            db.rawQuery(
                "SELECT start, end, delta FROM intervals WHERE start >= ? AND end <= ? ORDER BY end",
                arrayOf(maxOf(start, System.currentTimeMillis() - RETENTION_MS).toString(), end.toString()),
            ).use { cursor ->
                val summary = EnergySummary()
                while (cursor.moveToNext()) {
                    val delta = decodePower(cursor.getString(2)) ?: continue
                    summary.add(cursor.getLong(0), cursor.getLong(1), delta)
                }
                summary.report(end - start)
            }
        }
    }

    private const val DELTA_COLUMN = 3

    data class Status(val time: Long, val lastSuccess: Long?, val issue: EnergyIssue?, val estimate: PowerReport?) {
        val hasBothBreakdowns: Boolean
            get() = estimate != null && !estimate.partial &&
                estimate.uids.isNotEmpty() && estimate.components.isNotEmpty()
    }

    // The first sample is a baseline. Only a matching interval can establish attribution.
    fun status(context: Context, epoch: Long = AppUsage.consentEpoch(context)): Status? = query(context) { db ->
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        val sql = """SELECT time, last_success, issue, delta FROM baseline
                     LEFT JOIN intervals ON reading IS NOT NULL AND time = end
                     WHERE consent > 0 AND consent = ? AND time >= ?"""
        db.rawQuery(sql, arrayOf(epoch.toString(), cutoff.toString())).use { row ->
            if (!row.moveToFirst()) return null
            val issue = row.getString(2)?.let { name -> EnergyIssue.entries.find { it.name == name } }
            Status(
                row.getLong(0),
                if (row.isNull(1)) null else row.getLong(1).takeIf { it >= cutoff },
                issue,
                row.getString(DELTA_COLUMN)?.let(::decodePower),
            )
        }
    }

    fun lastReading(context: Context, epoch: Long = AppUsage.consentEpoch(context)): Status? =
        status(context, epoch)?.takeIf { it.lastSuccess == it.time }

    fun clear(context: Context) {
        if (!file(context).exists()) return
        Database(context).use { db ->
            db.writableDatabase.transaction {
                delete("baseline", null, null)
                delete("intervals", null, null)
            }
        }
    }

    fun monitors(context: Context, start: Long, end: Long): List<MonitorEnergy> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM || start >= end) return emptyList()
        val logs = LogDatabase(context.applicationContext)
        return try {
            logs.powerMonitorEnergy(HistoryRangeState(start, end))
        } catch (_: SQLiteException) {
            emptyList()
        } finally {
            logs.close()
        }
    }
}

private class EnergySummary {
    private var start: Long? = null
    private var end = 0L
    private var covered = 0L
    private var total: Double? = 0.0
    private var unattributed: Double? = 0.0

    private var partial = false

    private val sources = linkedSetOf<String>()
    private val uids = mutableMapOf<Int, UidPower>()
    private val components = mutableMapOf<String, Double>()

    private var durations: Map<String, Long>? = null

    // Only show a runtime if every included interval had a value for that component.
    private fun addDurations(next: Map<String, Long>) {
        val previous = durations
        durations = if (previous == null) next else buildMap {
            for ((key, before) in previous) {
                val increase = next[key] ?: continue
                if (increase <= Long.MAX_VALUE - before) put(key, before + increase)
            }
        }
    }

    fun add(from: Long, until: Long, delta: PowerReport) {
        if (from !in end..<until) return
        if (start == null) start = from
        end = until
        covered += until - from
        sources.add(delta.source)
        total = sumKnown(total, delta.totalMah)
        partial = partial || delta.partial
        // Components describe the same energy as UIDs. Never add them to the UID sum.
        val residual = if (delta.incompleteUids) null else delta.totalMah?.minus(
            delta.uids.values.sumOf {
                it.totalMah
            },
        )
        unattributed = sumKnown(unattributed, residual?.takeIf { it == 0.0 || (it > 0 && delta.uids.isNotEmpty()) })
        for ((key, value) in delta.components) components[key] = (components[key] ?: 0.0) + value
        addDurations(delta.durationsMillis)
        for ((uid, value) in delta.uids) {
            val before = uids[uid]
            uids[uid] = if (before == null) value else UidPower(
                before.totalMah + value.totalMah,
                sumKnown(before.foregroundMah, value.foregroundMah),
                sumKnown(before.backgroundMah, value.backgroundMah),
                sumKnown(before.serviceMah, value.serviceMah),
            )
        }
    }

    private fun sumKnown(a: Double?, b: Double?) = if (a == null || b == null) null else a + b

    fun report(requested: Long): EnergyReport? = start?.let {
        EnergyReport(
            sources.joinToString(), it, end, covered, partial || covered < requested,
            total, uids, components, unattributed,
            durations.orEmpty().filterKeys { key -> key in components },
        )
    }
}

private fun PowerReport.encode(): String = JSONObject()
    .put("start", startMillis)
    .put("source", source)
    .put("total", totalMah)
    .put("components", JSONObject(components))
    .apply { if (durationsMillis.isNotEmpty()) put("durationsMillis", JSONObject(durationsMillis)) }
    .put("omitsZeroRows", omitsZeroRows)
    .apply {
        if (incompleteUids) put("incompleteUids", true)
        if (incompleteComponents) put("incompleteComponents", true)
    }
    .put(
        "uids",
        JSONArray().apply {
            for ((uid, power) in uids) {
                put(
                    JSONArray().put(uid).put(power.totalMah).put(power.foregroundMah)
                        .put(power.backgroundMah).put(power.serviceMah),
                )
            }
        },
    ).toString()

private const val BACKGROUND_INDEX = 3
private const val SERVICE_INDEX = 4

private fun decodePower(encoded: String): PowerReport? = try {
    val obj = JSONObject(encoded)
    val rows = obj.getJSONArray("uids")
    val channels = obj.getJSONObject("components")
    PowerReport(
        obj.getLong("start"),
        obj.getString("source"),
        obj.optDouble("total").takeIf { it.isFinite() && it >= 0 },
        buildMap {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONArray(index)
                put(
                    row.getInt(0),
                    UidPower(
                        row.getDouble(1),
                        row.optDouble(2).takeIf(Double::isFinite),
                        row.optDouble(BACKGROUND_INDEX).takeIf(Double::isFinite),
                        row.optDouble(SERVICE_INDEX).takeIf(Double::isFinite),
                    ),
                )
            }
        },
        channels.keys().asSequence().associateWith { channels.getDouble(it) },
        obj.optBoolean("omitsZeroRows"),
        buildMap {
            val times = obj.optJSONObject("durationsMillis") ?: return@buildMap
            for (name in times.keys()) {
                val millis = times.optString(name).toLongOrNull() ?: continue
                if (millis >= 0) put(name, millis)
            }
        },
        incompleteUids = obj.optBoolean("incompleteUids"),
        incompleteComponents = obj.optBoolean("incompleteComponents"),
    )
} catch (_: JSONException) {
    null
}
