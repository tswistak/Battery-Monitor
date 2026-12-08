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

/** Contracts from Pixel gs101, Lynx and Zuma data providers and the Pixel UFS kernel ABI. */
internal object PixelResidencySource : OemDataSource {
    override val id = "pixel.tensor_activity"
    override val schema = "tensor-activity-1"
    private const val PLATFORM = "/sys/devices/platform"
    private const val ACPM = "$PLATFORM/acpm_stats"
    private const val ZUMA_AOC = "$PLATFORM/17000000.aoc"
    private const val GS101_AOC = "$PLATFORM/19000000.aoc"
    private const val NFC_I2C = "$PLATFORM/10970000.hsi2c"
    private const val UFS = "/sys/bus/platform/devices/13200000.ufs/ufs_stats"
    private const val DISPLAY = "/sys/class/drm/card0/device/primary-panel/time_in_state"
    private const val BACKLIGHT = "/sys/class/backlight/panel0-backlight/state"
    private const val WIFI = "/sys/wifi/power_stats"
    private const val CPIF = "$PLATFORM/cpif/modem/power_stats"
    private const val PCIE_MODEM = "$PLATFORM/12100000.pcie/power_stats"
    private const val PCIE_WIFI = "$PLATFORM/13120000.pcie/power_stats"
    private val nfcBus = Regex("""i2c-\d{1,4}""")
    private val nfcPath = Regex("""$NFC_I2C/i2c-(\d{1,4})/\1-0008/power_stats""")

    @Suppress("RegExpUnnecessaryNonCapturingGroup")
    private val core = Regex("""(?:CORE\d{2}|CLUSTER\d{1,2})""")
    private val powerDomain = Regex("""pd-[a-zA-Z0-9_]{1,48}""")
    private val integerPair = Regex("""(\d{1,12})\s+(\d{1,20})""")
    private val displayStates = setOf(
        "Off",
        "LP: 1080x2400@30",
        "On: 1080x2400@60",
        "On: 1080x2400@90",
        "HBM: 1080x2400@60",
        "HBM: 1080x2400@90",
    )
    private val ufsFields = mapOf(
        "hibern8_total_us" to Field("residency", OemUnit.MICROSECONDS),
        "hibern8_exit_cnt" to Field("exit_count", OemUnit.COUNT),
        "last_hibern8_enter_time" to Field("last_entry", OemUnit.MICROSECONDS, OemKind.METADATA),
    )
    private val aocControls = listOf("a32", "ff1", "hf0", "hf1").flatMap { processor ->
        listOf("off", "retention", "wfi").map { "${processor}_$it" }
    } + listOf(
        "voltage_nominal",
        "voltage_super_underdrive",
        "voltage_ultra_underdrive",
        "voltage_underdrive",
        "monitor_mode",
    )
    private val zumaDevfreq = mapOf(
        "17000020" to "int", "17000030" to "intcam", "17000040" to "disp", "17000050" to "cam",
        "17000060" to "tnr", "17000070" to "mfc", "17000080" to "bw", "17000090" to "dsu",
        "170000a0" to "bci",
    )
    private val gpu = mapOf(
        "$PLATFORM/1f000000.mali/time_in_state" to "GPU",
        "$PLATFORM/28000000.mali/time_in_state" to "GPU",
    )
    private val devfreq = zumaDevfreq.map { (address, domain) ->
        val name = "$address.devfreq_$domain"
        "$PLATFORM/$name/devfreq/$name/time_in_state" to domain
    }.toMap() + gpu

    private data class Field(val metric: String, val unit: OemUnit, val kind: OemKind = OemKind.COUNTER)

