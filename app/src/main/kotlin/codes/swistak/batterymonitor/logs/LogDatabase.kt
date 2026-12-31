/*
    Copyright (c) 2009-2020 Darshan Computing, LLC
    Modified in 2026 by Tomasz Świstak <tomasz@swistak.codes> for the Battery Monitor fork.
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.logs

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import androidx.core.database.sqlite.transaction
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageValidator
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.widgets.WidgetSettingsReceiver

internal data class LogRecord @JvmOverloads constructor(
    val status: Int,
    val charge: Int?,
    val time: Long,
    val temperature: Int?,
    val voltage: Int?,
    val currentMicroAmps: Long? = null,
    val remainingChargeMicroampHours: Long? = null,
    val powerMonitors: List<PowerMonitorObservation> = emptyList(),
    val chargeWarning: Boolean = false,
    val chargeSession: String? = null,
    val currentSource: String? = null,
    val currentMultiplier: Int? = null,
    val currentMultiplierAutomatic: Boolean? = null,
)

internal data class HistoryPowerMonitorChannel(val channel: PowerMonitorChannel, val hasAveragePower: Boolean)

internal data class HistoryPowerMonitorSample(
    val parent: HistoryKey,
    val observation: PowerMonitorObservation,
    val bootId: Long? = null,
)

internal sealed interface LogResult {
    data object Inserted : LogResult
    data object Duplicate : LogResult
    data class Failed(val error: Throwable) : LogResult
}

internal class LogDatabase(context: Context?) {
    companion object {
        private const val LOG_TAG = "LogDatabase"

        private const val SAMPLE_CLOCK_TOLERANCE_MS = 2_000L

        private const val DATABASE_NAME = "logs.db"

        private const val CHARGE_ASSESSMENT_VERSION = 9

        private const val CURRENT_SOURCE_VERSION = 10
        private const val CURRENT_ORIGIN_VERSION = 11
        internal const val DATABASE_VERSION = CURRENT_ORIGIN_VERSION
        private const val CHARGE_SESSION_INDEX = 9
        private const val CURRENT_SOURCE_INDEX = CHARGE_SESSION_INDEX + 1
        private const val CURRENT_MULTIPLIER_INDEX = CURRENT_SOURCE_INDEX + 1
        private const val CURRENT_ORIGIN_INDEX = CURRENT_MULTIPLIER_INDEX + 1
        private const val HISTORY_COLUMN_COUNT = CURRENT_ORIGIN_INDEX + 1

        private const val POWER_MONITORS_TABLE = "power_monitor_observations"
        private const val POWER_MONITOR_COLUMNS =
            "monitor_type, monitor_name, discriminator, segment, energy_uj, " +
                "source_elapsed_ms, source_time_ms, interval_ms, interval_uj"
        internal const val HISTORY_CHANGE_LIMIT = 128
        private const val HISTORY_CHANGES_TABLE = "history_changes"

        private const val LOG_TABLE_NAME = "logs"

        private const val KEY_ID = "_id"
        const val KEY_STATUS_CODE: String = "status"
        const val KEY_CHARGE: String = "charge"
        const val KEY_TIME: String = "time"
        const val KEY_TEMPERATURE: String = "temperature"
        const val KEY_VOLTAGE: String = "voltage"
        const val KEY_CURRENT: String = "current"
        const val KEY_REMAINING_CHARGE: String = "remaining_charge_uah"

        const val ACTION_HISTORY_CHANGED = "codes.swistak.batterymonitor.HISTORY_CHANGED"

        const val STATUS_BOOT_COMPLETED: Int = -1

        // Values for status_age
        const val STATUS_NEW: Int = 0
        const val STATUS_OLD: Int = 1
        const val STATUS_SAMPLE: Int = 2

        /* My cursor adapter was getting a bit complicated since it could only see one datum at a time, and
       how I want to present the data depends on several interrelated factors.  Storing all three of
       these items together simplifies things. */
        internal fun encodeStatus(status: Int, plugged: Int, statusAge: Int): Int {
            return status + (plugged * 10) + (statusAge * 100)
        }

        /* Returns [status, plugged, status_age] */
        fun decodeStatus(statusCode: Int): IntArray {
            var statusCode = statusCode
            if (statusCode < 0) return intArrayOf(statusCode, 0, 0)

            val a = IntArray(3)

            a[2] = statusCode / 100
            statusCode -= a[2] * 100
            a[1] = statusCode / 10
            statusCode -= a[1] * 10
            a[0] = statusCode

            return a
        }
    }

    private val appContext = context?.applicationContext

    fun historyChanges(since: Long?, range: HistoryRangeState?): HistoryChanges {
        openDBs()
        return checkNotNull(rdb).rawQuery(
            "SELECT MIN(revision), MAX(revision), MAX(CASE WHEN revision > ? AND first_time <= ? AND last_time >= ? THEN 1 ELSE 0 END) FROM $HISTORY_CHANGES_TABLE",
            arrayOf(
                (since ?: -1).toString(),
                (range?.exportThrough ?: Long.MAX_VALUE).toString(),
                (range?.start ?: Long.MIN_VALUE).toString(),
            ),
        ).use { cursor ->
            cursor.moveToFirst()
            val first = if (cursor.isNull(0)) 0L else cursor.getLong(0)
            val latest = if (cursor.isNull(1)) 0L else cursor.getLong(1)
            // A cursor older than the bounded journal must refresh rather than miss a committed change.
            HistoryChanges(
                latest,
                since == null || since > latest || since < first - 1 || cursor.getInt(2) != 0,
            )
        }
    }

    private fun SQLiteDatabase.recordHistoryChange(first: Long, last: Long) {
        val values = ContentValues().apply {
            put("first_time", first)
            put("last_time", last)
        }
        val revision = insertOrThrow(HISTORY_CHANGES_TABLE, null, values)
        delete(
            HISTORY_CHANGES_TABLE,
            "revision <= ?",
            arrayOf((revision - HISTORY_CHANGE_LIMIT).toString()),
        )
    }

    private fun SQLiteDatabase.affectedTimes(where: String? = null, args: Array<String>? = null): LongRange? {
        val predicate = " WHERE time IS NOT NULL" + where?.let { " AND ($it)" }.orEmpty()
        val parentRange = rawQuery(
            "SELECT (SELECT time FROM logs$predicate ORDER BY time ASC, _id ASC LIMIT 1), (SELECT time FROM logs$predicate ORDER BY time DESC, _id DESC LIMIT 1)",
            args?.let { it + it },
        ).use { cursor ->
            cursor.moveToFirst()
            if (cursor.isNull(0)) null else cursor.getLong(0)..cursor.getLong(1)
        } ?: return null
        val sourceRange = if (where == null) powerMonitorTimeBounds() else rawQuery(
            "SELECT MIN(source_time_ms), MAX(source_time_ms) FROM $POWER_MONITORS_TABLE WHERE log_id IN (SELECT _id FROM logs$predicate)",
            args,
        ).use { cursor ->
            cursor.moveToFirst()
            if (cursor.isNull(0)) null else cursor.getLong(0)..cursor.getLong(1)
        }
        return sourceRange?.let {
            minOf(parentRange.first, it.first)..maxOf(
                parentRange.last,
                it.last,
            )
        } ?: parentRange
    }

    private fun SQLiteDatabase.powerMonitorTimeBounds(nonnegative: Boolean = false): LongRange? {
        val where = if (nonnegative) " WHERE source_time_ms >= 0" else ""
        val values = "SELECT source_time_ms FROM $POWER_MONITORS_TABLE$where"
        return rawQuery(
            "SELECT ($values ORDER BY source_time_ms LIMIT 1), ($values ORDER BY source_time_ms DESC LIMIT 1)",
            null,
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getLong(0)..cursor.getLong(
                1,
            )
        }
    }

    private fun LogRecord.affectedHistoryTimes(): LongRange =
        minOf(time, powerMonitors.minOfOrNull { it.sourceTimeMillis } ?: time)..maxOf(
            time,
            powerMonitors.maxOfOrNull { it.sourceTimeMillis } ?: time,
        )

    private fun historyChanged(explicit: Boolean = false) {
        val context = appContext ?: return
        try {
            context.sendBroadcast(Intent(ACTION_HISTORY_CHANGED).setPackage(context.packageName))
            if (explicit) WidgetSettingsReceiver.historyChanged(context)
        } catch (error: RuntimeException) {
            Log.w(LOG_TAG, "Unable to notify history consumers", error)
        }
    }

    private val mSQLOpenHelper: SQLOpenHelper = SQLOpenHelper(context)
    private var rdb: SQLiteDatabase? = null
    private var wdb: SQLiteDatabase? = null

    init {
        openDBs()
    }

    private fun openDBs() {
        if (rdb == null || !rdb!!.isOpen) {
            try {
                rdb = mSQLOpenHelper.readableDatabase
            } catch (e: SQLiteException) {
                rdb = null
                Log.e(LOG_TAG, "Unable to open the log database for reading", e)
            }
        }

        if (wdb == null || !wdb!!.isOpen) {
            try {
                wdb = mSQLOpenHelper.writableDatabase
            } catch (e: SQLiteException) {
                wdb = null
                Log.e(LOG_TAG, "Unable to open the log database for writing", e)
            }
        }
    }

    private fun closeDatabaseHandles() {
        val readableDatabase = rdb
        val writableDatabase = wdb
        rdb = null
        wdb = null

        try {
            readableDatabase?.close()
        } catch (e: RuntimeException) {
            Log.w(LOG_TAG, "Unable to close the readable log database handle", e)
        }
        if (writableDatabase !== readableDatabase) {
            try {
                writableDatabase?.close()
            } catch (e: RuntimeException) {
                Log.w(LOG_TAG, "Unable to close the writable log database handle", e)
            }
        }
    }

    private fun requireDatabases(): Pair<SQLiteDatabase, SQLiteDatabase> {
        openDBs()
        val readableDatabase =
            rdb ?: throw SQLiteException("Log database is unavailable for reading")
        val writableDatabase =
            wdb ?: throw SQLiteException("Log database is unavailable for writing")
        return readableDatabase to writableDatabase
    }

    private inline fun writeWithRetry(
        operationName: String,
        operation: (SQLiteDatabase, SQLiteDatabase) -> LogResult,
    ): LogResult {
        var firstError: SQLiteException? = null
        repeat(2) { attempt ->
            try {
                val (readableDatabase, writableDatabase) = requireDatabases()
                return operation(readableDatabase, writableDatabase)
            } catch (e: SQLiteException) {
                if (attempt == 0) {
                    firstError = e
                    Log.w(
                        LOG_TAG,
                        "$operationName failed; reopening the database and retrying once",
                        e,
                    )
                    closeDatabaseHandles()
                } else {
                    firstError?.let { e.addSuppressed(it) }
                    Log.e(LOG_TAG, "$operationName failed after retry", e)
                    return LogResult.Failed(e)
                }
            } catch (e: RuntimeException) {
                Log.e(LOG_TAG, "$operationName failed", e)
                return LogResult.Failed(e)
            }
        }
        error("Unreachable")
    }

    fun close() {
        closeDatabaseHandles()
    }

    fun <T> readHistory(
        query: HistoryQuery,
        includeComponentCounts: Boolean = false,
        block: (Sequence<HistoryRecord>) -> T,
    ): T {
        openDBs()
        val database = checkNotNull(rdb) { "Log database is unavailable" }
        val sql = if (includeComponentCounts) {
            "SELECT parent.*, (SELECT COUNT(*) FROM $POWER_MONITORS_TABLE WHERE log_id = parent._id) " +
                "FROM (${query.sql}) parent"
        } else {
            query.sql
        }
        return database.rawQuery(sql, query.args).use { cursor ->
            block(
                sequence {
                    while (cursor.moveToNext()) {
                        yield(
                            HistoryRecord(
                                cursor.getLong(0),
                                cursor.logRecord(),
                                componentCount = if (includeComponentCounts) cursor.getInt(
                                    HISTORY_COLUMN_COUNT,
                                ) else 0,
                            ),
                        )
                    }
                },
            )
        }
    }

    private fun Cursor.logRecord() = LogRecord(
        status = getInt(1),
        charge = getNullableInt(2),
        time = getLong(3),
        temperature = getNullableInt(4),
        voltage = getNullableInt(5)?.takeIf(BatteryVoltageValidator::isValidBroadcastMillivolts),
        currentMicroAmps = getNullableLong(6),
        remainingChargeMicroampHours = getNullableLong(7),
        chargeWarning = getInt(8) == 1 && !isNull(7),
        chargeSession = getString(CHARGE_SESSION_INDEX),
        currentSource = getString(CURRENT_SOURCE_INDEX),
        currentMultiplier = getNullableInt(CURRENT_MULTIPLIER_INDEX),
        currentMultiplierAutomatic = getNullableInt(CURRENT_ORIGIN_INDEX)?.let { it == 1 },
    )

    private fun Cursor.powerMonitorObservation(offset: Int) = PowerMonitorObservation(
        channel = PowerMonitorChannel(getInt(offset), getString(offset + 1), getString(offset + 2)),
        segment = getString(offset + 3),
        energyMicroJoules = getLong(offset + 4),
        sourceElapsedMillis = getLong(offset + 5),
        sourceTimeMillis = getLong(offset + 6),
        intervalMillis = getNullableLong(offset + 7),
        intervalMicroJoules = getNullableLong(offset + 8),
    )

    fun powerMonitorChannels(range: HistoryRangeState): List<HistoryPowerMonitorChannel> {
        openDBs()
        return checkNotNull(rdb).rawQuery(
            """SELECT monitor_type, monitor_name, discriminator, MAX(interval_ms IS NOT NULL)
               FROM $POWER_MONITORS_TABLE
               WHERE source_time_ms >= ? AND source_time_ms ${range.endOperator} ?
               GROUP BY monitor_type, monitor_name, discriminator
               ORDER BY monitor_name COLLATE NOCASE, monitor_name, monitor_type, discriminator""",
            arrayOf(range.start.toString(), range.end.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        HistoryPowerMonitorChannel(
                            PowerMonitorChannel(
                                cursor.getInt(0),
                                cursor.getString(1),
                                cursor.getString(2),
                            ),
                            cursor.getInt(3) != 0,
                        ),
                    )
                }
            }
        }
    }

    fun <T> readPowerMonitorSeries(
        range: HistoryRangeState,
        channel: PowerMonitorChannel,
        viewport: HistoryRangeState = range,
        block: (Sequence<HistoryPowerMonitorSample>) -> T,
    ): T {
        require(viewport.start >= range.start && viewport.end <= range.end)
        openDBs()
        val database = checkNotNull(rdb)
        fun query(times: HistoryRangeState, order: String = "ASC", limit: String = "") = database.rawQuery(
            """SELECT logs.time, log_id, $POWER_MONITOR_COLUMNS,
                       (SELECT boot._id FROM logs boot WHERE boot.status = $STATUS_BOOT_COMPLETED
                        AND boot.time <= source_time_ms ORDER BY boot.time DESC, boot._id DESC LIMIT 1)
                   FROM $POWER_MONITORS_TABLE JOIN logs ON logs._id = log_id
                   WHERE monitor_type = ? AND monitor_name = ? AND discriminator IS NULLIF(?, '')
                     AND source_time_ms >= ? AND source_time_ms ${times.endOperator} ?
                   ORDER BY source_time_ms $order, log_id $order $limit""",
            arrayOf(
                channel.type.toString(),
                channel.name,
                channel.discriminator.orEmpty(),
                times.start.toString(),
                times.end.toString(),
            ),
        )

        fun Cursor.sample() = HistoryPowerMonitorSample(
            HistoryKey(getLong(0), getLong(1)),
            powerMonitorObservation(2),
            getNullableLong(11),
        )

        val before = if (viewport.start > range.start) {
            query(HistoryRangeState(range.start, viewport.start), "DESC", "LIMIT 1").use {
                if (it.moveToFirst()) it.sample() else null
            }
        } else null
        val after = if (viewport.end < range.end) {
            query(HistoryRangeState(viewport.end, range.end), limit = "LIMIT 1").use {
                if (it.moveToFirst()) it.sample() else null
            }
        } else null
        return query(viewport).use { cursor ->
            block(
                sequence {
                    before?.let { yield(it) }
                    while (cursor.moveToNext()) yield(cursor.sample())
                    after?.let { yield(it) }
                },
            )
        }
    }

    fun readPowerMonitorDetails(ids: List<Long>): Map<Long, List<PowerMonitorObservation>> {
        if (ids.isEmpty()) return emptyMap()
        openDBs()
        val database = checkNotNull(rdb)
        val readings = mutableMapOf<Long, MutableList<PowerMonitorObservation>>()
        for (batch in ids.distinct().chunked(500)) {
            val placeholders = batch.joinToString(",") { "?" }
            database.rawQuery(
                "SELECT log_id, $POWER_MONITOR_COLUMNS FROM $POWER_MONITORS_TABLE WHERE log_id IN ($placeholders) ORDER BY log_id, rowid",
                batch.map(Long::toString).toTypedArray(),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    readings.getOrPut(cursor.getLong(0)) { mutableListOf() }
                        .add(cursor.powerMonitorObservation(1))
                }
            }
        }
        return readings
    }

    fun readLatestPowerMonitorBaselines(
        segmentPrefix: String,
        channels: Collection<PowerMonitorChannel>,
    ): List<PowerMonitorObservation> {
        if (channels.isEmpty()) return emptyList()
        require(segmentPrefix.endsWith(':'))
        openDBs()
        val database = checkNotNull(rdb)
        val segmentUpperBound = segmentPrefix.dropLast(1) + ';'
        return buildList {
            // Three SQL variables per channel, below Android's oldest SQLite limit of 999.
            for (batch in channels.distinct().chunked(300)) {
                val values = batch.joinToString(",") { "(?, ?, NULLIF(?, ''))" }
                val args = batch.flatMap {
                    listOf(
                        it.type.toString(),
                        it.name,
                        it.discriminator.orEmpty(),
                    )
                }
                database.rawQuery(
                    """WITH requested(type, name, local_id) AS (VALUES $values)
                       SELECT $POWER_MONITOR_COLUMNS FROM requested JOIN $POWER_MONITORS_TABLE ON rowid = (
                           SELECT candidate.rowid FROM $POWER_MONITORS_TABLE candidate
                           WHERE candidate.monitor_type = requested.type AND candidate.monitor_name = requested.name
                             AND candidate.discriminator IS requested.local_id
                             AND candidate.captured_by_sampler = 1
                             AND candidate.segment >= ? AND candidate.segment < ?
                           ORDER BY candidate.log_id DESC LIMIT 1)""",
                    (args + listOf(segmentPrefix, segmentUpperBound)).toTypedArray(),
                ).use { cursor ->
                    while (cursor.moveToNext()) add(cursor.powerMonitorObservation(0))
                }
            }
        }
    }

    fun retainedHistoryRange(includeComponents: Boolean = true): HistoryRangeState? {
        openDBs()
        val database = checkNotNull(rdb) { "Log database is unavailable" }
        val parents = database.rawQuery(
            "SELECT (SELECT time FROM logs WHERE time >= 0 ORDER BY time ASC, _id ASC LIMIT 1), " +
                "(SELECT time FROM logs WHERE time >= 0 ORDER BY time DESC, _id DESC LIMIT 1)",
            null,
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getLong(0)..cursor.getLong(
                1,
            )
        }
        val components =
            if (includeComponents) database.powerMonitorTimeBounds(nonnegative = true) else null
        val first = listOfNotNull(parents?.first, components?.first).minOrNull() ?: return null
        val last = maxOf(parents?.last ?: first, components?.last ?: first)
        return HistoryRangeState(first.coerceAtMost(Long.MAX_VALUE - 1), historyExclusiveEnd(last))
    }

    fun deleteHistory(range: HistoryRangeState?) {
        val where = range?.let { "time >= ? AND time ${it.endOperator} ?" }
        val args = range?.let { arrayOf(it.start.toString(), it.end.toString()) }
        deleteHistoryRows(where, args)
    }

    fun deleteEntry(key: HistoryKey) {
        val args = arrayOf(key.id.toString(), key.time.toString())
        check(deleteHistoryRows("$KEY_ID = ? AND $KEY_TIME = ?", args) == 1) { "History entry no longer exists" }
    }

    private fun deleteHistoryRows(where: String?, args: Array<String>?): Int {
        openDBs()
        val database = checkNotNull(wdb) { "Log database is unavailable" }
        val deleted = database.transaction {
            val times = affectedTimes(where, args)
            delete(LOG_TABLE_NAME, where ?: "1", args).also { deleted ->
                if (deleted > 0) recordHistoryChange(
                    times?.first ?: Long.MIN_VALUE,
                    times?.last ?: Long.MAX_VALUE,
                )
            }
        }
        if (deleted > 0) historyChanged(explicit = true)
        return deleted
    }

    // A first reading without a charger is also marked NEW. Require a continuous run back to
    // the immediately preceding powered reading, including ties ordered by insertion id.
    fun recoverUnplug(now: Long, bootTime: Long, lastSampleTime: Long): LogRecord? {
        // The time index finds the newest marker. Read only its predecessor and subsequent rows
        // in insertion order, so a clock rollback cannot hide an intervening event.
        val marker = encodeStatus(BatteryInfo.STATUS_UNPLUGGED, BatteryInfo.PLUGGED_UNPLUGGED, STATUS_NEW)
        val query = HistoryQuery(
            """SELECT $HISTORY_COLUMNS FROM logs WHERE _id >= (
               SELECT _id FROM logs WHERE time >= ? AND status = $marker
               ORDER BY time DESC, _id DESC LIMIT 1
               ) - 1 ORDER BY _id DESC""",
            arrayOf(bootTime.toString()),
        )
        return readHistory(query) { rows ->
            val iterator = rows.iterator()
            val latest = if (iterator.hasNext()) iterator.next() else return@readHistory null
            val aligned = kotlin.math.abs(latest.record.time - lastSampleTime) <= SAMPLE_CLOCK_TOLERANCE_MS
            if (latest.record.time <= now && aligned) findUnplug(latest, iterator, bootTime) else null
        }
    }

    private fun findUnplug(latest: HistoryRecord, rows: Iterator<HistoryRecord>, bootTime: Long): LogRecord? {
        var current = latest
        while (rows.hasNext()) {
            val record = current.record
            val (status, plugged, age) = decodeStatus(record.status)
            val unplugged = status == BatteryInfo.STATUS_UNPLUGGED && plugged == BatteryInfo.PLUGGED_UNPLUGGED
            val previous = rows.next()
            val consecutive = previous.id == current.id - 1 &&
                previous.record.time in bootTime.coerceAtLeast(1L)..record.time
            if (!unplugged || age !in STATUS_NEW..STATUS_SAMPLE || !consecutive) break
            if (age == STATUS_NEW) {
                val previousSource = decodeStatus(previous.record.status)[1]
                return record.takeIf {
                    BatteryInfo.isConnected(previousSource) && it.charge in 0..BatteryInfo.FULL_PERCENT
                }
            }
            current = previous
        }
        return null
    }

    fun historyDuration(entry: HistoryRecord): Long? {
        val record = entry.record
        val status = decodeStatus(record.status)
        if (status[2] == STATUS_SAMPLE) return null
        val previous = when (historyEventCode(record.status)) {
            HistoryEvent.DISCONNECTED -> HistoryEvent.CONNECTED
            HistoryEvent.CONNECTED -> HistoryEvent.DISCONNECTED
            else -> if (status[0] == BatteryInfo.STATUS_FULLY_CHARGED) HistoryEvent.CONNECTED else return null
        }
        openDBs()
        val preceding = "time <= ? AND (time < ? OR _id < ?)"
        val key = arrayOf(record.time.toString(), record.time.toString(), entry.id.toString())
        return checkNotNull(rdb).rawQuery(
            """SELECT time, status FROM logs WHERE $preceding AND status < 100
               AND time >= COALESCE((SELECT time FROM logs WHERE $preceding
                   AND status IN (0, $STATUS_BOOT_COMPLETED) ORDER BY time DESC, _id DESC LIMIT 1), 0)
               ORDER BY time DESC, _id DESC""",
            key + key,
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            do {
                val time = cursor.getLong(0)
                val code = cursor.getInt(1)
                val before = if (cursor.moveToNext()) cursor.getInt(1) else null
                val event = historyEventCode(code, before)
                if (event != null) return@use (record.time - time).takeIf { event == previous }
            } while (before != null)
            null
        }
    }

    fun <T> readLogRecords(block: (Sequence<LogRecord>) -> T): T = readExportRecords(null, null, null) { records ->
        block(records.map { it.record })
    }

    fun <T> readExportRecords(
        afterExclusive: Long?,
        throughInclusive: Long?,
        afterId: Long?,
        block: (Sequence<HistoryRecord>) -> T,
    ): T {
        val whereParts = mutableListOf<String>()
        val whereArgs = mutableListOf<String>()
        afterExclusive?.let {
            whereParts += if (afterId == null) "$KEY_TIME > ?"
            else "($KEY_TIME > ? OR ($KEY_TIME = ? AND logs.$KEY_ID > ?))"
            whereArgs += it.toString()
            if (afterId != null) whereArgs += listOf(it.toString(), afterId.toString())
        }
        throughInclusive?.let {
            whereParts += "$KEY_TIME <= ?"
            whereArgs += it.toString()
        }
        val where = if (whereParts.isEmpty()) "" else " WHERE ${whereParts.joinToString(" AND ")}"
        openDBs()
        // A single cursor streams parents with their children under the same query snapshot.
        return checkNotNull(rdb).rawQuery(
            """SELECT logs.$HISTORY_COLUMNS, log_id, $POWER_MONITOR_COLUMNS
               FROM logs LEFT JOIN $POWER_MONITORS_TABLE monitors ON logs._id = monitors.log_id
               $where ORDER BY logs.time, logs._id, monitors.rowid""",
            whereArgs.toTypedArray(),
        ).use { cursor ->
            block(
                sequence {
                    var hasRow = cursor.moveToFirst()
                    while (hasRow) {
                        val id = cursor.getLong(0)
                        val record = cursor.logRecord()
                        val children = buildList {
                            do {
                                if (!cursor.isNull(HISTORY_COLUMN_COUNT)) {
                                    add(cursor.powerMonitorObservation(HISTORY_COLUMN_COUNT + 1))
                                }
                                hasRow = cursor.moveToNext()
                            } while (hasRow && cursor.getLong(0) == id)
                        }
                        yield(HistoryRecord(id, record.copy(powerMonitors = children), children.size))
                    }
                },
            )
        }
    }

    // The platform-only E2E helper seeds the installed APK through this Java-callable overload.
    fun replaceAllLogs(records: List<LogRecord>) = replaceAllLogs(records.asSequence())
    fun replaceAllLogs(records: Sequence<LogRecord>) = writeLogs(records, replaceExisting = true)
    fun addLogs(records: Sequence<LogRecord>) = writeLogs(records, replaceExisting = false)

    private fun writeLogs(records: Sequence<LogRecord>, replaceExisting: Boolean) {
        openDBs()
        val database = checkNotNull(wdb) { "Log database is unavailable" }
        val changed = database.transaction {
            val previousTimes = if (replaceExisting) affectedTimes() else null
            val deleted = if (replaceExisting) database.delete(LOG_TABLE_NAME, "1", null) else 0
            var inserted = false
            var first = previousTimes?.first ?: Long.MAX_VALUE
            var last = previousTimes?.last ?: Long.MIN_VALUE
            for (record in records) {
                insertRecord(record, record.status)
                inserted = true
                val times = record.affectedHistoryTimes()
                first = minOf(first, times.first)
                last = maxOf(last, times.last)
            }
            val changed = deleted > 0 || inserted
            if (changed) {
                if (inserted || previousTimes != null) recordHistoryChange(first, last)
                else recordHistoryChange(Long.MIN_VALUE, Long.MAX_VALUE)
            }
            changed
        }
        if (changed) historyChanged(explicit = true)
    }

    private fun Cursor.getNullableInt(columnIndex: Int): Int? = if (isNull(columnIndex)) null else getInt(columnIndex)

    private fun ContentValues.putNullable(key: String, value: Int?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun Cursor.getNullableLong(columnIndex: Int): Long? =
        if (isNull(columnIndex)) null else getLong(columnIndex)

    private fun ContentValues.putNullable(key: String, value: Long?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun SQLiteDatabase.insertRecord(record: LogRecord, status: Int, capturedBySampler: Boolean = false) {
        val values = ContentValues().apply {
            put(KEY_STATUS_CODE, status)
            putNullable(KEY_CHARGE, record.charge)
            put(KEY_TIME, record.time)
            putNullable(KEY_TEMPERATURE, record.temperature)
            putNullable(KEY_VOLTAGE, record.voltage)
            putNullable(KEY_CURRENT, record.currentMicroAmps)
            if (record.currentMicroAmps != null) {
                put("current_source", record.currentSource)
                putNullable("current_multiplier", record.currentMultiplier)
                if (record.currentMultiplier != null) put("current_multiplier_auto", record.currentMultiplierAutomatic)
            }
            putNullable(KEY_REMAINING_CHARGE, record.remainingChargeMicroampHours)
            if (record.remainingChargeMicroampHours != null) {
                if (record.chargeWarning) put("charge_warning", 1)
                if (capturedBySampler) put("charge_session", record.chargeSession)
            }
        }
        val id = insertOrThrow(LOG_TABLE_NAME, null, values)
        for ((
            channel, segment, energyMicroJoules, sourceElapsedMillis, sourceTimeMillis,
            intervalMillis, intervalMicroJoules,
        ) in record.powerMonitors) {
            val child = ContentValues().apply {
                put("log_id", id)
                put("monitor_type", channel.type)
                put("monitor_name", channel.name)
                put("discriminator", channel.discriminator)
                put("segment", segment)
                put("energy_uj", energyMicroJoules)
                put("source_elapsed_ms", sourceElapsedMillis)
                put("source_time_ms", sourceTimeMillis)
                putNullable("interval_ms", intervalMillis)
                putNullable("interval_uj", intervalMicroJoules)
                put("captured_by_sampler", if (capturedBySampler) 1 else 0)
            }
            insertOrThrow(POWER_MONITORS_TABLE, null, child)
        }
    }

    private fun SQLiteDatabase.latestBatteryStatus(): LogRecord? = rawQuery(
        "SELECT status, charge FROM logs ORDER BY _id DESC LIMIT 1",
        null,
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else LogRecord(
            cursor.getInt(0),
            cursor.getNullableInt(1),
            0,
            null,
            null,
        )
    }

    fun shouldCollectPowerMonitors(
        observation: LogRecord,
        elapsed: Long,
        sampler: BatteryHistorySampler,
        loggingEnabled: Boolean,
        newStatus: Boolean = false,
    ): Boolean {
        if (!loggingEnabled) return false
        openDBs()
        val database = rdb ?: return false
        return try {
            sampler.statusAge(
                database.latestBatteryStatus(),
                observation,
                elapsed,
                newStatus,
            ) != null
        } catch (_: SQLiteException) {
            false
        }
    }

    fun markSuspect(session: String): LogResult {
        val result = writeWithRetry("Marking inconsistent charge readings") { _, db ->
            db.transaction {
                // A short reversal may have a provisional ID before charging resumes.
                // Bound it by this session's local inserts. Imported rows have no token.
                val where = "charge_session IS NOT NULL AND charge_warning IS NULL AND " +
                    "remaining_charge_uah IS NOT NULL AND _id BETWEEN " +
                    "(SELECT MIN(_id) FROM logs WHERE charge_session = ?) AND " +
                    "(SELECT MAX(_id) FROM logs WHERE charge_session = ?)"
                val args = arrayOf(session, session)
                val range = affectedTimes(where, args) ?: return@transaction LogResult.Duplicate
                update(LOG_TABLE_NAME, ContentValues().apply { put("charge_warning", 1) }, where, args)
                recordHistoryChange(range.first, range.last)
                LogResult.Inserted
            }
        }
        if (result == LogResult.Inserted) historyChanged(explicit = true)
        return result
    }

    fun suspectSessions(): Set<String> = requireDatabases().first.rawQuery(
        "SELECT DISTINCT charge_session FROM logs WHERE charge_warning = 1 AND charge_session IS NOT NULL",
        null,
    ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    fun logObservation(
        observation: LogRecord,
        elapsed: Long,
        sampler: BatteryHistorySampler,
        loggingEnabled: Boolean,
        newStatus: Boolean = false,
    ): LogResult? {
        if (!loggingEnabled) return null
        var insertedPowerEvent = false
        val result = writeWithRetry("Logging battery observation") { _, database ->
            database.transaction {
                val previous = latestBatteryStatus()
                val age = sampler.statusAge(previous, observation, elapsed, newStatus)
                if (age == null) LogResult.Duplicate else {
                    val decoded = decodeStatus(observation.status)
                    val status = encodeStatus(decoded[0], decoded[1], age)
                    insertedPowerEvent = age == STATUS_NEW && historyEventCode(status, previous?.status) != null
                    insertRecord(observation, status, capturedBySampler = true)
                    val times = observation.affectedHistoryTimes()
                    recordHistoryChange(times.first, times.last)
                    LogResult.Inserted
                }
            }
        }
        if (result == LogResult.Inserted) {
            sampler.inserted(elapsed)
            historyChanged(explicit = insertedPowerEvent)
        }
        return result
    }

    fun logBoot(observedAt: Long = System.currentTimeMillis()): LogResult {
        val result = writeWithRetry("Logging boot completion") { _, writableDatabase ->
            val values = ContentValues().apply {
                put(KEY_STATUS_CODE, STATUS_BOOT_COMPLETED)
                putNull(KEY_CHARGE)
                put(KEY_TIME, observedAt)
                putNull(KEY_TEMPERATURE)
                putNull(KEY_VOLTAGE)
                putNull(KEY_CURRENT)
                putNull(KEY_REMAINING_CHARGE)
            }
            writableDatabase.transaction {
                insertOrThrow(LOG_TABLE_NAME, null, values)
                val time = values.getAsLong(KEY_TIME)
                recordHistoryChange(time, time)
            }
            LogResult.Inserted
        }
        if (result == LogResult.Inserted) historyChanged(explicit = true)
        return result
    }

    fun checkHealth(): LogResult =
        writeWithRetry("Checking log database health") { readableDatabase, writableDatabase ->
            readableDatabase.rawQuery("SELECT 1 FROM $LOG_TABLE_NAME LIMIT 1", null).use {
                it.moveToFirst()
            }

            writableDatabase.beginTransaction()
            try {
                writableDatabase.execSQL(
                    "CREATE TABLE IF NOT EXISTS diagnostics_write_probe (value INTEGER NOT NULL)",
                )
                writableDatabase.execSQL(
                    "INSERT INTO diagnostics_write_probe (value) VALUES (1)",
                )
            } finally {
                if (writableDatabase.inTransaction()) writableDatabase.endTransaction()
            }
            LogResult.Inserted
        }

    fun prune(maxHours: Int) {
        val currentTM = System.currentTimeMillis()
        val oldestLog = currentTM - (maxHours.toLong() * 60 * 60 * 1000)

        openDBs()

        try {
            val deleted = checkNotNull(wdb).transaction {
                val where = "$KEY_TIME < ?"
                val args = arrayOf(oldestLog.toString())
                val times = affectedTimes(where, args)
                delete(LOG_TABLE_NAME, where, args).also { deleted ->
                    if (deleted > 0) recordHistoryChange(
                        times?.first ?: Long.MIN_VALUE,
                        times?.last ?: Long.MAX_VALUE,
                    )
                }
            }
            if (deleted > 0) historyChanged()
        } catch (_: Exception) {
        }
    }

    fun hasLogsOlderThan(maxHours: Int): Boolean {
        val oldestAllowedLog = System.currentTimeMillis() - (maxHours.toLong() * 60 * 60 * 1000)
        openDBs()
        return try {
            rdb?.rawQuery(
                "SELECT 1 FROM $LOG_TABLE_NAME WHERE $KEY_TIME < ? LIMIT 1",
                arrayOf(oldestAllowedLog.toString()),
            )?.use { it.moveToFirst() } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private class SQLOpenHelper(context: Context?) :
        SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.setForeignKeyConstraintsEnabled(true)
        }

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            if (!db.isReadOnly) db.execSQL("CREATE INDEX IF NOT EXISTS logs_time_id ON logs(time, _id)")
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $LOG_TABLE_NAME ($KEY_ID INTEGER PRIMARY KEY,$KEY_STATUS_CODE INTEGER,$KEY_CHARGE INTEGER,$KEY_TIME INTEGER,$KEY_TEMPERATURE INTEGER,$KEY_VOLTAGE INTEGER,\"$KEY_CURRENT\" INTEGER,$KEY_REMAINING_CHARGE INTEGER);",
            )
            createHistoryChanges(db)
            addChargeAssessment(db)
            addCurrentSource(db)
            addCurrentOrigin(db)
            createPowerMonitorObservations(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 3) {
                db.execSQL("DROP TABLE IF EXISTS $LOG_TABLE_NAME")
                onCreate(db)
                return
            }
            if (oldVersion < 4) {
                db.execSQL("ALTER TABLE $LOG_TABLE_NAME ADD COLUMN $KEY_TEMPERATURE INTEGER;")
                db.execSQL("ALTER TABLE $LOG_TABLE_NAME ADD COLUMN $KEY_VOLTAGE INTEGER;")
            }
            if (oldVersion < 5) {
                db.execSQL("ALTER TABLE $LOG_TABLE_NAME ADD COLUMN \"$KEY_CURRENT\" INTEGER;")
            }
            if (oldVersion < 6) {
                db.execSQL("ALTER TABLE $LOG_TABLE_NAME ADD COLUMN $KEY_REMAINING_CHARGE INTEGER;")
            }
            if (oldVersion < 7) createHistoryChanges(db)
            if (oldVersion < 8) createPowerMonitorObservations(db)
            if (oldVersion < CHARGE_ASSESSMENT_VERSION) addChargeAssessment(db)
            if (oldVersion < CURRENT_SOURCE_VERSION) addCurrentSource(db)
            if (oldVersion < CURRENT_ORIGIN_VERSION) addCurrentOrigin(db)
        }

        private fun addCurrentSource(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE logs ADD COLUMN current_source TEXT")
            db.execSQL("ALTER TABLE logs ADD COLUMN current_multiplier INTEGER")
        }

        private fun addCurrentOrigin(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE logs ADD COLUMN current_multiplier_auto INTEGER")
        }

        private fun addChargeAssessment(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE logs ADD COLUMN charge_warning INTEGER")
            db.execSQL("ALTER TABLE logs ADD COLUMN charge_session TEXT")
            db.execSQL("CREATE INDEX logs_charge_session ON logs(charge_session)")
        }

        private fun createHistoryChanges(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $HISTORY_CHANGES_TABLE (revision INTEGER PRIMARY KEY, first_time INTEGER NOT NULL, last_time INTEGER NOT NULL)",
            )
        }

        private fun createPowerMonitorObservations(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE $POWER_MONITORS_TABLE (
                    log_id INTEGER NOT NULL REFERENCES logs(_id) ON DELETE CASCADE,
                    monitor_type INTEGER NOT NULL,
                    monitor_name TEXT NOT NULL,
                    discriminator TEXT CHECK (discriminator <> ''),
                    segment TEXT NOT NULL,
                    energy_uj INTEGER NOT NULL CHECK (energy_uj >= 0),
                    source_elapsed_ms INTEGER NOT NULL CHECK (source_elapsed_ms >= 0),
                    source_time_ms INTEGER NOT NULL,
                    interval_ms INTEGER,
                    interval_uj INTEGER,
                    captured_by_sampler INTEGER NOT NULL DEFAULT 0 CHECK (captured_by_sampler IN (0, 1)),
                    CHECK ((interval_ms IS NULL AND interval_uj IS NULL) OR
                        (interval_ms IS NOT NULL AND interval_uj IS NOT NULL AND interval_ms > 0 AND interval_uj >= 0))
                )""",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX monitor_observation_parent ON $POWER_MONITORS_TABLE (log_id, monitor_type, monitor_name, COALESCE(discriminator, ''))",
            )
            db.execSQL(
                "CREATE INDEX monitor_observation_series ON $POWER_MONITORS_TABLE (monitor_type, monitor_name, discriminator, source_time_ms, log_id)",
            )
            db.execSQL(
                "CREATE INDEX monitor_observation_baseline ON $POWER_MONITORS_TABLE (monitor_type, monitor_name, discriminator, log_id) WHERE captured_by_sampler = 1",
            )
            db.execSQL("CREATE INDEX monitor_observation_time ON $POWER_MONITORS_TABLE(source_time_ms)")
            db.execSQL("CREATE INDEX logs_boot_time_id ON logs(time, _id) WHERE status = $STATUS_BOOT_COMPLETED")
        }
    }
}
