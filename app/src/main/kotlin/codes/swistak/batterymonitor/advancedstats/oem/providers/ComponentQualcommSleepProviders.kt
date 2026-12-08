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

internal object ComponentRpmhProvider : OemDataSource {
    override val id = "qualcomm.redbull_rpmh"
    private const val MASTER = "/sys/power/rpmh_stats/master_stats"
    private const val SYSTEM = "/sys/power/system_sleep/stats"
    private const val TICKS_PER_MILLISECOND = 19_200uL
    private val masters = setOf(
        "APSS", "MPSS", "ADSP", "ADSP_ISLAND", "CDSP", "SLPI", "SLPI_ISLAND", "GPU", "DISPLAY",
    )
    private val modes = setOf("aosd", "cxsd", "ddr")

    override fun matches(device: OemDevice): Boolean = device.matchesHardware("redbull", "redfin", "bramble", "barbet")

    override fun collect(access: OemReadAccess): List<OemRaw> =
        access.files(listOf(MASTER, SYSTEM), multiline = true).map { classifyRecord(it, ::parse) }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.flatMap(::parse)

    private fun parse(item: OemRaw): List<OemMeasurement> {
        if (item.availability != OemAvailability.SUCCESS) return emptyList()
        var channel: String? = null
        val result = mutableListOf<OemMeasurement>()
        for (line in item.value.orEmpty().lineSequence().map(String::trim)
            .filter(String::isNotEmpty)) {
            val label = line.substringBefore(':').trim()
            val value = line.substringAfter(':', "").trim()
            when (item.path) {
                MASTER -> {
                    if (':' !in line) {
                        channel = line.takeIf { it in masters }
                        continue
                    }
                    val target = channel ?: continue
                    val rawValue = if (value.startsWith("0x")) {
                        value.substring(2).toULongOrNull(16)
                    } else {
                        value.toULongOrNull()
                    } ?: continue
                    val metric = when (label) {
                        "Sleep Count" -> "sleep_count"
                        "Sleep Accumulated Duration" -> "sleep_duration"
                        "Sleep Last Entered At" -> "sleep_last_entered"
                        "Sleep Last Exited At" -> "sleep_last_exited"
                        else -> continue
                    }
                    result += if (metric == "sleep_count") {
                        sleepValue(item.path, target, metric, rawValue, OemUnit.COUNT)
                    } else {
                        sleepValue(
                            item.path,
                            target,
                            metric,
                            rawValue / TICKS_PER_MILLISECOND,
                            OemUnit.MILLISECONDS,
                            if (metric == "sleep_duration") OemKind.COUNTER else OemKind.METADATA,
                        )
                    }
                }

                SYSTEM -> {
                    if (label == "RPM Mode") {
                        channel = value.takeIf { it in modes }
                        continue
                    }
                    val target = channel ?: continue
                    val number = value.toULongOrNull() ?: continue
                    val (metric, unit) = when (label) {
                        "count" -> "sleep_count" to OemUnit.COUNT
                        "actual last sleep(msec)" -> "sleep_duration" to OemUnit.MILLISECONDS
                        "time in last mode(msec)" -> "last_sleep_duration" to OemUnit.MILLISECONDS
                        "time since last mode(sec)" -> "time_since_sleep" to OemUnit.SECONDS
                        else -> continue
                    }
                    val kind = if (metric in setOf(
                            "sleep_count",
                            "sleep_duration",
                        )
                    ) OemKind.COUNTER else OemKind.MEASUREMENT
                    result += sleepValue(item.path, target, metric, number, unit, kind)
                }
            }
        }
        return result.uniqueChannels()
    }
}

internal object ComponentQcomSleepProvider : OemDataSource {
    override val id = "qualcomm.sleep_debugfs"
    private const val SOC = "/sys/kernel/debug/qcom_sleep_stats"
    private const val CPUSS = "/sys/kernel/debug/qcom_cpuss_sleep_stats"
    private val socFiles = setOf(
        "aosd",
        "cxsd",
        "ddr",
        "vmin",
        "vlow",
        "modem",
        "wpss",
        "adsp",
        "adsp_island",
        "cdsp",
        "cdsp1",
        "gpdsp0",
        "gpdsp1",
        "slpi",
        "slpi_island",
        "gpu",
        "display",
        "apss",
        "ddr_stats",
    )
    private val core = Regex("pcpu[0-7]")
    private val coreCounters = setOf(
        "C1_count",
        "C2D_count",
        "C3_count",
        "C4_count",
        "C2_residency",
        "C3_residency",
        "C4_residency",
    )
    private val l3Counters =
        setOf("D1_count", "D2D_count", "D3_count", "D4_count", "D2_residency", "D4_residency")
    private val ddrLowPower =
        Regex("LPM (\\d+):\\s+Name:0x([0-9a-f]+)\\s+count:(\\d+)\\s+Duration \\(ticks\\):(\\d+)\\s+.*")
    private val ddrFrequency =
        Regex("Freq (\\d+)Mhz:\\s+CP IDX:(\\d+)\\s+Duration \\(ticks\\):(\\d+)\\s+.*")

    override fun matches(device: OemDevice) = true

