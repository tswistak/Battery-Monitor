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
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

/** NothingOSS MT6375 Tetris gauge properties and its direct PTIM/coulomb getters. */
internal object MediaTekMt6375Source : OemDataSource {
    override val id = "mediatek.mt6375_gauge"
    override val schema = "tetris-mt6375-1"

    private const val BASE = "/sys/class/power_supply/mtk-gauge"
    private val fields = listOf(
        "energy_full_design",
        "energy_full",
        "energy_now",
        "capacity_level",
        "current_now",
        "coulomb_get",
        "ptim_resist_get",
    )

    override fun matches(device: OemDevice) =
        device.isBrand("nothing", "cmf", "cmf by nothing") && device.matchesHardware("tetris")

    override fun collect(access: OemReadAccess): List<OemRaw> =
        access.files(fields.map { "$BASE/$it" }).map { reading ->
            val number = reading.value?.trim()?.toIntOrNull()
            when {
                reading.availability != OemAvailability.SUCCESS -> reading

                reading.path.endsWith("/capacity_level") -> reading

                // power_supply formatting may return enum text
                number == null -> reading.copy(availability = OemAvailability.MALFORMED)

                number == 0 && reading.path.endsWith("/ptim_resist_get") -> reading.copy(
                    availability = OemAvailability.NOT_READY,
                )

                else -> reading
            }
        }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.mapNotNull { reading ->
        if (reading.availability != OemAvailability.SUCCESS) return@mapNotNull null
        val number = reading.value?.trim()?.toIntOrNull()?.toLong() ?: return@mapNotNull null
        when (reading.path.substringAfterLast('/')) {
            // reg_to_current returns 0.1 mA; the PTIM property then reverses the fuel-gauge sign.
            "current_now" -> OemMeasurement(
                "ptim_current",
                reading.path,
                (number * 100).toString(),
                OemUnit.UA,
                note = "Positive values mean discharge",
            )

            // UNIT_CHARGE=85 for a 0.085 µAh LSB; coulomb_get divides the product by 1000, then 100.
            "coulomb_get" -> OemMeasurement(
                "mt6375_coulomb_accumulator",
                reading.path,
                (number * 100).toString(),
                OemUnit.UAh,
                OemKind.COUNTER,
                note = "A zero can also result from a failed gauge read",
            )

            else -> null
        }
    }
}

/** MT6878 SWPM's passive memory snapshot and model metadata. */
internal object MediaTekMt6878SwpmSource : OemDataSource {
    override val id = "mediatek.mt6878_swpm"
    override val schema = "tetris-swpm-1"

    private const val BANDWIDTH_PATH = "/proc/swpm/dram_bw"
    private const val MODEL_PATH = "/proc/swpm/core_static"
    private val bandwidth = Regex("""DRAM BW\((\d+)\) R/W=(\d+)/(\d+)""")
    private val model = Regex("""default:\s*(\d+), replaced\s+(\d+) \(valid:0~999\)""")

    override fun matches(device: OemDevice) = MediaTekMt6375Source.matches(device)

    override fun collect(access: OemReadAccess): List<OemRaw> =
        access.files(listOf(BANDWIDTH_PATH, MODEL_PATH), multiline = true).map { reading ->
            val text = reading.value ?: return@map reading
            if (reading.availability != OemAvailability.SUCCESS) return@map reading
            val availability = when (reading.path) {
                BANDWIDTH_PATH -> {
                    val lines =
                        text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
                    val entries = lines.map(bandwidth::matchEntire)
                    if (entries.isEmpty() || entries.any { it == null } || entries.mapNotNull {
                            it?.groupValues?.get(
                                1,
                            )
                        }
                            .distinct().size != entries.size
                    ) OemAvailability.MALFORMED else OemAvailability.SUCCESS
                }

                MODEL_PATH -> {
                    val values = modelValues(text)
                    when {
                        values == null -> OemAvailability.MALFORMED
                        values.first == 0 -> OemAvailability.NOT_READY
                        else -> OemAvailability.SUCCESS
                    }
                }

                else -> OemAvailability.UNSUPPORTED
            }
            reading.copy(availability = availability)
        }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> {
        val text =
            raw.firstOrNull { it.path == MODEL_PATH && it.availability == OemAvailability.SUCCESS }?.value
                ?: return emptyList()
        val (default, override) = modelValues(text) ?: return emptyList()
        if (default <= 0) return emptyList()
        return listOf(
            OemMeasurement(
                "swpm_core_model_current",
                MODEL_PATH,
                (override.takeIf { it > 0 } ?: default).toString(),
                OemUnit.MA,
                OemKind.MODEL,
                OemScope.COMPONENT,
                "core",
                "Static-current coefficient at the model's 750 mV reference",
            ),
        )
    }

