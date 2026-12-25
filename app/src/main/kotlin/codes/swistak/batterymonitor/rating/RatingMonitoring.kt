/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.util.tryWrite
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

private const val CHECKPOINT_MILLIS = 60 * 60 * 1000L
private const val FILE_NAME = "rating_monitoring"
private val targetMillis = RatingThresholds.production.monitoringMillis

internal class RatingMonitoring private constructor(private val context: Context, private val persistence: Executor) {
    private var since: Long? = null

    @Volatile
    private var complete = false

    fun start(elapsed: Long = SystemClock.elapsedRealtime()) {
        if (since == null && !complete) since = elapsed
    }

    fun heartbeat(elapsed: Long) = checkpoint(elapsed, stopping = false)

    fun stop(elapsed: Long = SystemClock.elapsedRealtime()) = checkpoint(elapsed, stopping = true)

    private fun checkpoint(elapsed: Long, stopping: Boolean) {
        val start = since ?: return
        val delta = elapsed - start
        if (complete || (!stopping && delta in 0L until CHECKPOINT_MILLIS)) return
        since = if (stopping || elapsed < start) null else elapsed
        if (delta > 0L) persist(delta)
    }

    private fun persist(delta: Long) {
        // The service's serial persistence executor outlives individual service instances.
        try {
            persistence.execute {
                if (!complete) {
                    complete = runCatching { monitoringTotal(context, delta) >= targetMillis }.getOrDefault(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Losing this interval is safer than blocking the service or retrying a write.
        }
    }

    companion object {
        fun create(context: Context, persistence: Executor): RatingMonitoring? =
            if (isGooglePlayInstall(context)) RatingMonitoring(context, persistence) else null
    }
}

internal fun monitoredMillis(context: Context): Long = runCatching { monitoringTotal(context, 0L) }.getOrDefault(0L)

@Synchronized
private fun monitoringTotal(context: Context, delta: Long): Long {
    val directory = context.noBackupFilesDir
    val readOnly = delta == 0L
    RandomAccessFile(File(directory, "$FILE_NAME.lock"), if (readOnly) "r" else "rw").use { lock ->
        lock.channel.lock(0L, Long.MAX_VALUE, readOnly).use {
            val file = AtomicFile(File(directory, FILE_NAME))
            val previous = try {
                val input = if (readOnly) file.baseFile.inputStream() else file.openRead()
                DataInputStream(input).use { it.readLong() }.takeIf { it in 0L..targetMillis } ?: 0L
            } catch (_: FileNotFoundException) {
                0L
            } catch (_: EOFException) {
                0L
            }
            if (readOnly || previous == targetMillis) return previous
            val total = previous + minOf(delta, targetMillis - previous)
            file.tryWrite { DataOutputStream(it).writeLong(total) }
            return total
        }
    }
}
