package codes.swistak.batterymonitor.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnalysisAppsTest {
    @Test
    fun sharedUidCountsOverlappingTimeAndEnergyOnce() {
        val foreground = listOf(AppInterval(0, 40, "a", 123), AppInterval(10, 50, "b", 123))
        val row = usageRows(foreground, mapOf(123 to UidPower(1.7))) { listOf("a", "b") }.single()
        assertEquals(50L, row.duration)
        assertEquals(listOf("a", "b"), row.packages)
        assertEquals(1.7, row.power!!.totalMah, 0.001)
    }

    @Test
    fun timeOnlyRowsDoNotImplyAllPackagesOnTheSameUidWereOpen() {
        val foreground = listOf(AppInterval(0, 40, "settings", 1000))
        val row = usageRows(foreground, emptyMap()) { listOf("settings", "phone", "backup") }.single()
        assertEquals(listOf("settings"), row.packages)
    }

    @Test
    fun unresolvedClonesAndBackgroundOnlyUidRemainDistinct() {
        val foreground = listOf(AppInterval(0, 10, "a", null, 0), AppInterval(0, 20, "a", null, 10))
        val rows = usageRows(foreground, mapOf(1000001 to UidPower(2.0))) { emptyList() }
        assertEquals(3, rows.map { it.key }.distinct().size)
        assertNull(rows.single { it.userId == 0 }.power)
        assertEquals(20L, rows.single { it.userId == 10 && it.uid == null }.duration)
        assertNull(rows.single { it.uid == 1000001 }.duration)
    }

    @Test
    fun deviceDrainExcludesChargingIdleAndAmbiguousIntervals() {
        val first = AppInterval(0, 100, "a", 1)
        val second = AppInterval(10, 20, "b", 2)
        val segments = listOf(
            ScreenSegment(0, 40, on = true, plugged = false, startLevel = 90, endLevel = 86),
            ScreenSegment(40, 60, on = false, plugged = false, startLevel = 86, endLevel = 85),
            ScreenSegment(60, 80, on = true, plugged = true, startLevel = 85, endLevel = 80),
            ScreenSegment(90, 100, on = true, plugged = false, startLevel = 80, endLevel = 79),
        )
        val drain = foregroundDrain(listOf(first, second), segments)
        assertEquals(4.0, drain.getValue(first), 0.001)
        assertNull(drain[second])
    }

    @Test
    fun flatBatteryOnlyCountsForAppsWithUnambiguousScreenTimeOnBattery() {
        val intervals = listOf(
            AppInterval(0, 20, "measured", 1),
            AppInterval(10, 20, "concurrent", 2),
            AppInterval(20, 30, "charging", 3),
            AppInterval(30, 40, "screenOff", 4),
            AppInterval(40, 50, "gap", 5),
        )
        val segments = listOf(
            ScreenSegment(0, 20, on = true, plugged = false, startLevel = 80, endLevel = 80),
            ScreenSegment(20, 30, on = true, plugged = true, startLevel = 80, endLevel = 80),
            ScreenSegment(30, 40, on = false, plugged = false, startLevel = 80, endLevel = 80),
        )
        val drain = foregroundDrain(intervals, segments)
        val rows = usageRows(intervals, emptyMap(), drain) { emptyList() }
        assertEquals(0.0, rows.single { it.uid == 1 }.deviceDrain)
        rows.filter { it.uid != 1 }.forEach { assertNull(it.deviceDrain) }
    }
}
