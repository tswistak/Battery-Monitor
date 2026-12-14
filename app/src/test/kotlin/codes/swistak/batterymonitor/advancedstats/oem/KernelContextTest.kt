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

import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelContextTest {
    private val now = BatteryMeasurementTime(1000L, 500L)

    @Test
    fun `kernel allowlists cap source IDs and remove arbitrary names before transport`() {
        val requested = mutableListOf<String>()
        val fake = object : OemReadAccess {
            override val device = OemDevice()
            override fun entries(path: String) = if (path.endsWith("suspend_stats")) {
                listOf("success", "failed_resume", "last_failed_dev", "secret")
            } else listOf("wakeup2", "wakeup0", "../wakeup", "wakeup1", "wakeup3", "wakeup4", "wakeup1", "wakeup1;ls")

            override fun files(paths: List<String>, multiline: Boolean): List<OemRaw> = paths.map {
                requested += it
                val value = when (it.substringAfterLast('/')) {
                    "name", "last_failed_dev" -> "private.identifier"
                    "event_count" -> "9223372036854775808"
                    else -> "0"
                }
                OemRaw(it, value, time = now)
            }
        }
        val raw = KernelContextSource.collect(fake)
        assertEquals(39, raw.size)
        assertFalse(requested.any { "secret" in it || ";" in it || ".." in it || "wakeup4" in it })
        assertFalse("private.identifier" in raw.toString())
        assertEquals(4, raw.count { it.availability == OemAvailability.MALFORMED })
        assertEquals(5, raw.count { it.availability == OemAvailability.EXCLUDED })
        assertTrue(raw.any { it.path.endsWith("success") && it.value == "0" })
        assertTrue(KernelContextSource.interpret(raw).isEmpty())
    }

    @Test
    fun `collection reserves a truncation marker within both budgets and stops on interruption`() {
        val source = object : OemDataSource {
            override val id = "test"
            var length = 1
            override fun matches(device: OemDevice) = true
            override fun collect(access: OemReadAccess) =
                List(400) { OemRaw("test/$it", "x".repeat(length), time = now) }
            override fun interpret(raw: List<OemRaw>) = emptyList<OemMeasurement>()
        }
        val access = OemReadTransport(null, OemDevice(), { now })
        val snapshot = AdvancedBatterySnapshot()
        for (size in listOf(1, 1500)) {
            source.length = size
            OemTelemetry.collect(snapshot, access, listOf(source))
            assertTrue(snapshot.oemReadings.size <= 360)
            assertTrue(snapshot.oemReadings.sumOf { it.raw.path.length + it.raw.value.orEmpty().length } <= 100000)
            assertEquals(OemAvailability.TRUNCATED, snapshot.oemReadings.last().latestAvailability)
        }
        try {
            Thread.currentThread().interrupt()
            OemTelemetry.collect(snapshot, access, listOf(source))
            assertEquals(OemAvailability.TRUNCATED, snapshot.oemReadings.single().latestAvailability)
        } finally {
            Thread.interrupted()
        }
    }
}
