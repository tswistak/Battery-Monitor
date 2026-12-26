/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.analysis

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.os.SystemClock
import androidx.core.database.sqlite.transaction
import codes.swistak.batterymonitor.privileged.PrivilegedAccess

private const val DAY = 86_400_000L
private const val RETENTION = 30 * DAY
private const val MIN_READ_INTERVAL = 2_000L
private const val SOURCE_COLUMN = 3

private fun usageFile(context: Context) = context.noBackupFilesDir.resolve("app-usage.db")

internal object AppUsage {
    internal data class Status(val epoch: Long, val checked: Long, val latest: Long, val source: String?) {
        val direct get() = source == "Android" || source == "ADB"
        val continuous get() = latest > 0 && latest == checked
        val shellAccess get() = epoch > 0 && continuous && when (source) {
            "root" -> PrivilegedAccess.settings.root
            "Shizuku" -> PrivilegedAccess.settings.shizuku
            else -> false
        }

        fun authorized(context: Context) = epoch > 0 && (!direct || hasUsagePermission(context))

        fun due(now: Long, directSource: String?): Boolean {
            val revoked = direct && directSource == null && now > latest
            return when {
                epoch == 0L -> now - checked >= DAY
                now < checked -> false
                continuous && !revoked -> now - latest >= MIN_READ_INTERVAL
                else -> true
            }
        }
    }

    fun status(context: Context): Status? {
        if (!usageFile(context).exists()) return null
        return try {
            UsageDatabase(context).use { it.readableDatabase.status() }
        } catch (_: SQLiteException) {
            null
        }
    }

    fun enabled(context: Context) = (status(context)?.epoch ?: 0L) > 0
    fun consentEpoch(context: Context) = status(context)?.takeIf { it.authorized(context) }?.epoch ?: 0L
    fun hasUsagePermission(context: Context) = directSource(context) != null
    fun hasAccess(context: Context) = hasUsagePermission(context) || status(context)?.shellAccess == true

    // Both app processes use this same database transaction. Never hold it while waiting for a shell.
    fun withConsent(context: Context, epoch: Long, write: () -> Unit) {
        if (epoch <= 0) return
        UsageDatabase(context).use {
            it.writableDatabase.transaction {
                val current = status()
                if (current.epoch == epoch && current.authorized(context)) write()
            }
        }
    }

    fun setEnabled(context: Context, enabled: Boolean): Boolean = changeConsent(context, enabled)

    fun clear(context: Context): Boolean = changeConsent(context, null)

    fun collect(context: Context, now: Long) {
        val old = status(context) ?: return
        val direct = if (old.epoch > 0) directSource(context) else null
        if (!old.due(now, direct)) return

        // Never bridge a missing report, a reboot, or the end of the compact report's 24-hour window.
        val from = maxOf(old.checked, now - DAY, now - SystemClock.elapsedRealtime())
        val reading = if (old.epoch > 0) readUsage(context, old, direct, from, now) else null
        UsageDatabase(context).use {
            it.writableDatabase.transaction {
                if (status() != old) return@transaction
                val accepted = if (direct == null || directSource(context) == direct) reading else null
                saveUsage(old, from, now, accepted)
                prune(now)
            }
        }
    }

    fun partial(context: Context, start: Long, end: Long): Boolean {
        return start >= end || start < System.currentTimeMillis() - RETENTION || !usageFile(context).exists() ||
            UsageDatabase(context).use { helper ->
                helper.readableDatabase.rawQuery(
                    "SELECT 1 FROM coverage WHERE start <= ? AND stop >= ? LIMIT 1",
                    arrayOf(start.toString(), end.toString()),
                ).use { !it.moveToFirst() }
            }
    }

    fun intervals(context: Context, start: Long, end: Long): List<AppInterval> {
        if (start >= end || !usageFile(context).exists()) return emptyList()
        return UsageDatabase(context).use { helper ->
            val db = helper.readableDatabase
            val status = db.status()
            val stop = if (status.continuous) minOf(end, status.latest) else end
            if (start >= stop) emptyList() else db.rawQuery(
                """SELECT stamp, package, user, activity, resumed, uid FROM events
                   WHERE stamp >= ? AND stamp < ? ORDER BY stamp, rowid""",
                arrayOf(
                    maxOf(start.coerceAtLeast(0) - DAY, System.currentTimeMillis() - RETENTION).toString(),
                    stop.toString(),
                ),
            ).use { cursor ->
                val events = generateSequence {
                    if (!cursor.moveToNext()) null else AppEvent(
                        cursor.getLong(0),
                        cursor.getString(1),
                        cursor.getInt(2),
                        cursor.getInt(3),
                        cursor.getInt(4) == 1,
                        if (cursor.isNull(5)) null else cursor.getInt(5),
                    )
                }
                appIntervals(events, start, stop)
            }
        }
    }
}

@Suppress("DEPRECATION")
private fun directSource(context: Context): String? {
    val ops = context.getSystemService(AppOpsManager::class.java) ?: return null
    return try {
        when (
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                context.applicationInfo.uid,
                context.packageName,
            )
        ) {
            AppOpsManager.MODE_ALLOWED -> "Android"

            AppOpsManager.MODE_DEFAULT -> if (PrivilegedAccess.settings.adb &&
                context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) ==
                PackageManager.PERMISSION_GRANTED
            ) "ADB" else null

            else -> null
        }
    } catch (_: SecurityException) {
        null
    }
}

