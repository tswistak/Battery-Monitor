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
package codes.swistak.batterymonitor.monitoring.power

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.runBlocking

internal class PowerMonitorProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Build.VERSION.SDK_INT < 35) return Bundle()
        val collector = PowerMonitorHost.get(requireNotNull(context))
        return runBlocking {
            when (method) {
                POWER_MONITOR_DISCOVER -> PowerMonitorReadResult(
                    collector.discover(retry = extras?.getBoolean("retry") == true),
                ).toBundle()

                POWER_MONITOR_READ -> collector.readWithStatus().toBundle()

                else -> throw IllegalArgumentException("Unknown power monitor operation")
            }
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor = throw UnsupportedOperationException()

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}

internal fun PowerMonitorReadResult.toBundle() = Bundle().apply {
    putBoolean("available", discovery.available)
    putString("status", discovery.status.name)
    putParcelableArrayList("channels", ArrayList(discovery.channels.map { it.toBundle() }))
    putBundle(
        "counts",
        Bundle().apply { discovery.typeCounts.forEach { (type, count) -> putInt(type.toString(), count) } },
    )
    discovery.detectionMillis?.let { putLong("detection", it) }
    discovery.lastDataElapsedMillis?.let { putLong("lastData", it) }
    if (batch != null) {
        putLong("elapsed", batch.collectedElapsedMillis)
        putLong("time", batch.collectedTimeMillis)
        putParcelableArrayList(
            "samples",
            ArrayList(
                batch.rawSamples.map { sample ->
                    sample.channel.toBundle().apply {
                        putLong("energy", sample.energyMicroJoules)
                        putLong("source", sample.sourceElapsedMillis)
                        putString("identity", sample.identity)
                    }
                },
            ),
        )
    }
}
