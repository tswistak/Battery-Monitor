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

    You should have received a copy of the GNU General Public License
    along with this program. If not, see <https://www.gnu.org/licenses/>.
*/
package codes.swistak.batterymonitor.ui.diagnostics

import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawComponentMonitorProjectionTest {
    private val name = "Display/OLED #1"
    private val consumer = PowerMonitorChannel(PowerMonitorChannel.TYPE_CONSUMER, name)
    private val firstRail =
        PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, name, "session:1")
    private val secondRail = firstRail.copy(discriminator = "session:2")
    private val channels = listOf(secondRail, consumer, firstRail)

    @Test
    fun rawCounterAndTimestampRetainSentinelZeroAndExactIntegerWithDistinctSearchableKeys() {
        val batch = batch(
            PowerMonitorSample(firstRail, -1, 21),
            PowerMonitorSample(secondRail, 9_007_199_254_740_993L, 33),
            PowerMonitorSample(consumer, 0, 0),
        )
        val state = ComponentMonitorState(channels = channels, rawBatch = batch)
        val groups = rawComponentMonitorGroups(state)
        val rows = groups.single().rows.associateBy { it.rawKey }
        assertEquals(6, rows.size)
        assertEquals("-1", rows.getValue("PowerMonitor/rail[1]/$name/energy_uj").rawValue)
        assertEquals(
            "21",
            rows.getValue("PowerMonitor/rail[1]/$name/timestamp_elapsed_ms").rawValue,
        )
        assertEquals(
            "9007199254740993",
            rows.getValue("PowerMonitor/rail[2]/$name/energy_uj").rawValue,
        )
        assertEquals(
            "33",
            rows.getValue("PowerMonitor/rail[2]/$name/timestamp_elapsed_ms").rawValue,
        )
        assertEquals("0", rows.getValue("PowerMonitor/subsystem/$name/energy_uj").rawValue)
        assertEquals(
            "0",
            rows.getValue("PowerMonitor/subsystem/$name/timestamp_elapsed_ms").rawValue,
        )
        assertFalse(rows.values.any { it.checkFailed || it.retained })
        assertEquals(2, batch.samples.size)

        assertEquals(groups, rawComponentMonitorGroups(state.copy(channels = channels.reversed())))
        assertEquals(groups, filterRawGroups(groups, "powermonitor"))
        assertEquals(6, filterRawGroups(groups, "display/oled").single().rows.size)
        assertTrue(diagnosticReport(groups, Int::toString, includeRaw = false).isEmpty())
        assertTrue(
            diagnosticReport(
                groups,
                Int::toString,
                includeRaw = true,
            ).contains("timestamp_elapsed_ms: 21"),
        )

        val allUnavailable = batch(PowerMonitorSample(firstRail, -1, 21))
        assertTrue(allUnavailable.samples.isEmpty())
        val sentinel =
            rawComponentMonitorGroups(state.copy(rawBatch = allUnavailable)).single().rows.single {
                it.rawKey ==
                    "PowerMonitor/rail[1]/$name/energy_uj"
            }
        assertEquals("-1", sentinel.rawValue)
        assertFalse(sentinel.checkFailed || sentinel.retained)
    }

    @Test
    fun synchronizedAllZeroSnapshotIsOnlyAvailableAsRawData() {
        val timestamp = 79L
        val batch = batch(
            PowerMonitorSample(consumer, 0, timestamp),
            PowerMonitorSample(firstRail, 0, timestamp),
        )
        val state = ComponentMonitorState(channels = channels, rawBatch = batch)
        assertTrue(batch.samples.isEmpty())
        val rows = rawComponentMonitorGroups(state).single().rows
        assertEquals(listOf("0", "79", "0", "79"), rows.map { it.rawValue })

        val mixed = batch(
            PowerMonitorSample(consumer, 0, timestamp),
            PowerMonitorSample(firstRail, 27, timestamp),
        )
        assertEquals(listOf(0L, 27L), mixed.samples.map { it.energyMicroJoules })
    }

    @Test
    fun rawShowsOnlyReturnedValuesAndRetainsPreviouslySampledChannelsWithMatchingIdentity() {
        val previous =
            batch(PowerMonitorSample(firstRail, 54, 21), PowerMonitorSample(consumer, 52, 18))
        val newRail = firstRail.copy(discriminator = "new-session:1")
        val failed = ComponentMonitorState(
            channels = listOf(newRail, consumer),
            rawBatch = previous,
            rawReadFailed = true,
        )
        val rows = rawComponentMonitorGroups(failed).single().rows
        assertEquals(2, rows.size)
        val prior = rows.single { it.rawKey == "PowerMonitor/subsystem/$name/energy_uj" }
        assertEquals("52", prior.rawValue)
        assertTrue(prior.retained && prior.checkFailed)
        assertTrue(rawComponentMonitorGroups(failed.copy(channels = listOf(newRail))).isEmpty())
        assertTrue(rawComponentMonitorGroups(failed.copy(rawBatch = null)).isEmpty())
    }

    private fun batch(vararg samples: PowerMonitorSample): PowerMonitorBatch = PowerMonitorBatch.fromRaw(
        rawSamples = samples.toList(),
        collectedElapsedMillis = 100,
        collectedTimeMillis = 1000,
        channels = channels,
    )
}
