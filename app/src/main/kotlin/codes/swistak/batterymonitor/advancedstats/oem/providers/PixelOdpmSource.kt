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
package codes.swistak.batterymonitor.advancedstats.oem.providers

import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemClock
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

/** Source contract: Google gs kernel odpm-whi.c */
internal object PixelOdpmSource : OemDataSource {
    override val id = "pixel.tensor_odpm"
    override val schema = "tensor-odpm-1"
    private const val IIO = "/sys/bus/iio/devices"
    private val instanceName = Regex("""iio:device\d{1,4}""")
    private val odpmNames = setOf(
        "s2mpg10-odpm",
        "s2mpg11-odpm",
        "s2mpg12-odpm",
        "s2mpg13-odpm",
        "s2mpg14-odpm",
        "s2mpg15-odpm",
    )
    private val timestamp = Regex("""t=(\d+)""")
    private const val RAIL = """[A-Za-z0-9_.:/+-]{1,80}"""
    private val counter = Regex("""CH(\d{1,2})\(T=(\d+)\)\[($RAIL)]\s*,\s*(\d+)""")
    private val activeRail = Regex("""CH(\d{1,2})\[($RAIL)]:\s*([^\p{Cntrl}]{1,80})""")
    private val epoch = Regex("""CH(\d{1,2})\[($RAIL)]\s*,\s*(\d+)""")
    private val stoppedRail = Regex("""($RAIL)\(($RAIL)\)\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)""")
    private val samplingRate = Regex("""\d{1,8}\.\d{6}""")
    private val snapshotFields = listOf(
        "energy_value",
        "available_rails",
        "enabled_rails",
        "sampling_rate",
        "ext_sampling_rate",
        "measurement_start",
        "measurement_stop",
    )

