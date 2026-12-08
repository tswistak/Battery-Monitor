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
import java.math.BigDecimal

internal object ComponentQtiEpmProvider : OemDataSource {
    override val id = "qualcomm.epm"
    private const val POWERCAP = "/sys/class/powercap/epm"
    private const val DRIVER = "/sys/bus/platform/drivers/qti-epm-hw"
    private const val THERMAL = "/sys/class/thermal"
    private const val DT_ZONES = "/sys/firmware/devicetree/base/thermal-zones"
    private val zone = Regex("epm:[0-9a-f]{1,4}")
    private val railName = Regex("[a-z][a-z0-9_]{0,47}")
    private val driverDevice = Regex("([A-Za-z0-9._:-]*[.:])?qcom,epm-device(@[0-9a-f]+)?")
    private val thermalZone = Regex("thermal_zone[0-9]{1,4}")
    private val thermalType = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,31}")
    private val dtCell = Regex("[0-9a-fA-F]{8}")

    override fun matches(device: OemDevice) = true

    override fun collect(access: OemReadAccess): List<OemRaw> = buildList {
        val zoneNames = access.entries(POWERCAP).filter(zone::matches).distinct().take(48)
        val rails = access.files(zoneNames.map { "$POWERCAP/$it/name" })
        addAll(rails)
        for ((path, value, availability) in rails) {
            if (availability != OemAvailability.SUCCESS || value?.trim()
                    ?.matches(railName) != true
            ) continue
            // This driver drops read failures, so powercap can format an invalid output.
            add(
                OemRaw(
                    path.substringBeforeLast('/') + "/power_uw",
                    availability = OemAvailability.EXCLUDED,
                ),
            )
        }

        val devices = access.entries(DRIVER).filter(driverDevice::matches).distinct().take(4)
        val handles = access.binaries(devices.map { "$DRIVER/$it/of_node/phandle" })
        val aliases = access.binaries(
            handles.filter { it.availability == OemAvailability.MISSING }
                .map { it.path.substringBeforeLast('/') + "/linux,phandle" },
        )
        val phandles = (handles + aliases).mapNotNull { handle ->
            if (handle.availability != OemAvailability.SUCCESS) return@mapNotNull null
            handle.value?.trim()?.takeIf(dtCell::matches)?.toUIntOrNull(16)?.takeUnless { it == 0u }
        }.toSet()
        if (phandles.isEmpty()) return@buildList

        val thermalZones = access.entries(THERMAL).filter(thermalZone::matches).distinct().take(128)
        val types = access.files(thermalZones.map { "$THERMAL/$it/type" }).mapNotNull { type ->
            if (type.availability != OemAvailability.SUCCESS) return@mapNotNull null
            val name = type.value?.trim()?.takeIf(thermalType::matches) ?: return@mapNotNull null
            type to "$DT_ZONES/$name/thermal-sensors"
        }
        val links = access.binaries(types.map { it.second }.distinct()).filter {
            it.availability == OemAvailability.SUCCESS && sensorIndex(it.value, phandles) != null
        }.associateBy { it.path }
        val matched = types.filter { it.second in links }.map { it.first }
        addAll(matched)
        addAll(links.values)
        addAll(
            access.files(matched.map { it.path.substringBeforeLast('/') + "/temp" })
                .map { sample ->
                    if (sample.availability == OemAvailability.SUCCESS && milliCelsius(sample.value) == null) {
                        sample.copy(availability = OemAvailability.MALFORMED)
                    } else {
                        sample
                    }
                },
        )
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.mapNotNull { item ->
        if (item.availability != OemAvailability.SUCCESS) return@mapNotNull null
        val parent = item.path.substringBeforeLast('/')
        when (item.path.substringAfterLast('/')) {
            "name" -> OemMeasurement(
                "rail_name",
                item.path,
                item.value?.trim()?.takeIf(railName::matches) ?: return@mapNotNull null,
                OemUnit.NONE,
                OemKind.METADATA,
                OemScope.RAIL,
            )

            "temp" -> {
                val value = milliCelsius(item.value) ?: return@mapNotNull null
                val type = raw.firstOrNull { it.path == "$parent/type" }?.value?.trim()
                OemMeasurement(
                    "pmic_die_temperature",
                    item.path,
                    BigDecimal.valueOf(value, 3).stripTrailingZeros().toPlainString(),
                    OemUnit.CELSIUS,
                    scope = OemScope.COMPONENT,
                    channel = type,
                    note = "The driver can return its cached temperature during a busy read.",
                )
            }

            else -> null
        }
    }

    private fun sensorIndex(value: String?, phandles: Set<UInt>): Int? {
        val cells = value?.trim()?.takeIf { it.length == 16 } ?: return null
        val phandle = cells.substring(0, 8).toUIntOrNull(16) ?: return null
        return cells.substring(8).toIntOrNull(16)?.takeIf { phandle in phandles && it in 0..254 }
    }

    private fun milliCelsius(value: String?): Long? = value?.trim()?.toLongOrNull()?.takeIf { it in -50_000L..205_000L }
}

