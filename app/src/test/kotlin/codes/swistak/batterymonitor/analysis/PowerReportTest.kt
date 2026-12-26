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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class PowerReportTest {
    private val sample = """
        Start clock time: 2026-12-20-18-29-16
        Estimated power use (mAh):
          Capacity: 1000, Computed drain: 0, actual drain: 0
          Global
          cpu: 0.00409 apps: 0.00402 duration: 2m 27s 226ms
          sensors: 0.419 apps: 0.419
          GPU: 0.000333 apps: 0
            (not on battery, screen on)
            cpu: 0.003 apps: 0.003
        UID u0a148: 0.419 bg: 0.0645 (21s 747ms) fgs: 0.353 (2m 4s 89ms) cached: 0.00148 (522ms)
            cpu=0.000520 cpu:bg=0.000134 cpu:fgs=0.000383
        UID 1000: 0.00102 bg: 0.00102
        UID u10a182: 0.0000890 fg: 0.0000890 (2m 26s 956ms) cached: 0 (22ms)
    """.trimIndent()

    private fun parse(text: String = sample) = parsePowerReport(AnalysisOutput(text, "Shizuku"))

    @Test
    fun missingDeniedAndIncompletePowerReportsAreDistinct() {
        fun read(text: String) = energySample(AnalysisOutput(text, "ADB"))
        assertEquals(EnergyIssue.UNAVAILABLE, energySample(null).issue)
        assertEquals(EnergyIssue.UNAVAILABLE, read("$sample\nDUMP TIMEOUT").issue)
        assertEquals(EnergyIssue.ACCESS, read("Permission Denial: can't dump batterystats").issue)
        assertEquals(EnergyIssue.ACCESS, read("java.lang.SecurityException").issue)
        assertEquals(EnergyIssue.INVALID_REPORT, read(sample.substringBefore("Computed drain:")).issue)
        assertTrue(requireNotNull(read(sample.replace("UID 1000", "UID ?")).report).partial)
        assertNull(read(sample).issue)
        assertEquals("ADB", read(sample).report?.source)
    }

    @Test
    fun modernReportSeparatesStatesProfilesAndGlobalComponents() {
        val report = requireNotNull(parse())
        val start = LocalDateTime.of(2026, 12, 20, 18, 29, 16).atZone(ZoneId.systemDefault())
        assertEquals(start.toInstant().toEpochMilli(), report.startMillis)
        assertEquals("Shizuku", report.source)
        assertTrue(report.omitsZeroRows)
        assertEquals(
            mapOf(
                10148 to UidPower(0.419, null, 0.0645, 0.353),
                1000 to UidPower(0.00102, null, 0.00102),
                1010182 to UidPower(0.000089, 0.000089),
            ),
            report.uids,
        )
        assertEquals(mapOf("cpu" to 0.00409, "sensors" to 0.419, "GPU" to 0.000333), report.components)
    }

    @Test
    fun newConsumersCountOnlyForReportsKnownToSuppressZeroRows() {
        val current = requireNotNull(parse())
        val empty = current.copy(uids = emptyMap(), components = emptyMap())
        val delta = requireNotNull(current.since(empty))
        assertEquals(current.uids, delta.uids)
        assertEquals(current.components, delta.components)
        // The emulator reports no overall drain on a charger despite per-UID estimates.
        assertNull(delta.totalMah)
        val uncertain = requireNotNull(current.since(empty.copy(omitsZeroRows = false)))
        assertTrue(uncertain.uids.isEmpty())
        assertTrue(uncertain.components.isEmpty())
    }

    @Test
    fun durationsComeOnlyFromGlobalComponentRows() {
        val text = sample
            .replace("apps: 0.419", "apps: 0.419 duration: 1d2h3m4s5ms")
            .replace("apps: 0.003", "apps: 0.003 duration: 2s")
            .replace("bg: 0.00102", "bg: 0.00102 duration: 5m")
        val report = requireNotNull(parse(text))
        assertEquals(mapOf("cpu" to 147_226L, "sensors" to 93_784_005L), report.durationsMillis)
        assertEquals(mapOf("cpu" to 0L), parse(sample.replace("2m 27s 226ms", "0ms"))?.durationsMillis)
    }

    @Test
    fun interleavedDurationsFollowComponentAliasesAndSkipUidAndAccountingRows() {
        val text = sample.substringBefore("Global") + """
            Cell standby: 1.1 duration: 3s 1ms
            Uid u0a20: 2.4 duration: 4s
            Over-counted: 2.2 duration: 8s
            Screen: 62.2 duration: 1h 30m
        """.trimIndent()
        assertEquals(mapOf("mobile_radio" to 3_001L, "screen" to 5_400_000L), parse(text)?.durationsMillis)
    }

    @Test
    fun malformedDurationsDoNotHideComponentsOrUidEstimates() {
        val expected = requireNotNull(parse()).copy(durationsMillis = emptyMap())
        for (invalid in listOf("", "NaN", "-2s", "2m 1m", "1s extra", "5", "?:", "9999999999999999999999d")) {
            assertEquals(invalid, expected, parse(sample.replace("2m 27s 226ms", invalid)))
        }
    }

    @Test
    fun componentDurationsRequireTwoKnownNonRegressingCountersInTheSameWindow() {
        val current = requireNotNull(parse())
        val before = current.copy(components = mapOf("cpu" to 0.001), durationsMillis = mapOf("cpu" to 147_000L))
        assertEquals(mapOf("cpu" to 226L), current.since(before)?.durationsMillis)
        val noBaseline = before.copy(durationsMillis = emptyMap())
        val noReading = current.copy(durationsMillis = emptyMap())
        assertTrue(requireNotNull(current.since(noBaseline)).durationsMillis.isEmpty())
        assertTrue(requireNotNull(noReading.since(before)).durationsMillis.isEmpty())
        val resetTime = current.copy(durationsMillis = mapOf("cpu" to 1L))
        val resetCharge = current.copy(components = mapOf("cpu" to 0.0001))
        assertTrue(requireNotNull(resetTime.since(before)).durationsMillis.isEmpty())
        assertTrue(requireNotNull(resetCharge.since(before)).durationsMillis.isEmpty())
        assertNull(current.since(before.copy(source = "root")))
        assertNull(current.since(before.copy(startMillis = 1)))
    }

    @Test
    fun olderFormatRetainsUnknownStateBreakdownsAndOmitsAccountingAdjustments() {
        val report = requireNotNull(
            parse(
                """
                    Start clock time: 2025-01-03-12-30-10
                    Estimated power use (mAh):
                      Capacity: 3800, Computed drain: 100.5, actual drain: 90-120
                      Screen: 62.2
                      Uid u0a20: 2.4 ( cpu=1.2 wifi=1.2 )
                      Cell standby: 1.1
                      Over-counted: 2.2
                      Unaccounted: 11
                """.trimIndent(),
            ),
        )
        assertFalse(report.omitsZeroRows)
        assertEquals(100.5, report.totalMah)
        assertEquals(mapOf(10020 to UidPower(2.4)), report.uids)
        assertEquals(mapOf("screen" to 62.2, "mobile_radio" to 1.1), report.components)
    }

    @Test
    fun mobileTimeCountersAfterAndroid12ReportAreNotEnergy() {
        val report = requireNotNull(
            parse(
                """
                    Start clock time: 2025-01-03-12-30-10
                    Estimated power use (mAh):
                      Capacity: 3800, Computed drain: 100.5, actual drain: 90-120
                      Global
                        screen: 99.3 [measured] apps: 1.2
                      UID u0a20: 1.2 ( cpu=1.2 )
                    Per-app mobile ms per packet:
                      Uid u0a20: 22.4 (10 packets over 224ms) 1x
                      Uid u0a21: 13.6 (10 packets over 136ms) 1x
                """.trimIndent(),
            ),
        )
        assertEquals(mapOf(10020 to UidPower(1.2)), report.uids)
        assertEquals(mapOf("screen" to 99.3), report.components)
    }

    @Test
    fun regressingIndividualCountersDoNotProduceNegativeEstimates() {
        val previous = PowerReport(
            20L,
            "ADB",
            70.0,
            mapOf(10013 to UidPower(7.0, 3.0, 2.0), 10021 to UidPower(3.0)),
            mapOf("screen" to 52.0, "cpu" to 2.0),
        )
        val current = previous.copy(
            totalMah = 80.0,
            uids = mapOf(10013 to UidPower(11.0, 5.0, 1.0, 1.0), 10021 to UidPower(2.0)),
            components = mapOf("screen" to 50.0, "cpu" to 3.0),
        )
        val delta = requireNotNull(current.since(previous))
        assertEquals(10.0, delta.totalMah)
        assertEquals(mapOf(10013 to UidPower(4.0, 2.0)), delta.uids)
        assertEquals(mapOf("cpu" to 1.0), delta.components)
        assertNull(previous.since(current))
        assertNull(current.since(previous.copy(startMillis = 19L)))
        assertNull(current.since(previous.copy(source = "root")))
    }

    @Test
    fun samsungNegativeUidDoesNotInvalidateOtherAppsOrSystemCounters() {
        val text = sample.replace("UID 1000:", "UID -253: 0.0406 bg: 0.0406\nUID 1000:")
        val report = requireNotNull(parse(text))
        assertEquals(requireNotNull(parse()).copy(incompleteUids = true), report)
        val next = requireNotNull(parse(text.replace("0.00409", "1.00409").replace("0.00102", "1.00102")))
        val delta = requireNotNull(next.since(report))
        assertTrue(delta.partial)
        assertNull(delta.totalMah)
        assertEquals(1.0, delta.components.getValue("cpu"), 0.0001)
        assertEquals(1.0, delta.uids.getValue(1000).totalMah, 0.0001)
    }

    @Test
    fun damagedAndAmbiguousUidsAreOmittedWithoutInventingAZeroBaseline() {
        val complete = requireNotNull(parse())
        val badRows = listOf(
            sample.replace("0.00102", "Infinity"),
            sample.replace("UID 1000:", "UID u9999999a100:"),
            sample.replace("UID 1000:", "UID 1000: -0.5\nUID 1000:"),
            "$sample\nUID u0s1000: 2\nUID 1000: 3",
        )
        for (text in badRows) {
            val report = requireNotNull(parse(text))
            assertEquals(complete.copy(uids = complete.uids - 1000, incompleteUids = true), report)
            assertNull(requireNotNull(complete.since(report)).uids[1000])
        }
    }

    @Test
    fun badComponentsDoNotInvalidateUidEstimatesOrGetCreditedWithTheEntireCycle() {
        val complete = requireNotNull(parse())
        for (text in listOf(
            sample.replace("cpu: 0.00409", "cpu: NaN"),
            sample.replace("cpu: 0.00409", "cpu: 0.5\ncpu: 0.00409"),
        )) {
            val report = requireNotNull(parse(text))
            assertTrue(report.incompleteComponents)
            assertEquals(complete.uids, report.uids)
            assertEquals(complete.components - "cpu", report.components)
            assertFalse("cpu" in report.durationsMillis)
            assertNull(requireNotNull(complete.since(report)).components["cpu"])
        }
    }

    @Test
    fun missingOrMalformedTotalsKeepTheBreakdowns() {
        val complete = requireNotNull(parse())
        for (replacement in listOf("", "Computed drain: NaN", "Computed drain: -1")) {
            val report = requireNotNull(parse(sample.replace("Computed drain: 0", replacement)))
            assertTrue(report.partial)
            assertEquals(complete.copy(totalMah = null), report)
        }
    }

    @Test
    fun invalidWindowsAndUnrecognizableReportsCannotBecomeNewBaselines() {
        assertNull(parse(sample.substringAfter('\n')))
        assertNull(parse(sample.replace("12-20", "12-45")))
        assertNull(parse(sample + "\n" + sample))
        assertNull(parse(sample.substringBefore("Capacity:") + "Global\nUID -253: 0.04"))
        assertNull(parse(sample.replace("Estimated power use", "Other")))
    }
}
