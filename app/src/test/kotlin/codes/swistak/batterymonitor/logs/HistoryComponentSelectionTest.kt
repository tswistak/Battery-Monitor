/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.logs

import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.ui.history.FullscreenChartUiState
import codes.swistak.batterymonitor.ui.history.fullscreenChartRequest
import codes.swistak.batterymonitor.ui.history.fullscreenDisplayValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryComponentSelectionTest {
    private val rail = PowerMonitorChannel(
        PowerMonitorChannel.TYPE_MEASUREMENT,
        "CPU | big, \"0\" 🟦",
        "duplicate-1",
    )
    private val consumer = PowerMonitorChannel(PowerMonitorChannel.TYPE_CONSUMER, rail.name)
    private val averagePower = HistoryComponentSeries(rail, HistoryComponentQuantity.AVERAGE_POWER)
    private val cumulativeEnergy =
        HistoryComponentSeries(rail, HistoryComponentQuantity.CUMULATIVE_ENERGY)

    @Test
    fun `existing battery names and component identity survive fullscreen navigation`() {
        val range = HistoryRangeState(100, 1_000)
        assertEquals(
            HistoryMetric.CURRENT,
            fullscreenChartRequest("CURRENT", range.start, range.end)?.metric,
        )
        assertEquals(
            averagePower,
            fullscreenChartRequest(averagePower.savedName(), range.start, range.end)?.metric,
        )
        assertEquals(cumulativeEnergy, savedHistorySelection(cumulativeEnergy.savedName()))
        assertNotEquals(
            averagePower.savedName(),
            HistoryComponentSeries(consumer, averagePower.quantity).savedName(),
        )
        assertNull(savedHistorySelection("component|AVERAGE_POWER|1|%F|"))
    }

    @Test
    fun `component selection requires the chosen quantity and removes unavailable comparisons`() {
        val energyOnly = listOf(HistoryPowerMonitorChannel(rail, hasAveragePower = false))
        assertTrue(energyOnly.containsSeries(cumulativeEnergy))
        assertFalse(energyOnly.containsSeries(averagePower))

        val range = HistoryRangeState(100, 1_000)
        val state = FullscreenChartUiState(range, "custom", averagePower, cumulativeEnergy)
        val energyRange = state.withAvailableComponents(energyOnly)
        assertEquals(HistoryMetric.LEVEL, energyRange.metric)
        assertEquals(cumulativeEnergy, energyRange.comparison)
        assertNull(energyRange.withAvailableComponents(emptyList()).comparison)
        val swapped = state.withMetric(cumulativeEnergy)
        assertEquals(cumulativeEnergy, swapped.metric)
        assertEquals(averagePower, swapped.comparison)
        assertEquals(120.0, fullscreenDisplayValue(120.0, averagePower, false, -1), 0.0)
    }

    @Test
    fun `reducers place component readings at source time and preserve parent links and reset gaps`() {
        val rows = listOf(
            sample(1, 200, 210, 0, "a"),
            sample(2, 400, 410, 24_000, "a", interval = 200, delta = 24_000),
            sample(3, 400, 450, 24_000, "a"),
            sample(4, 600, 610, 3_600, "b"),
            sample(5, 800, 810, 3_600, "b", interval = 200, delta = 0),
            sample(6, 9_000, 9_010, 3_600, "b", interval = 8_200, delta = 0),
            sample(7, 9_200, 9_210, 3_600, "b", interval = 200, delta = 0, bootId = 99L),
        )
        val points = historyComponentPoints(
            averagePower,
            rows.asSequence(),
            1000,
        ).filter { it.value != null }.toList()
        assertEquals(listOf(120.0, 0.0, 0.0, 0.0), points.map { it.value })
        assertEquals(listOf(400L, 800L, 9_000L, 9_200L), points.map { it.sampleTime })
        assertEquals(
            listOf(
                HistoryKey(410, 2),
                HistoryKey(810, 5),
                HistoryKey(9_010, 6),
                HistoryKey(9_210, 7),
            ),
            points.map { it.key },
        )
        assertEquals(4, points.map { it.segment }.distinct().size)

        val range = HistoryRangeState(100, 10_000)
        val chart = detailedComponentChart(
            range,
            range,
            averagePower,
            300,
            points.asSequence(),
            emptySequence(),
        )
        assertEquals(points, chart.points)
        val energy = historyComponentPoints(cumulativeEnergy, rows.asSequence(), 1000).toList()
        assertEquals(0.001, checkNotNull(energy.first { it.key.id == 4L }.value), 0.0)
        assertFalse(energy.any { it.key.id == 3L })
    }

    private fun sample(
        id: Long,
        source: Long,
        parent: Long,
        energy: Long,
        segment: String,
        interval: Long? = null,
        delta: Long? = null,
        bootId: Long? = null,
    ) = HistoryPowerMonitorSample(
        HistoryKey(parent, id),
        PowerMonitorObservation(rail, segment, energy, source, source, interval, delta),
        bootId,
    )
}