    override fun collect(access: OemReadAccess): List<OemRaw> = buildList {
        val socFiles = access.entries(SOC).filter { it in socFiles }.distinct()
        addAll(access.files(socFiles.map { "$SOC/$it" }, multiline = true))
        val cpuEntries = access.entries(CPUSS).distinct()
        if ("stats" in cpuEntries) {
            addAll(access.files(listOf("$CPUSS/stats"), multiline = true))
        } else {
            val units = cpuEntries.filter { core.matches(it) || it == "L3" }
            addAll(
                access.files(
                    units.flatMap { unit ->
                        val allowed = if (unit == "L3") l3Counters else coreCounters
                        access.entries("$CPUSS/$unit").filter { it in allowed }.distinct()
                            .map { "$CPUSS/$unit/$it" }
                    },
                ),
            )
        }
    }.map { classifyRecord(it, ::parse) }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.flatMap(::parse)

    private fun parse(item: OemRaw): List<OemMeasurement> {
        if (item.availability != OemAvailability.SUCCESS) return emptyList()
        return when {
            item.path == "$SOC/ddr_stats" -> parseDdr(item)
            item.path.startsWith("$SOC/") -> parseSoc(item)
            item.path.startsWith("$CPUSS/") -> parseCpu(item)
            else -> emptyList()
        }.uniqueChannels()
    }

    private fun parseSoc(item: OemRaw): List<OemMeasurement> {
        val channel =
            item.path.substringAfterLast('/').takeIf { it in socFiles } ?: return emptyList()
        return item.value.orEmpty().lineSequence().mapNotNull { line ->
            val value =
                line.substringAfter('=', "").trim().toULongOrNull() ?: return@mapNotNull null
            when (line.substringBefore('=').trim().lowercase()) {
                "count" -> sleepValue(item.path, channel, "sleep_count", value, OemUnit.COUNT)

                "accumulated duration" -> hardwareTicks(item.path, channel, "sleep_duration", value)

                "last entered at" -> hardwareTicks(
                    item.path,
                    channel,
                    "sleep_last_entered",
                    value,
                    OemKind.METADATA,
                )

                "last exited at" -> hardwareTicks(
                    item.path,
                    channel,
                    "sleep_last_exited",
                    value,
                    OemKind.METADATA,
                )

                else -> null
            }
        }.toList()
    }

    private fun parseDdr(item: OemRaw): List<OemMeasurement> = buildList {
        for (line in item.value.orEmpty().lineSequence().map(String::trim)) {
            val lowPower = ddrLowPower.matchEntire(line)
            if (lowPower != null) {
                val (slot, name, count, duration) = lowPower.destructured
                val channel = "DDR LPM $slot (0x$name)"
                count.toULongOrNull()
                    ?.let { add(sleepValue(item.path, channel, "sleep_count", it, OemUnit.COUNT)) }
                duration.toULongOrNull()
                    ?.let { add(hardwareTicks(item.path, channel, "ddr_residency", it)) }
                continue
            }
            val frequency = ddrFrequency.matchEntire(line) ?: continue
            val (mhz, idx, duration) = frequency.destructured
            val value = duration.toULongOrNull() ?: continue
            add(hardwareTicks(item.path, "DDR $mhz MHz (CP $idx)", "ddr_residency", value))
        }
    }

    private fun parseCpu(item: OemRaw): List<OemMeasurement> {
        if (item.path != "$CPUSS/stats") {
            val cpu = item.path.substringBeforeLast('/').substringAfterLast('/')
            val metric = item.path.substringAfterLast('/')
            return listOfNotNull(cpuCounter(item.path, cpu, metric, item.value.orEmpty()))
        }
        return item.value.orEmpty().lineSequence().mapNotNull { line ->
            val label = line.substringBeforeLast(':').trim()
            val value = line.substringAfterLast(':', "")
            val cpu = if (':' in label) {
                label.substringBefore(':').trim().takeIf(core::matches) ?: return@mapNotNull null
            } else {
                "L3"
            }
            val metric = label.substringAfter(':', label).trim()
            cpuCounter(item.path, cpu, metric, value)
        }.toList()
    }

    private fun cpuCounter(path: String, cpu: String, metric: String, value: String): OemMeasurement? {
        val allowed = when {
            core.matches(cpu) -> coreCounters
            cpu == "L3" -> l3Counters
            else -> return null
        }
        if (metric !in allowed) return null
        val number = value.trim().toULongOrNull() ?: value.trim().toLongOrNull()
            ?.toULong() // The driver formats readq using signed long.
            ?: return null
        return if (metric.endsWith("_count")) sleepValue(path, cpu, metric, number, OemUnit.COUNT)
        else hardwareTicks(path, cpu, metric, number)
    }
}

private fun classifyRecord(item: OemRaw, parse: (OemRaw) -> List<OemMeasurement>): OemRaw {
    if (item.availability != OemAvailability.SUCCESS || parse(item).isNotEmpty()) return item
    val state =
        if (item.value.isNullOrBlank() ||
            item.value.trim() == "ddr_stats: Freq update failed."
        ) OemAvailability.NOT_READY else OemAvailability.MALFORMED
    return item.copy(availability = state)
}

private fun List<OemMeasurement>.uniqueChannels(): List<OemMeasurement> =
    groupBy { it.channel to it.metric }.values.mapNotNull { it.singleOrNull() }

private fun sleepValue(
    path: String,
    channel: String,
    metric: String,
    value: ULong,
    unit: OemUnit,
    kind: OemKind = OemKind.COUNTER,
    note: String? = null,
) = OemMeasurement(metric, path, value.toString(), unit, kind, OemScope.COMPONENT, channel, note)

private fun hardwareTicks(
    path: String,
    channel: String,
    metric: String,
    ticks: ULong,
    kind: OemKind = OemKind.COUNTER,
) = sleepValue(
    path,
    channel,
    metric,
    ticks,
    OemUnit.UNKNOWN,
    kind,
    "Hardware ticks with unspecified clock rate",
)