    private fun modelValues(text: String): Pair<Int, Int>? {
        val fields = text.lineSequence().mapNotNull { model.matchEntire(it.trim()) }.singleOrNull()
            ?: return null
        val default = fields.groupValues[1].toIntOrNull() ?: return null
        val override = fields.groupValues[2].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
        return default to override
    }
}

/** MT6895 rubens v6895 debug module reports estimated average rail currents in µA. */
internal object MediaTekMt6895SwpmSource : OemDataSource {
    override val id = "mediatek.mt6895_swpm"
    override val schema = "rubens-six-rail-current-1"

    private const val CURRENT_PATH = "/proc/swpm/dump_power"
    private const val STATUS_PATH = "/proc/swpm/enable"
    private val statusPattern = Regex("""SWPM status = 0x([0-9a-fA-F]+)""")
    private val rails = listOf("VPROC3", "VPROC2", "VPROC1", "VGPU", "VCORE", "VDRAM")

    override fun matches(device: OemDevice) = device.isBrand("redmi", "xiaomi") && device.matchesHardware("rubens")

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val status = access.files(listOf(STATUS_PATH), multiline = true).singleOrNull() ?: OemRaw(
            STATUS_PATH,
        )
        val enabled =
            status.value?.lineSequence()?.mapNotNull { statusPattern.matchEntire(it.trim()) }
                ?.singleOrNull()?.groupValues?.get(1)?.toUIntOrNull(16)
        if (status.availability != OemAvailability.SUCCESS || enabled == null || enabled == 0u) {
            val outcome = when {
                status.availability != OemAvailability.SUCCESS -> status.availability
                enabled == null -> OemAvailability.MALFORMED
                else -> OemAvailability.NOT_READY
            }
            return listOf(
                status.copy(availability = outcome),
                OemRaw(CURRENT_PATH, availability = outcome),
            )
        }
        return listOf(status) + access.files(listOf(CURRENT_PATH)).map { reading ->
            if (reading.availability == OemAvailability.SUCCESS && currents(reading.value.orEmpty()) == null) {
                reading.copy(availability = OemAvailability.MALFORMED)
            } else reading
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> {
        val text =
            raw.firstOrNull { it.path == CURRENT_PATH && it.availability == OemAvailability.SUCCESS }?.value
                ?: return emptyList()
        return currents(text).orEmpty().mapIndexed { index, value ->
            OemMeasurement(
                "swpm_rail_average_current",
                CURRENT_PATH,
                value.toString(),
                OemUnit.UA,
                OemKind.ESTIMATE,
                OemScope.RAIL,
                rails[index],
            )
        }
    }

    private fun currents(raw: String): List<Long>? {
        val text = raw.trim()
        if (!text.endsWith(" uA")) return null
        val parts = text.removeSuffix(" uA").split(" = ")
        if (parts.size != 2 || parts[0].split('/') != rails) return null
        val channels = parts[1].split('/')
        if (channels.size != rails.size) return null
        return channels.map { it.toLongOrNull()?.takeIf { value -> value >= 0 } ?: return null }
    }
}
