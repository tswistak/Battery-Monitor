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

import android.content.Intent
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import java.util.concurrent.TimeUnit

private const val MAX_FILE_BYTES = 8192
private const val MAX_LINES = 256
private const val MAX_DIRECTORY_ENTRIES = 96
private const val RESULT_MARKER = "__BATTERY_MONITOR_OEM_FILE__"
private val kernelPath = Regex("/(?:sys|proc)(?:/[A-Za-z0-9_:,.@+-]+)+")
private val directoryEntry = Regex("[A-Za-z0-9_:,.@+-]+")
private val blockedGetters = setOf(
    "cisd_data_d_json",
    "batt_safety",
    "reset",
    "ti_alarm_status",
    "ti_fault_status",
    "swpm_sp_ddr_idx",
    "swpm_sp_xpu_idx",
    "swpm_sp_test",
    "swpm_sp_spm_sig",
)
private val unsafeMt6375 =
    setOf("battery_current_get", "average_current_get", "bat_vol_get", "ptim_battery_voltage_get")
private val sonyLifetimeFiles = setOf(
    "/mnt/vendor/persist/battery/battery_charge_full",
    "/mnt/vendor/persist/battery/battery_cycle_count",
)
private val platformChargerUevent =
    Regex("/sys/bus/platform/drivers/charger/[A-Za-z0-9_:,.@+-]+/uevent")
private val unsafePmic = Regex(
    "/sys/class/pmic/(?:" + "s2mps(?:19|22)_adc/(?:adc_en|adc_val_[0-7]|(?:power|current)_val_all)|" +
        "s2dos05-powermeter@[^/]+/adc_(?:en|mode|validity|val_(?:all|[0-7]))|" +
        "s2mps2[35]-regulator-powermeter@[^/]+/(?:adc_val_[0-7]|power_val_all)" +
        ")",
)

