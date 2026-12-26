/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.analysis

import android.os.Process

internal data class CpuProcess(
    val pid: Int,
    val uid: Int?,
    val name: String,
    val percent: Double,
    val user: Double?,
    val kernel: Double?,
)

internal data class CpuSample(
    val devicePercent: Double?,
    val processes: List<CpuProcess>,
    val windowSeconds: Double?,
    val ageSeconds: Long? = null,
)

internal data class ProcessTicks(val name: String, val uid: Int?, val start: Long, val user: Long, val kernel: Long)

internal data class CpuTicks(
    val uptime: Double,
    val total: Long?,
    val idle: Long?,
    val processes: Map<Int, ProcessTicks>,
)

private val spaces = Regex("\\s+")
private const val PS_COLUMNS = 3
private const val CPU_COUNTERS = 8
private const val IDLE = 3
private const val IO_WAIT = 4
private const val FULL_PERCENT = 100.0
private const val MILLIS_PER_SECOND = 1_000L

// Offsets in /proc/<pid>/stat after the command name. The first remaining field is state.
private const val USER_TICKS = 11
private const val KERNEL_TICKS = 12
private const val START_TIME = 19

internal fun parseCpuTicks(text: String): CpuTicks? {
    val parts = text.split("\n---\n", limit = 2)
    val uptime = text.substringBefore(' ').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    if (parts.size != 2 || uptime == null) return null
    val (stat, ps) = parts
    val processes = processTicks(stat, processNames(ps))
    // Guest ticks are included in user/nice. I/O wait is not busy CPU.
    val ticks = stat.lineSequence().firstOrNull { it.startsWith("cpu ") }
        ?.split(spaces)?.drop(1)?.take(CPU_COUNTERS)?.mapNotNull { it.toLongOrNull() }
        ?.takeIf { it.size == CPU_COUNTERS }
    val idle = ticks?.let { it[IDLE] + it[IO_WAIT] }
    return if (processes.isEmpty()) null else CpuTicks(uptime, ticks?.sum(), idle, processes)
}

private fun processNames(ps: String): Map<Int, Pair<Int, String>> = ps.lineSequence().mapNotNull { line ->
    val fields = line.trim().split(spaces, limit = PS_COLUMNS)
    if (fields.size != PS_COLUMNS) return@mapNotNull null
    val pid = fields[0].toIntOrNull() ?: return@mapNotNull null
    val uid = fields[1].toIntOrNull() ?: return@mapNotNull null
    pid to (uid to fields[2])
}.toMap()

private fun processTicks(stat: String, names: Map<Int, Pair<Int, String>>): Map<Int, ProcessTicks> =
    stat.lineSequence().mapNotNull { line ->
        val pid = line.substringBefore(" (").toIntOrNull() ?: return@mapNotNull null
        val end = line.lastIndexOf(") ")
        if (end < 0) return@mapNotNull null
        // comm can contain spaces and parentheses.
        val fields = line.substring(end + 2).split(' ', limit = START_TIME + 2)
        val start = fields.getOrNull(START_TIME)?.toLongOrNull() ?: return@mapNotNull null
        val user = fields[USER_TICKS].toLongOrNull() ?: return@mapNotNull null
        val kernel = fields[KERNEL_TICKS].toLongOrNull() ?: return@mapNotNull null
        val identity = names[pid]
        val name = identity?.second ?: line.substring(0, end).substringAfter(" (")
        if (name.isBlank()) null else pid to ProcessTicks(name, identity?.first, start, user, kernel)
    }.toMap()

private fun devicePercent(before: CpuTicks, after: CpuTicks): Double? {
    val total = if (after.total != null && before.total != null) after.total - before.total else null
    val idle = if (after.idle != null && before.idle != null) after.idle - before.idle else null
    if (total == null || idle == null) return null
    return if (total > 0 && idle in 0..total) (total - idle) * FULL_PERCENT / total else null
}