private data class UsageRead(val source: String, val events: List<AppEvent>)

private fun readUsage(context: Context, old: AppUsage.Status, direct: String?, from: Long, now: Long): UsageRead? =
    try {
        when {
            direct != null -> androidAppEvents(context, from, now)?.let { UsageRead(direct, it.withUids(context)) }

            // Revoking Usage Access must not silently switch a previously direct reader to root.
            old.direct -> null

            else -> readAnalysisCommand(context, AnalysisCommand.USAGE)?.let { report ->
                val events = shellAppEvents(report.text, from, now) ?: return@let null
                UsageRead(report.source, events.withUids(context))
            }
        }
    } catch (_: RuntimeException) {
        null
    }

private fun List<AppEvent>.withUids(context: Context): List<AppEvent> {
    val known = filter { it.resumed && it.userId == localProfile }.mapNotNull { it.packageName }
        .distinct().associateWith {
            try {
                context.packageManager.getPackageUid(it, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
    return map { if (it.userId == localProfile) it.copy(uid = known[it.packageName]) else it }
}

private class UsageDatabase(context: Context) :
    SQLiteOpenHelper(context, usageFile(context).absolutePath, null, 1),
    java.io.Closeable {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE status (epoch INTEGER, checked INTEGER, latest INTEGER, source TEXT)")
        db.execSQL("INSERT INTO status VALUES (0, 0, 0, NULL)")
        db.execSQL("CREATE TABLE coverage (start INTEGER PRIMARY KEY, stop INTEGER)")
        db.execSQL(
            """CREATE TABLE events (
                   stamp INTEGER, package TEXT, user INTEGER, activity INTEGER, resumed INTEGER, uid INTEGER)""",
        )
        db.execSQL("CREATE INDEX event_time ON events(stamp)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}

private fun SQLiteDatabase.status(): AppUsage.Status =
    rawQuery("SELECT epoch, checked, latest, source FROM status", null).use {
        check(it.moveToFirst())
        AppUsage.Status(it.getLong(0), it.getLong(1), it.getLong(2), it.getString(SOURCE_COLUMN))
    }

private fun changeConsent(context: Context, enabled: Boolean?): Boolean = try {
    UsageDatabase(context).use {
        it.writableDatabase.transaction {
            val old = status()
            val on = enabled ?: (old.epoch > 0)
            if (enabled == null) {
                delete("events", null, null)
                delete("coverage", null, null)
                AnalysisEnergy.clear(context)
            } else {
                if (enabled == (old.epoch > 0) && (!enabled || old.authorized(context))) return@transaction
                if (old.continuous) closeActivities(old.latest)
            }
            val now = maxOf(System.currentTimeMillis(), old.epoch + 1, old.checked + 1)
            val suspended = if (enabled == null && old.direct) old.source else null
            execSQL(
                "UPDATE status SET epoch=?, checked=?, latest=0, source=?",
                arrayOf<Any?>(if (on) now else 0L, now, suspended),
            )
        }
    }
    true
} catch (_: SQLiteException) {
    false
}

private fun SQLiteDatabase.saveUsage(old: AppUsage.Status, from: Long, now: Long, reading: UsageRead?) {
    val interrupted = reading == null || old.source != reading.source || from != old.checked
    if (old.continuous && interrupted) closeActivities(old.latest)
    if (reading == null) {
        execSQL("UPDATE status SET checked=?", arrayOf(now))
        return
    }
    // Following an access outage the exact time access returned is unknown.
    if (from < now && (old.continuous || old.latest == 0L)) {
        insertEvents(reading.events)
        execSQL(
            """INSERT OR REPLACE INTO coverage VALUES
               (COALESCE((SELECT start FROM coverage WHERE stop=?), ?), ?)""",
            arrayOf(from, from, now),
        )
    }
    execSQL("UPDATE status SET checked=?, latest=?, source=?", arrayOf<Any?>(now, now, reading.source))
}

private fun SQLiteDatabase.closeActivities(time: Long) = execSQL("INSERT INTO events(stamp) VALUES (?)", arrayOf(time))

private fun SQLiteDatabase.insertEvents(events: List<AppEvent>) {
    for (event in events) {
        execSQL(
            "INSERT INTO events VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                event.time,
                event.packageName,
                event.userId,
                event.activity,
                if (event.resumed) 1 else 0,
                event.uid,
            ),
        )
    }
}

private fun SQLiteDatabase.prune(now: Long) {
    val cutoff = (now - RETENTION).toString()
    delete("events", "stamp < ?", arrayOf(cutoff))
    delete("coverage", "stop < ?", arrayOf(cutoff))
    if (delete("events", "rowid <= (SELECT MAX(rowid) FROM events) - 100000", null) != 0) {
        execSQL("DELETE FROM coverage WHERE stop < (SELECT MIN(stamp) FROM events)")
        execSQL("UPDATE coverage SET start = MAX(start, (SELECT MIN(stamp) FROM events))")
    }
}