internal class OemReadTransport(
    private val executor: CommandExecutor?,
    override val device: OemDevice,
    private val now: () -> BatteryMeasurementTime,
    private val dump: Map<String, String> = emptyMap(),
    private val dumpTime: BatteryMeasurementTime? = null,
    intent: () -> Intent? = { null },
    private val allowed: () -> Boolean = { true },
    private val allowLogs: Boolean = false,
    private val readLenovoBattery: () -> List<OemRaw> = { emptyList() },
    private val probes: Set<DiagnosticProbe> = emptySet(),
    private val adbCapacity: (() -> String?)? = null,
    override val manualBatteryEntries: Set<String>? = null,
) : OemReadAccess {
    private val stopAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
    private val batteryIntent by lazy(intent)

    override val bmsDriver: OemRaw? by lazy { super.bmsDriver }

    override val nowMillis: Long get() = now().wallMillis
    internal val active: Boolean
        get() = !Thread.currentThread().isInterrupted && allowed() && executor?.isValid != false &&
            System.nanoTime() < stopAt

    override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> =
        readBatches(paths, if (multiline) MAX_FILE_BYTES else 1024, binary = false)

    override fun binary(path: String): OemRaw = binaries(listOf(path)).single()

    override fun binaries(paths: List<String>): List<OemRaw> = readBatches(paths, 512, binary = true)

    private fun readBatches(paths: List<String>, maxBytes: Int, binary: Boolean): List<OemRaw> =
        paths.distinct().chunked(12).flatMap { batch ->
            val approved = batch.filter(::fileAllowed)
            val results = readFiles(approved, maxBytes, binary).associateBy { it.path }
            batch.map { path -> results[path] ?: rejected(path) }
        }

    private fun readFiles(paths: List<String>, maxBytes: Int, binary: Boolean): List<OemRaw> {
        if (paths.isEmpty()) return emptyList()
        val time = now()
        if (executor == null) return paths.map {
            OemRaw(
                it,
                availability = OemAvailability.UNSUPPORTED,
                time = time,
            )
        }
        if (!active) return paths.map { OemRaw(it, time = time) }
        val read = if (binary) {
            $$"od -An -v -tx1 -N $${maxBytes + 1} \"$node\""
        } else $$"head -c $${maxBytes + 1} \"$node\""
        val command = $$"""
            for node in $${paths.joinToString(" ") { "'$it'" }}; do
                printf '\n$$RESULT_MARKER%s\n' "$node"
                if [ -f "$node" ]; then
                    if [ ! -r "$node" ]; then printf 'INACCESSIBLE\n'; continue; fi
                    if value=$( $$read 2>/dev/null && printf '.' ); then
                        printf 'SUCCESS\n%s\n' "${value%.}"
                    else
                        printf 'FAILED\n'
                    fi
                elif [ -d "${node%/*}" ] && [ -r "${node%/*}" ] && [ -x "${node%/*}" ]; then
                    printf 'MISSING\n'
                else
                    printf 'FAILED\n'
                fi
            done
        """.trimIndent()
        val text = executor.runRaw(command)?.takeIf { active }
        val records = text?.split("\n$RESULT_MARKER").orEmpty().drop(1).mapNotNull { frame ->
            val path = frame.substringBefore('\n')
            val status = frame.substringAfter('\n', "").substringBefore('\n')
            val availability =
                OemAvailability.entries.firstOrNull { it.name == status } ?: return@mapNotNull null
            val data = frame.substringAfter('\n', "").substringAfter('\n', "").removeSuffix("\n")
            val value = if (binary) data.filterNot(Char::isWhitespace) else data
            val tooLong = if (binary) value.length > maxBytes * 2
            else value.toByteArray(Charsets.UTF_8).size > maxBytes
            val onlyLines = value.lineSequence().take(MAX_LINES + 1).toList()
            val truncated = tooLong || onlyLines.size > MAX_LINES
            OemRaw(
                path,
                if (availability != OemAvailability.SUCCESS) null
                else if (truncated) onlyLines.take(MAX_LINES).joinToString("\n")
                    .take(if (binary) maxBytes * 2 else maxBytes)
                else value,
                if (truncated) OemAvailability.TRUNCATED else availability,
                time = time,
            )
        }.associateBy { it.path }
        return paths.map { records[it] ?: OemRaw(it, time = time) }
    }

    override fun entries(path: String): List<String> {
        if (!validPath(path) || !active) return emptyList()
        return executor?.runRaw("ls -1 '$path' 2>/dev/null | head -n $MAX_DIRECTORY_ENTRIES")
            ?.takeIf { active }?.lineSequence()?.take(MAX_DIRECTORY_ENTRIES)
            ?.filter { directoryEntry.matches(it) && it != "." && it != ".." }?.distinct()?.toList()
            .orEmpty()
    }

    override fun log(tags: List<String>): OemRaw {
        val time = now()
        val tagLevels =
            mapOf("charge_time" to "D", "DeviceStatisticsService" to "V", "BatteryService" to "D")
        val source = "logcat / ${tags.distinct().joinToString(", ")}"
        if (!allowLogs || tags.isEmpty() || tags.any { it !in tagLevels }) {
            return OemRaw(source, availability = OemAvailability.UNSUPPORTED, time = time)
        }
        val filters = tags.distinct().joinToString(" ") { "'$it:${tagLevels.getValue(it)}'" }
        val earliest = ((time.wallMillis - 600_000L).coerceAtLeast(0L) / 1000)
        val output = if (active) executor?.runRaw(
            "logcat -b main -b system -t '$earliest.000' -v threadtime -v epoch $filters '*:S' 2>/dev/null",
        )?.takeIf { active } else null
        return OemRaw(source, output, time = time)
    }

    override fun probe(probe: DiagnosticProbe): List<OemRaw> {
        if (probe !in probes || !active) return emptyList()
        val time = now()
        val output = when {
            executor != null -> executor.runRaw(probe.command)
            probe == DiagnosticProbe.ANDROID -> adbCapacity?.invoke()
            else -> null
        }
        return if (active) probe.commandRows(output).map { it.copy(time = time) } else emptyList()
    }

    override fun batteryDump(keys: Set<String>): List<OemRaw> = keys.mapNotNull { key ->
        dump[key]?.let { boundedField("dumpsys battery / $key", it, dumpTime) }
    }

    override fun batteryExtras(keys: Set<String>): List<OemRaw> {
        if (!active) return emptyList()
        val time = now()
        val extras = batteryIntent ?: return emptyList()
        return keys.mapNotNull { key ->
            @Suppress("DEPRECATION")
            val value = runCatching { extras.extras?.get(key) }.getOrNull()
            when (value) {
                is Int, is Long, is Float, is Double, is Boolean, is String -> boundedField(
                    "ACTION_BATTERY_CHANGED / $key",
                    value.toString(),
                    time,
                )

                else -> null
            }
        }
    }

    private fun boundedField(path: String, value: String, time: BatteryMeasurementTime?) = OemRaw(
        path,
        value.take(1024),
        if (value.length > 1024) OemAvailability.TRUNCATED else OemAvailability.SUCCESS,
        time = time,
    )

    override fun lenovoBattery(): List<OemRaw> {
        if (!active) return emptyList()
        val time = now()
        return readLenovoBattery().takeIf { active }.orEmpty().map { reading ->
            reading.copy(time = reading.time ?: time)
        }
    }

    private fun rejected(path: String) = OemRaw(path, availability = OemAvailability.EXCLUDED, time = now())

    private fun fileAllowed(path: String): Boolean {
        if (path in sonyLifetimeFiles) return true
        if (!validPath(path) || path.substringAfterLast('/') in blockedGetters || unsafePmic.matches(
                path,
            )
        ) return false
        if (path.startsWith("/sys/class/power_supply/mtk-gauge/") &&
            path.substringAfterLast('/') in unsafeMt6375
        ) return false
        if (path.startsWith("/sys/class/powercap/epm/") && path.endsWith("/power_uw")) return false
        if (!path.endsWith("/uevent")) return true
        // Only metadata uevents of parent buses. A power_supply uevent invokes all its getters.
        return path == BMS_DRIVER || platformChargerUevent.matches(path)
    }

    private fun validPath(path: String) = path.length <= 384 && kernelPath.matches(path) && path.split('/')
        .none { it == "." || it == ".." }
}
