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
package codes.swistak.batterymonitor.analysis

import codes.swistak.batterymonitor.R
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.time.Duration

internal data class UidPower(
    val totalMah: Double,
    val foregroundMah: Double? = null,
    val backgroundMah: Double? = null,
    val serviceMah: Double? = null,
) {
    fun since(before: UidPower?, missing: Double?): UidPower? {
        val total = totalMah.delta(before?.totalMah ?: missing)?.takeIf { it > 0 } ?: return null
        return UidPower(
            total,
            foregroundMah.delta(before?.foregroundMah ?: missing),
            backgroundMah.delta(before?.backgroundMah ?: missing),
            serviceMah.delta(before?.serviceMah ?: missing),
        )
    }
}

internal data class PowerReport(
    val startMillis: Long,
    val source: String,
    val totalMah: Double?,
    val uids: Map<Int, UidPower>,
    val components: Map<String, Double>,
    val omitsZeroRows: Boolean = false,
    val durationsMillis: Map<String, Long> = emptyMap(),
    val incompleteUids: Boolean = false,
    val incompleteComponents: Boolean = false,
) {
    val partial: Boolean get() = incompleteUids || incompleteComponents || totalMah == null

    // All values are cumulative since Android's last reset. Never attribute a whole
    // cycle to the first sample, or bridge different reporting windows.
    fun since(previous: PowerReport): PowerReport? {
        val reset = totalMah != null && previous.totalMah != null && totalMah < previous.totalMah
        if (reset || startMillis != previous.startMillis || source != previous.source) return null

        // A missing baseline can be zero only in a section that was read successfully.
        val missing = if (omitsZeroRows && previous.omitsZeroRows) 0.0 else null
        val apps = appDeltas(previous, missing.takeUnless { previous.incompleteUids })
        val device = componentDeltas(previous, missing.takeUnless { previous.incompleteComponents })
        // The device total can stay flat while Android attributes power to individual consumers.
        val total = totalMah.delta(previous.totalMah)?.takeUnless {
            it == 0.0 && (apps.isNotEmpty() || device.isNotEmpty())
        }
        return PowerReport(
            startMillis,
            source,
            total,
            apps,
            device,
            durationsMillis = durationDeltas(previous),
            incompleteUids = incompleteUids || previous.incompleteUids,
            incompleteComponents = incompleteComponents || previous.incompleteComponents,
        )
    }

    private fun durationDeltas(previous: PowerReport) = buildMap {
        // Missing duration fields do not imply zero, even when a report omits zero-energy rows.
        for ((key, time) in durationsMillis) {
            val before = previous.durationsMillis[key] ?: continue
            if (before in 0..time && components[key].delta(previous.components[key]) != null) {
                put(key, time - before)
            }
        }
    }

    private fun appDeltas(previous: PowerReport, missing: Double?) = buildMap {
        for ((uid, row) in uids) {
            val amount = row.since(previous.uids[uid], missing) ?: continue
            put(uid, amount)
        }
    }

    private fun componentDeltas(previous: PowerReport, missing: Double?) = buildMap {
        for ((name, value) in components) {
            val amount = value.delta(previous.components[name] ?: missing) ?: continue
            if (amount > 0) put(name, amount)
        }
    }
}

private fun Double?.delta(before: Double?): Double? =
    if (this == null || before == null || this < before) null else this - before

internal enum class EnergyIssue(val message: Int) {
    ACCESS(R.string.analysis_energy_access),
    UNAVAILABLE(R.string.analysis_energy_unavailable),
    INVALID_REPORT(R.string.analysis_energy_invalid),
    RESET(R.string.analysis_energy_reset),
    SOURCE_CHANGED(R.string.analysis_energy_changed),
}

internal data class EnergySample(val report: PowerReport?, val issue: EnergyIssue? = null)

internal fun energySample(output: AnalysisOutput?): EnergySample {
    val text = output?.text
    return when {
        output == null || text.isNullOrBlank() || "DUMP TIMEOUT" in text ->
            EnergySample(null, EnergyIssue.UNAVAILABLE)

        "Permission Denial" in text || "SecurityException" in text -> EnergySample(null, EnergyIssue.ACCESS)

        else -> parsePowerReport(output)?.let { EnergySample(it) } ?: EnergySample(null, EnergyIssue.INVALID_REPORT)
    }
}

private val clockFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd-HH-mm-ss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)
private val formattedUid = Regex("""u(\d+)(a|s|i|ai)(\d+)""")
private const val UIDS_PER_USER = 100_000
private const val FIRST_APPLICATION_UID = 10_000
private const val FIRST_APP_ZYGOTE_ISOLATED_UID = 90_000
private const val FIRST_ISOLATED_UID = 99_000

