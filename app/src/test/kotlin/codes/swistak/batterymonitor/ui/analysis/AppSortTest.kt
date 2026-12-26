package codes.swistak.batterymonitor.ui.analysis

import codes.swistak.batterymonitor.analysis.NamedUsage
import codes.swistak.batterymonitor.analysis.ScreenReport
import codes.swistak.batterymonitor.analysis.UidPower
import codes.swistak.batterymonitor.analysis.UsageRow
import codes.swistak.batterymonitor.logs.HistoryRangeState
import org.junit.Assert.assertEquals
import org.junit.Test

class AppSortTest {
    private fun app(name: String, time: Long? = null, energy: Double? = null, drain: Double? = null) =
        NamedUsage(UsageRow(null, 0, listOf(name), emptyList(), time, drain, energy?.let { UidPower(it) }), name)

    private fun report(vararg apps: NamedUsage) = AnalysisData(
        HistoryRangeState(0, 1_000), "custom", ScreenReport(), apps.toList(), null, emptyList(),
        recording = true, access = true, source = null, partial = false,
    )

    @Test
    fun eachMetricRanksRowsIndependentlyWithMissingValuesLast() {
        val reader = app("Reader", time = 120, drain = 0.1)
        val maps = app("Maps", time = 45, energy = 4.0, drain = 0.5)
        val sync = app("Sync", energy = 5.0)
        val data = report(sync, reader, maps)

        assertEquals(listOf(AppSort.TIME, AppSort.ENERGY, AppSort.DRAIN), data.appSorts)
        assertEquals(listOf(reader, maps, sync), data.sortedApps(AppSort.TIME))
        assertEquals(listOf(sync, maps, reader), data.sortedApps(AppSort.ENERGY))
        assertEquals(listOf(maps, reader, sync), data.sortedApps(AppSort.DRAIN))
    }

    @Test
    fun sortOptionsFollowAvailableMeasurements() {
        assertEquals(emptyList<AppSort>(), report().appSorts)
        assertEquals(listOf(AppSort.TIME), report(app("Reader", time = 120)).appSorts)
        assertEquals(listOf(AppSort.ENERGY), report(app("Sync", energy = 5.0)).appSorts)
        val withoutEnergy = report(app("Reader", time = 120), app("Maps", time = 45, drain = 0.5))
        assertEquals(listOf(AppSort.TIME, AppSort.DRAIN), withoutEnergy.appSorts)
    }

    @Test
    fun measuredZeroIsAvailableAndSortsAheadOfMissingData() {
        val missing = app("Missing")
        val measured = app("Measured", time = 0, energy = 0.0, drain = 0.0)
        val data = report(missing, measured)

        assertEquals(listOf(AppSort.TIME, AppSort.ENERGY, AppSort.DRAIN), data.appSorts)
        for (sort in data.appSorts) assertEquals(listOf(measured, missing), data.sortedApps(sort))
    }
}