    private val acpmFields = mapOf(
        "down_count" to Field("entry_count", OemUnit.COUNT),
        "success_count" to Field("entry_count", OemUnit.COUNT),
        "req_up_count" to Field("entry_count", OemUnit.COUNT),
        "on_count" to Field("entry_count", OemUnit.COUNT),
        "total_down_time_ns" to Field("residency", OemUnit.NANOSECONDS),
        "total_time_ns" to Field("residency", OemUnit.NANOSECONDS),
        "total_req_up_time_ns" to Field("residency", OemUnit.NANOSECONDS),
        "total_on_time_ns" to Field("residency", OemUnit.NANOSECONDS),
        "last_down_time_ns" to Field("last_entry", OemUnit.NANOSECONDS, OemKind.METADATA),
        "last_entry_time_ns" to Field("last_entry", OemUnit.NANOSECONDS, OemKind.METADATA),
        "last_req_up_time_ns" to Field("last_entry", OemUnit.NANOSECONDS, OemKind.METADATA),
        "last_on_time_ns" to Field("last_entry", OemUnit.NANOSECONDS, OemKind.METADATA),
    )
    private val microsecondFields = mapOf(
        "count" to Field("entry_count", OemUnit.COUNT),
        "duration_usec" to Field("residency", OemUnit.MICROSECONDS),
        "last_entry_timestamp_usec" to Field("last_entry", OemUnit.MICROSECONDS, OemKind.METADATA),
    )
    private val millisecondFields = mapOf(
        "Cumulative count" to Field("entry_count", OemUnit.COUNT),
        "Cumulative duration msec" to Field("residency", OemUnit.MILLISECONDS),
        "Last entry timestamp msec" to Field("last_entry", OemUnit.MILLISECONDS, OemKind.METADATA),
    )
    private val gs101 = setOf("gs101", "oriole", "raven", "bluejay")
    private val gs201 = setOf("gs201", "gs202", "panther", "cheetah", "lynx", "felix", "tangorpro")
    private val zuma = setOf("zuma", "shiba", "husky", "akita")

    private fun OemDevice.matchesAny(ids: Set<String>) = matchesHardware(*ids.toTypedArray())
    override fun matches(device: OemDevice) = device.hasPixelBattery() && device.matchesAny(gs101 + gs201 + zuma)

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val device = access.device
        val paths = buildList {
            addAll(
                listOf(
                    "$ACPM/core_stats",
                    "$ACPM/soc_stats",
                    "$ACPM/pd_stats",
                    "$ACPM/fvp_stats",
                ),
            )
            addAll(ufsFields.keys.map { "$UFS/$it" })
            if (device.matchesAny(zuma)) {
                addAll(listOf(WIFI, CPIF, PCIE_MODEM, PCIE_WIFI, "$ZUMA_AOC/restart_count"))
                addAll(aocControls.map { "$ZUMA_AOC/control/$it" })
                addAll(devfreq.keys - "$PLATFORM/28000000.mali/time_in_state")
            }
            if (device.matchesAny(gs101)) {
                addAll(
                    aocControls.filterNot { it == "monitor_mode" }
                        .map { "$GS101_AOC/control/$it" },
                )
            }
            if (device.matchesAny(gs201)) add("$PLATFORM/28000000.mali/time_in_state")
            if (device.matchesHardware("lynx")) {
                addAll(listOf(DISPLAY, BACKLIGHT))
                addAll(
                    access.entries(NFC_I2C).filter(nfcBus::matches).distinct().take(8).map { node ->
                        "$NFC_I2C/$node/${node.removePrefix("i2c-")}-0008/power_stats"
                    },
                )
            }
        }
        return access.files(paths, multiline = true)
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.flatMap { reading ->
        if (reading.availability != OemAvailability.SUCCESS) return@flatMap emptyList()
        val text = reading.value?.trim() ?: return@flatMap emptyList()
        when (val path = reading.path) {
            "$ACPM/core_stats" -> sections(path, text, acpmFields, ::coreName)

            "$ACPM/pd_stats" -> sections(path, text, acpmFields, ::domainName)

            "$ACPM/soc_stats" -> sections(path, text, acpmFields, ::socName)

            WIFI -> sections(path, text, microsecondFields, ::wifiName)

            CPIF -> sections(path, text, microsecondFields) { header, _ ->
                if (header == "SLEEP") "MODEM/SLEEP" else null
            }

            PCIE_MODEM, PCIE_WIFI -> sections(path, text, millisecondFields) { header, _ ->
                val entity = if (path == PCIE_MODEM) "MODEM PCIe" else "WIFI PCIe"
                if (header == "Link up" || header == "Link down") "$entity/$header" else null
            }

            BACKLIGHT -> if (text in displayStates) listOf(
                OemMeasurement(
                    "display_state",
                    path,
                    text,
                    OemUnit.NONE,
                    OemKind.STATE,
                    OemScope.COMPONENT,
                ),
            ) else emptyList()

            "$ZUMA_AOC/restart_count" -> listOfNotNull(
                readStat(
                    path,
                    text,
                    "AoC",
                    Field("restart_count", OemUnit.COUNT),
                ),
            )

            in devfreq -> devfreqStates(path, text, devfreq.getValue(path))

            else -> when {
                nfcPath.matches(path) -> sections(path, text, millisecondFields) { header, _ ->
                    if (header in setOf(
                            "Idle mode",
                            "Active mode",
                            "Active Reader/Writer mode",
                        )
                    ) "NFC/$header" else null
                }

                path.startsWith("$UFS/") -> ufsFields[path.substringAfterLast('/')]?.let {
                    listOfNotNull(
                        readStat(path, text, "UFS/HIBERN8", it),
                    )
                }.orEmpty()

                path.startsWith("$ZUMA_AOC/control/") -> aoc(path, text, 24576uL)

                path.startsWith("$GS101_AOC/control/") -> aoc(path, text, 4096uL)

                else -> emptyList()
            }
        }
    }

