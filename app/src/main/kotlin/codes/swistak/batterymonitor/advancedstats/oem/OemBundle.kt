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
package codes.swistak.batterymonitor.advancedstats.oem

import android.os.Bundle
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime

internal fun List<OemReading>.writeOemReadings(bundle: Bundle) {
    if (isEmpty()) return
    bundle.putParcelableArrayList(
        "oem_readings_v1",
        mapTo(ArrayList(size)) { reading ->
            Bundle().apply {
                putString("provider", reading.provider)
                putString("schema", reading.schema)
                putString("backend", reading.backend)
                reading.uid?.let { putInt("uid", it) }
                putBundle("attempt", reading.attempt?.toBundle())
                putBoolean("retained", reading.retained)
                putString("latest", reading.latestAvailability.name)
                putString("path", reading.raw.path)
                putString("raw", reading.raw.value)
                putString("availability", reading.raw.availability.name)
                putBundle("time", reading.raw.time?.toBundle())
                reading.raw.sourceTimestampMillis?.let { putLong("source_time", it) }
                putString("source_clock", reading.raw.sourceClock.name)
                putString("sensitivity", reading.raw.sensitivity.name)
                putParcelableArrayList("measurements", reading.measurements.mapTo(ArrayList()) { it.toBundle() })
            }
        },
    )
}

@Suppress("DEPRECATION")
internal fun Bundle.readOemReadings(): List<OemReading> =
    getParcelableArrayList<Bundle>("oem_readings_v1").orEmpty().mapNotNull { item ->
        val provider = item.getString("provider") ?: return@mapNotNull null
        val schema = item.getString("schema") ?: return@mapNotNull null
        val path = item.getString("path") ?: return@mapNotNull null
        val availability = item.enumValue("availability", OemAvailability.FAILED)
        val raw = OemRaw(
            path,
            item.getString("raw"),
            availability,
            BatteryMeasurementTime.fromBundle(item.getBundle("time")),
            item.longOrNull("source_time"),
            item.enumValue("sensitivity", OemSensitivity.IDENTIFIER),
            item.enumValue("source_clock", OemClock.WALL),
        )
        OemReading(
            provider,
            schema,
            raw,
            item.getParcelableArrayList<Bundle>("measurements").orEmpty()
                .mapNotNull(::measurementFromBundle),
            item.getString("backend"),
            item.getInt("uid").takeIf { item.containsKey("uid") },
            BatteryMeasurementTime.fromBundle(item.getBundle("attempt")),
            item.getBoolean("retained"),
            item.enumValue("latest", availability),
        )
    }

private fun OemMeasurement.toBundle() = Bundle().apply {
    putString("metric", metric)
    putString("path", path)
    putString("value", value)
    putString("unit", unit.name)
    putString("kind", kind.name)
    putString("scope", scope.name)
    putString("channel", channel)
    putString("note", note)
    putString("sensitivity", sensitivity.name)
    sourceTimestampMillis?.let { putLong("source_time", it) }
    putString("source_clock", sourceClock.name)
    durationMillis?.let { putLong("duration", it) }
    counterEpochMillis?.let { putLong("counter_epoch", it) }
    putString("battery_statistic", batteryStatistic?.name)
}

private fun measurementFromBundle(item: Bundle): OemMeasurement? {
    val metric = item.getString("metric") ?: return null
    val path = item.getString("path") ?: return null
    val value = item.getString("value") ?: return null
    return OemMeasurement(
        metric,
        path,
        value,
        item.enumValue("unit", OemUnit.UNKNOWN),
        item.enumValue("kind", OemKind.METADATA),
        item.enumValue("scope", OemScope.COMPONENT),
        item.getString("channel"),
        item.getString("note"),
        item.enumValue("sensitivity", OemSensitivity.IDENTIFIER),
        item.longOrNull("source_time"),
        item.longOrNull("duration"),
        item.longOrNull("counter_epoch"),
        OemBatteryStatistic.entries.firstOrNull { it.name == item.getString("battery_statistic") },
        item.enumValue("source_clock", OemClock.WALL),
    )
}

private fun Bundle.longOrNull(key: String) = getLong(key).takeIf { containsKey(key) }

private inline fun <reified T : Enum<T>> Bundle.enumValue(key: String, default: T): T =
    enumValues<T>().firstOrNull { it.name == getString(key) } ?: default
