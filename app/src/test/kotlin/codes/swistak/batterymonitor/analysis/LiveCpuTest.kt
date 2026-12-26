/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCpuTest {
    private fun ticks(uptime: Int, user: Int, kernel: Int, start: Int = 500, idle: Int = 200) = """
        $uptime.00 55.47
        cpu  250 0 42 $idle 10 5 3 0 0 0
        cpu0 80 0 23 55 5 2 0 0 0 0
        123 (odd ) name) S 1 2 3 4 5 6 7 8 9 10 $user $kernel 13 14 15 16 17 18 $start 20
        ---
          PID  UID NAME
          123 10421 org.example.browser:render
    """.trimIndent()

    @Test
    fun processPercentIsPerCoreButTotalIncludesAllCoresAndIgnoresGuestDoubleCounts() {
        val first = parseCpuTicks(ticks(10, 100, 100))!!
        val second = parseCpuTicks(
            ticks(12, 340, 140, idle = 700).replace("250 0 42", "550 0 42").replace("3 0 0 0", "3 0 7 0"),
        )!!
        val sample = cpuDifference(first, second, 100)!!
        assertEquals(37.5, sample.devicePercent!!, 0.0001)
        assertEquals(2.0, sample.windowSeconds!!, 0.0001)
        assertEquals(
            CpuProcess(123, 10421, "org.example.browser:render", 140.0, 120.0, 20.0),
            sample.processes.single(),
        )
    }

    @Test
    fun missingNamesOrDeviceCountersLeaveAvailableProcessDataIntact() {
        fun partlyReadable(uptime: Int) = parseCpuTicks(
            ticks(uptime, uptime, 0).substringBefore("  PID").replace("cpu  ", "unreadable  "),
        )!!
        val sample = cpuDifference(partlyReadable(10), partlyReadable(11), 100)!!
        assertNull(sample.devicePercent)
        assertEquals(CpuProcess(123, null, "odd ) name", 1.0, 1.0, 0.0), sample.processes.single())
    }

    @Test
    fun refusesTruncatedSamplesReusedPidsAndRegressingCounters() {
        val baseline = parseCpuTicks(ticks(10, 5, 6))!!
        assertNull(parseCpuTicks(ticks(11, 9, 8).substringBefore("---")))
        assertNull(cpuDifference(baseline, baseline, 100))
        val reused = parseCpuTicks(ticks(12, 10, 11, start = 600))!!
        val regressed = parseCpuTicks(ticks(12, 4, 8))!!
        assertTrue(cpuDifference(baseline, reused, 100)!!.processes.isEmpty())
        assertTrue(cpuDifference(baseline, regressed, 100)!!.processes.isEmpty())
    }

    @Test
    fun androidSampleRetainsAgeAndIgnoresNestedThreadsAndExitedProcesses() {
        val text = """
            Load: 1.1 / 1.0 / 1.2
            CPU usage from 85500ms to 64500ms ago (2026-01-01 to 2026-01-01):
              120% 456/org.example.app:web: 75% user + 45% kernel / faults: 10 minor
                70% 457/Thread: 70% user + 0% kernel
             -1% 27/dead: 1% user + 0% kernel
             +0.3% 29/system process: 0.1% user + 0.2% kernel
            23% TOTAL: 15% user + 7% kernel + 1% iowait
        """.trimIndent()
        val sample = parseAndroidCpu(text)!!
        assertEquals(64L, sample.ageSeconds)
        assertEquals(21.0, sample.windowSeconds!!, 0.0001)
        assertEquals(23.0, sample.devicePercent!!, 0.0001)
        assertEquals(
            listOf(
                CpuProcess(456, null, "org.example.app:web", 120.0, 75.0, 45.0),
                CpuProcess(29, null, "system process", 0.3, 0.1, 0.2),
            ),
            sample.processes,
        )
        assertNull(parseAndroidCpu(text.substringBefore("23% TOTAL")))
        assertNull(parseAndroidCpu("Permission Denial"))
    }

    @Test
    fun groupsWorkersWithinAnAppAndProfileAndRanksByCombinedUsage() {
        val main = CpuProcess(1, 10345, "org.example.app", 5.0, 4.0, 1.0)
        val rows = groupCpuProcesses(
            listOf(
                main,
                main.copy(pid = 2, name = "org.example.app:renderer", percent = 7.0),
                main.copy(pid = 3, uid = 1010345, percent = 9.0),
                main.copy(pid = 4, uid = null),
                main.copy(pid = 5, uid = null),
            ),
        )
        assertEquals(4, rows.size)
        assertEquals(4, rows.map { it.key }.distinct().size)
        assertEquals(12.0, rows.first().percent, 0.0001)
        assertEquals(listOf(2, 1), rows.first().members.map { it.pid })
    }

    @Test
    fun usesThePackageOwningCustomAndTruncatedProcessesButPreservesTheRawDetails() {
        val main = CpuProcess(1, 10502, "codes.swistak.batterymonitor", 5.0, 4.0, 1.0)
        val workers = listOf(
            main,
            main.copy(pid = 2, name = "${main.name}.BIS"),
            main.copy(pid = 3, name = "batterymonitor"),
        )
        val pkg = "${main.name}.debug"
        val group = groupCpuProcesses(workers, mapOf(10502 to listOf(pkg))).single()
        assertEquals(pkg, group.packageName)
        assertEquals(15.0, group.percent, 0.0001)
        assertEquals(workers, group.members)
    }

    @Test
    fun sharedAndSystemUidsNeedAnExactMatchAndUnknownProfilesDoNotBorrowLocalLabels() {
        val worker = CpuProcess(1, 10345, "org.example.app:worker", 5.0, 4.0, 1.0)
        val processes = listOf(
            worker,
            worker.copy(pid = 2, name = "org.example.other:service"),
            worker.copy(pid = 3, name = "custom"),
            worker.copy(pid = 4, name = "system_server", uid = 1000),
            worker.copy(pid = 5, uid = null),
            worker.copy(pid = 6, uid = 1010345),
        )
        val packages = mapOf(10345 to listOf("org.example.app", "org.example.other"), 1000 to listOf("android"))
        val rows = groupCpuProcesses(processes, packages).associateBy { it.members.single().pid }
        assertEquals("org.example.app", rows.getValue(1).packageName)
        assertEquals("org.example.other", rows.getValue(2).packageName)
        for (pid in 3..6) assertNull(rows.getValue(pid).packageName)
    }
}