    private fun coreName(header: String, previous: String?) = when {
        core.matches(header) -> header
        header == "DOWN" -> previous
        else -> null
    }

    private fun domainName(header: String, previous: String?) = when {
        powerDomain.matches(header) -> header
        header == "ON" -> previous
        else -> null
    }

    private fun socName(header: String, previous: String?): String? = when (header) {
        "LPM", "MIF", "MIF_REQ", "SLC", "SLC_REQ" -> header

        "SICD", "SLEEP", "SLEEP_SLCMON", "SLEEP_HSI1ON", "STOP",
        "AOC", "GSA", "TPU", "AUR",
        -> previous?.substringBefore(
            '/',
        )?.let { "$it/$header" }

        else -> null
    }

    private fun wifiName(header: String, previous: String?): String? = when (header) {
        "WIFI", "WIFI-PCIE" -> header

        "AWAKE", "ASLEEP" -> if (previous?.substringBefore('/') == "WIFI") "WIFI/$header" else null

        "L0", "L1", "L1_1", "L1_2", "L2" -> if (previous?.substringBefore('/') ==
            "WIFI-PCIE"
        ) "WIFI-PCIE/$header" else null

        else -> null
    }

    private fun sections(
        path: String,
        text: String,
        fields: Map<String, Field>,
        channelFor: (String, String?) -> String?,
    ): List<OemMeasurement> {
        var channel: String? = null
        return buildList {
            for (row in text.lineSequence().map(String::trim).filter(String::isNotEmpty)) {
                val label = row.substringBefore(':')
                val field = fields[label]
                if (field == null) {
                    if (row.substringAfter(':', "").isBlank()) {
                        channel = channelFor(label, channel)
                    }
                    continue
                }
                channel?.let { name ->
                    readStat(
                        path,
                        row.substringAfter(':').trim(),
                        name,
                        field,
                    )?.let(::add)
                }
            }
        }.groupBy { it.channel to it.metric }.values.mapNotNull { it.singleOrNull() }
    }

    private fun readStat(path: String, raw: String, channel: String, field: Field): OemMeasurement? {
        val number = unsigned(raw) ?: return null
        return OemMeasurement(
            field.metric,
            path,
            number.toString(),
            field.unit,
            field.kind,
            OemScope.COMPONENT,
            channel = channel,
        )
    }

    private fun unsigned(raw: String): ULong? = if (raw.startsWith("0x", ignoreCase = true)) raw.drop(2)
        .toULongOrNull(16) else raw.toULongOrNull()

    private fun devfreqStates(path: String, text: String, component: String) =
        text.lineSequence().mapNotNull { integerPair.matchEntire(it.trim()) }.mapNotNull {
            val (_, frequency, duration) = it.groupValues
            val value = duration.toULongOrNull() ?: return@mapNotNull null
            OemMeasurement(
                "frequency_residency",
                path,
                value.toString(),
                OemUnit.MILLISECONDS,
                OemKind.COUNTER,
                OemScope.COMPONENT,
                channel = "$component/$frequency",
                note = "Frequency is the raw kernel state label.",
            )
        }.groupBy { it.channel }.values.mapNotNull { it.singleOrNull() }

    private fun aoc(path: String, text: String, ticksPerMillisecond: ULong): List<OemMeasurement> {
        val channel = "AoC/${path.substringAfterLast('/')}"
        if (path.substringAfterLast('/') !in aocControls) return emptyList()
        val fields = mapOf(
            "Counter" to Field("entry_count", OemUnit.COUNT),
            "Cumulative time" to Field("residency", OemUnit.MILLISECONDS),
            "Time last entered" to Field("last_entry", OemUnit.MILLISECONDS, OemKind.METADATA),
        )
        return text.lineSequence().mapNotNull { line ->
            val field = fields[line.substringBefore(':').trim()] ?: return@mapNotNull null
            val number = unsigned(line.substringAfter(':').trim()) ?: return@mapNotNull null
            val value =
                if (field.unit == OemUnit.MILLISECONDS) number / ticksPerMillisecond else number
            OemMeasurement(
                field.metric,
                path,
                value.toString(),
                field.unit,
                field.kind,
                OemScope.COMPONENT,
                channel = channel,
            )
        }.groupBy { it.metric }.values.mapNotNull { it.singleOrNull() }
    }
}