internal fun cpuDifference(before: CpuTicks, after: CpuTicks, ticksPerSecond: Long): CpuSample? {
    val elapsed = after.uptime - before.uptime
    if (elapsed <= 0 || ticksPerSecond <= 0) return null
    val percentPerTick = FULL_PERCENT / (ticksPerSecond * elapsed)
    val rows = after.processes.mapNotNull { (pid, current) ->
        val old = before.processes[pid] ?: return@mapNotNull null
        if (current.start != old.start || current.uid != old.uid || current.name != old.name) return@mapNotNull null
        val user = current.user - old.user
        val kernel = current.kernel - old.kernel
        if (user < 0 || kernel < 0 || user + kernel == 0L) return@mapNotNull null
        CpuProcess(
            pid,
            current.uid,
            current.name,
            (user + kernel) * percentPerTick,
            user * percentPerTick,
            kernel * percentPerTick,
        )
    }
    return CpuSample(devicePercent(before, after), rows, elapsed)
}

private val cpuWindow = Regex("""CPU usage from (\d+)ms to (\d+)ms ago""")
private val cpuTotal = Regex("""^\s*(\d+(?:\.\d+)?)% TOTAL:""", RegexOption.MULTILINE)
private val cpuRow = Regex("""^ {0,2}\+?(\d+(?:\.\d+)?)% (\d+)/(.+?):\s+(.*)""")
private val cpuSplit = Regex("""(\d+(?:\.\d+)?)% user \+ (\d+(?:\.\d+)?)% kernel""")

// Android's cpuinfo is a previously sampled window. Its age matters even if we just read it.
internal fun parseAndroidCpu(text: String): CpuSample? {
    val window = cpuWindow.find(text)?.groupValues
    val age = window?.get(2)?.toLongOrNull()
    val duration = window?.get(1)?.toLongOrNull()?.let {
        if (age != null && it > age) (it - age).toDouble() / MILLIS_PER_SECOND else null
    }
    val match = cpuTotal.find(text)
    val total = match?.groupValues?.get(1)?.toDoubleOrNull()
    if (match == null || total == null || total !in 0.0..FULL_PERCENT) return null
    val rows = text.substring(0, match.range.first).lineSequence().mapNotNull { line ->
        val (usage, id, name, details) = cpuRow.matchEntire(line)?.destructured ?: return@mapNotNull null
        val percent = usage.toDoubleOrNull()?.takeIf { it > 0 && it.isFinite() } ?: return@mapNotNull null
        val pid = id.toIntOrNull() ?: return@mapNotNull null
        val times = cpuSplit.find(details)?.groupValues
        CpuProcess(pid, null, name, percent, times?.get(1)?.toDoubleOrNull(), times?.get(2)?.toDoubleOrNull())
    }.toList()
    return CpuSample(total, rows, duration, age?.div(MILLIS_PER_SECOND))
}

internal data class CpuGroup(val key: String, val members: List<CpuProcess>, val packageName: String?) {
    val percent = members.sumOf { it.percent }
    val uid = members.first().uid
    val name = key.substringAfter('/')
}

private val applicationIds = Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID

internal fun groupCpuProcesses(
    processes: List<CpuProcess>,
    packages: Map<Int, List<String>> = emptyMap(),
): List<CpuGroup> = processes.groupBy {
    val uid = it.uid
    // A custom or truncated process name may differ from its package, even for the main process.
    val owner = if (uid != null && uid % PROFILE_UID_RANGE in applicationIds) {
        packages[uid]?.singleOrNull()
    } else null
    val name = owner ?: it.name.substringBefore(':')
    // cpuinfo has no UID. Keep different users and unknown processes separate.
    if (uid != null && '.' in name) "uid$uid/$name" else "pid${it.pid}/${it.name}"
}.map { (key, members) ->
    // For shared and system UIDs require an exact package match.
    val candidates = members.first().uid?.let(packages::get).orEmpty()
    CpuGroup(key, members.sortedByDescending { it.percent }, key.substringAfter('/').takeIf { it in candidates })
}.sortedByDescending { it.percent }