// UserHandle.formatUid uses a compact form even for a secondary profile.
private fun parseUid(label: String): Int? {
    val (user, kind, id) = formattedUid.matchEntire(label)?.destructured
        ?: return label.toIntOrNull()?.takeIf { it >= 0 }
    val base = when (kind) {
        "a" -> FIRST_APPLICATION_UID
        "ai" -> FIRST_APP_ZYGOTE_ISOLATED_UID
        "i" -> FIRST_ISOLATED_UID
        else -> 0
    }
    val offset = id.toIntOrNull()?.takeIf { it < UIDS_PER_USER - base }
    val profile = user.toIntOrNull()
    return if (offset == null || profile == null) null else {
        val uid = profile.toLong() * UIDS_PER_USER + base + offset
        uid.takeIf { it <= Int.MAX_VALUE }?.toInt()
    }
}

private fun String.charge() = trimStart().substringBefore(' ').removeSuffix(",")
    .toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }

private fun String.stateCharge(state: String) = substringAfter(" $state: ", "").charge()

internal const val POWER_HEADING = "Estimated power use (mAh):"

internal fun parsePowerReport(output: AnalysisOutput): PowerReport? {
    val lines = output.text.lineSequence().map(String::trim).toList()
    val start = parseStartTime(lines)
    if (start == null || lines.count { it == POWER_HEADING } != 1) return null

    // Android 12 can start the mobile ms/packet section without a blank separator.
    val rows = lines.drop(lines.indexOf(POWER_HEADING) + 1)
        .takeWhile { it.isNotEmpty() && (!it.endsWith(':') || it.isUid() || " duration:" in it) }
    val total = rows.singleOrNull { "Computed drain:" in it }?.substringAfter("Computed drain:")?.charge()
    val (uids, incompleteUids) = parseConsumers(rows)
    val global = "Global" in rows
    val (components, durations, incompleteComponents) = parseComponents(rows, global)
    return if (total == null && uids.isEmpty() && components.isEmpty()) null else PowerReport(
        start, output.source, total, uids, components, global, durations, incompleteUids, incompleteComponents,
    )
}

private fun parseStartTime(lines: List<String>): Long? {
    val start = lines.singleOrNull { it.startsWith("Start clock time:") } ?: return null
    return try {
        LocalDateTime.parse(start.substringAfter(':').trim(), clockFormat)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    } catch (_: DateTimeException) {
        null
    }
}

private fun String.isUid() = startsWith("UID ", ignoreCase = true)

private fun parseConsumers(rows: List<String>): Pair<Map<Int, UidPower>, Boolean> {
    val uids = mutableMapOf<Int, UidPower>()
    val seen = mutableSetOf<Int>()
    var incomplete = false
    for (line in rows) {
        if (!line.isUid()) continue
        val uid = parseUid(line.substringBefore(':').substringAfter(' '))
        val value = line.substringAfter(':', "").charge()
        // Different spellings can refer to the same UID. Neither value is safe in that case.
        if (uid == null || !seen.add(uid) || value == null) {
            incomplete = true
            if (uid != null) uids.remove(uid)
        } else {
            uids[uid] = UidPower(value, line.stateCharge("fg"), line.stateCharge("bg"), line.stateCharge("fgs"))
        }
    }
    return uids to incomplete
}

private fun parseComponents(
    rows: List<String>,
    global: Boolean,
): Triple<Map<String, Double>, Map<String, Long>, Boolean> {
    val components = mutableMapOf<String, Double>()
    val durations = mutableMapOf<String, Long>()
    val seen = mutableSetOf<String>()
    var incomplete = false
    // Subtotals repeat the global components. Older reports interleave apps and components.
    for (line in rows.asSequence().takeWhile { !it.startsWith('(') && !(global && it.isUid()) }) {
        val key = componentKey(line.substringBefore(':', ""), global) ?: continue
        val charge = line.substringAfter(':', "").charge()
        if (!seen.add(key) || charge == null) {
            incomplete = true
            components.remove(key)
            durations.remove(key)
        } else {
            components[key] = charge
            val duration = line.substringAfter(" duration:", "").trim().removePrefix("+")
                .takeIf { it.isNotEmpty() && elapsedTime.matches(it) }
                ?.let { Duration.parseOrNull(it) }?.takeIf { it.isFinite() }
            if (duration != null) durations[key] = duration.inWholeMilliseconds
        }
    }
    return Triple(components, durations, incomplete)
}

private val elapsedTime = Regex("""(?:\d+d\s*)?(?:\d+h\s*)?(?:\d+m\s*)?(?:\d+s\s*)?(?:\d+ms)?""")

private fun componentKey(name: String, global: Boolean): String? {
    if (name.isUid() || name.startsWith("user ", ignoreCase = true)) return null
    return when (val normalized = name.lowercase(Locale.ROOT)) {
        "", "capacity", "computed drain", "unaccounted", "over-counted", "overcounted", "reattributed", "???" -> null
        "cell", "cell standby" -> "mobile_radio"
        "phone calls" -> "phone"
        "ambient display" -> "ambient_display"
        else -> if (global) name else normalized // Keep device-supplied names.
    }
}
