package codes.swistak.batterymonitor.ui.analysis

import codes.swistak.batterymonitor.analysis.EnergyReport
import codes.swistak.batterymonitor.analysis.UidPower
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComponentSharesTest {
    private val energy = EnergyReport(
        "ADB", 0, 10_000, 10_000,
        partial = true,
        totalMah = 80.0,
        uids = mapOf(10012 to UidPower(40.0)),
        components = mapOf("screen" to 20.0, "cpu" to 12.0),
        unattributedMah = null,
    )

    @Test
    fun shareUsesAndroidTotalForCoveredIntervalsEvenWithIncompleteBreakdown() {
        assertEquals(mapOf("screen" to 25.0, "cpu" to 15.0), energy.componentShares())
        val rounded = energy.copy(totalMah = 0.3, components = mapOf("screen" to 0.1, "cpu" to 0.2))
        assertEquals(100.0, rounded.componentShares().values.sum(), 0.001)
    }

    @Test
    fun missingZeroOrInconsistentTotalsDoNotProducePercentages() {
        for (total in listOf(null, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, 24.0)) {
            assertTrue(energy.copy(totalMah = total).componentShares().isEmpty())
        }
    }
}