    override fun matches(device: OemDevice) = true

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val names =
            access.entries(IIO).asSequence().filter(instanceName::matches).distinct().sorted()
                .take(64).map { "$IIO/$it/name" }.toList()
        if (names.isEmpty()) return emptyList()
        return access.files(names).filter { it.value?.trim() in odpmNames }.take(8)
            .flatMap { name ->
                val base = name.path.substringBeforeLast('/')
                val readings = access.files(snapshotFields.map { "$base/$it" }, multiline = true)
                    .map { reading ->
                        if (reading.availability == OemAvailability.SUCCESS && reading.path.endsWith(
                                "/energy_value",
                            )
                        ) {
                            classifyCounter(reading)
                        } else {
                            reading
                        }
                    }
                // Both getters switch the shared LPF meter mode and leave it changed.
                listOf(name) + readings + listOf("lpf_power", "lpf_current").map {
                    OemRaw("$base/$it", availability = OemAvailability.EXCLUDED)
                }
            }
    }

    private fun classifyCounter(reading: OemRaw): OemRaw {
        val text = reading.value.orEmpty()
        if (text.isBlank()) return reading.copy(availability = OemAvailability.NOT_READY)
        val sourceTimestamp = counterTimestamp(text)
        val availability = when {
            sourceTimestamp == null -> OemAvailability.MALFORMED

            sourceTimestamp == 0L -> OemAvailability.NOT_READY

            text.lineSequence().drop(1)
                .none { counter.matches(it.trim()) } -> OemAvailability.MALFORMED

            else -> OemAvailability.SUCCESS
        }
        return reading.copy(
            availability = availability,
            sourceTimestampMillis = sourceTimestamp,
            sourceClock = OemClock.BOOT,
        )
    }

    private fun counterTimestamp(value: String) =
        timestamp.matchEntire(value.lineSequence().first().trim())?.groupValues?.get(1)
            ?.toLongOrNull()

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> =
        raw.groupBy { it.path.substringBeforeLast('/') }.flatMap { (_, instance) ->
            val name = instance.firstOrNull { it.path.endsWith("/name") }?.value?.trim()
            if (name !in odpmNames) return@flatMap emptyList()
            val enabled =
                instance.firstOrNull { it.path.endsWith("/enabled_rails") }?.value.orEmpty()
                    .lineSequence().mapNotNull { activeRail.matchEntire(it.trim()) }
                    .map { "${it.groupValues[1]}:${it.groupValues[2]}" }.toSet()
            val starts = instance.firstOrNull {
                it.path.endsWith("/measurement_start") && it.availability == OemAvailability.SUCCESS
            }?.let { startTimes(it.path, it.value.orEmpty()) }.orEmpty()
            val startByChannel = starts.associate { it.channel to it.counterEpochMillis }
            instance.flatMap record@{ reading ->
                if (reading.availability != OemAvailability.SUCCESS) return@record emptyList()
                val value = reading.value?.trim() ?: return@record emptyList()
                when (val field = reading.path.substringAfterLast('/')) {
                    "energy_value" -> energy(reading.path, value, enabled, startByChannel)

                    "enabled_rails" -> enabledRails(reading.path, value)

                    "measurement_start" -> starts

                    "measurement_stop" -> stoppedEnergy(reading.path, value)

                    "sampling_rate", "ext_sampling_rate" -> if (samplingRate.matches(value)) {
                        listOf(
                            OemMeasurement(
                                field,
                                reading.path,
                                value,
                                OemUnit.HERTZ,
                                OemKind.METADATA,
                                OemScope.RAIL,
                            ),
                        )
                    } else emptyList()

                    else -> emptyList()
                }
            }
        }

    private fun energy(
        path: String,
        value: String,
        enabled: Set<String>,
        startByChannel: Map<String?, Long?>,
    ): List<OemMeasurement> {
        val time = counterTimestamp(value)?.takeIf { it > 0 } ?: return emptyList()
        val rows = value.lineSequence().drop(1).mapNotNull { counter.matchEntire(it.trim()) }
            .groupBy { it.groupValues[1] }
        return rows.values.mapNotNull { matching ->
            val (_, index, relativeTime, rail, total) = matching.singleOrNull()?.groupValues
                ?: return@mapNotNull null
            val duration =
                relativeTime.toLongOrNull()?.takeIf { it in 1..time } ?: return@mapNotNull null
            val energy = total.toULongOrNull() ?: return@mapNotNull null
            if (enabled.isNotEmpty() && "$index:$rail" !in enabled) return@mapNotNull null
            val channel = "CH$index $rail"
            val start = time - duration
            // energy_value and measurement_start are separate reads. A reset between them changes the epoch.
            if (startByChannel[channel]?.let { it != start } == true) return@mapNotNull null
            OemMeasurement(
                "rail_energy",
                path,
                energy.toString(),
                OemUnit.MICROJOULES,
                OemKind.COUNTER,
                OemScope.RAIL,
                channel = channel,
                sourceTimestampMillis = time,
                durationMillis = duration,
                counterEpochMillis = start,
                note = "Accumulated rail energy. The source timestamp is milliseconds since boot.",
                sourceClock = OemClock.BOOT,
            )
        }
    }

    private fun enabledRails(path: String, value: String) =
        value.lineSequence().mapNotNull { activeRail.matchEntire(it.trim()) }.map {
            val (_, index, rail, subsystem) = it.groupValues
            OemMeasurement(
                "rail_subsystem",
                path,
                subsystem.trim(),
                OemUnit.NONE,
                OemKind.METADATA,
                OemScope.RAIL,
                channel = "CH$index $rail",
            )
        }.distinctBy { it.channel }.toList()

    private fun startTimes(path: String, value: String) =
        value.lineSequence().mapNotNull { epoch.matchEntire(it.trim()) }.mapNotNull {
            val (_, index, rail, rawStart) = it.groupValues
            val start = rawStart.toLongOrNull() ?: return@mapNotNull null
            OemMeasurement(
                "rail_measurement_start",
                path,
                start.toString(),
                OemUnit.MILLISECONDS,
                OemKind.METADATA,
                OemScope.RAIL,
                channel = "CH$index $rail",
                counterEpochMillis = start,
                note = "Milliseconds since boot.",
                sourceClock = OemClock.BOOT,
            )
        }.distinctBy { it.channel }.toList()

    private fun stoppedEnergy(path: String, value: String) =
        value.lineSequence().mapNotNull { stoppedRail.matchEntire(it.trim()) }
            .mapNotNull { result ->
                val (_, regulator, rail, rawStart, rawStop) = result.groupValues
                val start = rawStart.toLongOrNull() ?: return@mapNotNull null
                val stop = rawStop.toLongOrNull()?.takeIf { it > start } ?: return@mapNotNull null
                val energy = result.groupValues[5].toULongOrNull() ?: return@mapNotNull null
                OemMeasurement(
                    "stopped_rail_energy",
                    path,
                    energy.toString(),
                    OemUnit.MICROJOULES,
                    OemKind.COUNTER,
                    OemScope.RAIL,
                    channel = "$regulator $rail",
                    sourceTimestampMillis = stop,
                    durationMillis = stop - start,
                    counterEpochMillis = start,
                    note = "Historical rail total for a closed measurement window.",
                    sourceClock = OemClock.BOOT,
                )
            }.distinctBy { it.channel }.toList()
}