internal object ComponentPac1934Provider : OemDataSource {
    override val id = "microchip.pac1934"
    private const val IIO = "/sys/bus/iio/devices"
    private val instance = Regex("iio:device[0-9]{1,4}")
    private val rail = Regex("[A-Za-z0-9][A-Za-z0-9_. -]{0,63}")

    override fun matches(device: OemDevice) = true

    override fun collect(access: OemReadAccess): List<OemRaw> = buildList {
        val devices = access.entries(IIO).filter(instance::matches).distinct().take(64)
        val matches = access.files(devices.map { "$IIO/$it/name" })
            .filter { it.availability == OemAvailability.SUCCESS && it.value?.trim() == "microchip,pac1934" }
            .take(4)
        addAll(matches)
        addAll(access.files(matches.map { it.path.substringBeforeLast('/') + "/sampling_rate" }))
        addAll(
            access.files(
                matches.flatMap {
                    val base = it.path.substringBeforeLast('/')
                    listOf("$base/enabled_rails", "$base/energy_value")
                },
                multiline = true,
            ).map { sample ->
                if (sample.path.endsWith("/energy_value") && sample.availability == OemAvailability.SUCCESS) {
                    val parsed = energy(sample.value)
                    if (parsed == null) sample.copy(availability = OemAvailability.MALFORMED)
                    else sample.copy(sourceTimestampMillis = parsed.first, sourceClock = OemClock.BOOT)
                } else {
                    sample
                }
            },
        )
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.flatMap { item ->
        if (item.availability != OemAvailability.SUCCESS) return@flatMap emptyList()
        when (item.path.substringAfterLast('/')) {
            "sampling_rate" -> {
                val samples =
                    item.value?.trim()?.toIntOrNull()?.takeIf { it in setOf(8, 64, 256, 1024) }
                        ?: return@flatMap emptyList()
                listOf(
                    OemMeasurement(
                        "sample_rate",
                        item.path,
                        samples.toString(),
                        OemUnit.HERTZ,
                        OemKind.METADATA,
                        OemScope.COMPONENT,
                    ),
                )
            }

            "enabled_rails" -> enabledRails(item)

            "energy_value" -> {
                val (timestamp, channels) = energy(item.value) ?: return@flatMap emptyList()
                channels.map { (name, microjoules) ->
                    OemMeasurement(
                        "rail_energy",
                        item.path,
                        microjoules,
                        OemUnit.MICROJOULES,
                        OemKind.COUNTER,
                        OemScope.RAIL,
                        name,
                        sourceTimestampMillis = timestamp,
                        sourceClock = OemClock.BOOT,
                    )
                }
            }

            else -> emptyList()
        }
    }

    private fun enabledRails(item: OemRaw): List<OemMeasurement> =
        item.value.orEmpty().lineSequence().mapNotNull { line ->
            val parts = line.split(':')
            if (parts.size != 2) return@mapNotNull null
            val channel = parts[0].trim().takeIf(rail::matches) ?: return@mapNotNull null
            val subsystem = parts[1].trim().takeIf(rail::matches) ?: return@mapNotNull null
            OemMeasurement(
                "rail_subsystem",
                item.path,
                subsystem,
                OemUnit.NONE,
                OemKind.METADATA,
                OemScope.RAIL,
                channel,
            )
        }.take(4).toList().groupBy { it.channel }.values.mapNotNull { it.singleOrNull() }

    private fun energy(value: String?): Pair<Long, List<Pair<String, String>>>? {
        val lines = value?.trim()?.lines() ?: return null
        val timestamp =
            lines.firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        if (lines.size !in 2..5) return null
        val parsed = lines.drop(1).mapNotNull { line ->
            val parts = line.split(',')
            if (parts.size != 2) return@mapNotNull null
            val name = parts[0].trim().takeIf(rail::matches) ?: return@mapNotNull null
            // The inspected getter prints unsigned, including on a bidirectional channel.
            val energy =
                parts[1].trim().toLongOrNull()?.takeIf { it >= 0L } ?: return@mapNotNull null
            name to energy.toString()
        }
        if (parsed.isEmpty() || parsed.map { it.first }.distinct().size != parsed.size) return null
        return timestamp to parsed
    }
}
