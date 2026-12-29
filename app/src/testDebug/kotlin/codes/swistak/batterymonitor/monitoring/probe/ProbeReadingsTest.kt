package codes.swistak.batterymonitor.monitoring.probe

import codes.swistak.batterymonitor.monitoring.BatteryCurrentReading
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.monitoring.CurrentSample
import codes.swistak.batterymonitor.monitoring.charge.ChargePolicy
import codes.swistak.batterymonitor.monitoring.charge.ChargeSession
import codes.swistak.batterymonitor.monitoring.charge.ChargeTrend
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitEvidence
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitEvidenceKind
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitReading
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitState
import codes.swistak.batterymonitor.monitoring.charginglimit.ResolvedTarget
import codes.swistak.batterymonitor.monitoring.charginglimit.TargetSource
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorDiscovery
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorReadResult
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorSample
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProbeReadingsTest {
    @Test
    fun keepsDirectAndSelectedCurrentsSeparateAndNeverRevealsPaths() {
        val current =
            BatteryCurrentReading(-500, "/sys/class/power_supply/bms/current_now", BatteryMeasurementTime(1, 200))
        val average = BatteryCurrentReading(200, "root / private", BatteryMeasurementTime(2, 201))
        val fields = ProbeFields().apply {
            put("currentNowUa", -123)
            addCurrent(CurrentSample(current, average), -1000, 4000, 250, 150)
        }
        assertEquals(-123L, fields["currentNowUa"])
        assertEquals(500_000L, fields["selectedCurrentUa"])
        assertEquals(-200_000L, fields["selectedAverageUa"])
        assertEquals("sysfs", fields["currentSource"])
        assertEquals(1000.0, fields["currentScale"])
        assertEquals(true, fields["currentInverted"])
        assertEquals(50L, fields["selectedCurrentAgeMs"])
        assertEquals(2000L, fields["powerMw"])
        val restarted = ProbeFields()
        restarted.addCurrent(CurrentSample(current, average), -1000, 4000, 250, 220)
        assertNull(restarted["selectedCurrentUa"])
        assertNull(restarted["selectedAverageUa"])
    }

    @Test
    fun counterTrustRequiresEvidenceForThisSource() {
        val root = "root / BatteryManager / BATTERY_PROPERTY_CHARGE_COUNTER"
        val policy = ChargePolicy(source = root, consistent = true)
        val fields = ProbeFields().apply { addCounter(4_000_000_000, root, 123, policy) }
        assertEquals(4_000_000_000L, fields["remainingUah"])
        assertEquals("root", fields["counterSource"])
        assertEquals(123L, fields["counterAgeMs"])
        assertEquals(true, fields["counterReliable"])
        val unknown = ProbeFields().apply { addCounter(0, "Shizuku / private", null, policy) }
        assertEquals(0L, unknown["remainingUah"])
        assertEquals("shizuku", unknown["counterSource"])
        assertNull(unknown["counterReliable"])
        assertNull(unknown["counterScale"])
        val suspect = ChargeSession("id", root, false, ChargeTrend.SUSPECT, emptyList())
        val bad = ProbeFields().apply { addCounter(0, root, 0, ChargePolicy(source = root, evidence = suspect)) }
        assertEquals(false, bad["counterReliable"])
    }

    @Test
    fun distinguishesConfiguredEffectiveAndCustomTargetsFromReachedState() {
        val info = BatteryInfo().apply {
            resolvedChargingTarget = ResolvedTarget(85, TargetSource.DEVICE)
            plugged = 1
            status = BatteryInfo.STATUS_NOT_CHARGING
            health = BatteryInfo.HEALTH_GOOD
            percent = 85
        }
        val evidence = ChargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, emptySet())
        val limit = ChargingLimitReading(ChargingLimitState.Fixed(80, 85, evidence), 0, null, 2, 400)
        val fields = ProbeFields().apply { addPresentation(info, emptySet(), limit, 1500) }
        assertEquals(80L, fields["configuredLimitPct"])
        assertEquals(85L, fields["effectiveLimitPct"])
        assertEquals(85L, fields["targetPct"])
        assertEquals("device", fields["targetSource"])
        assertEquals(true, fields["limitReached"])
        assertEquals(1100L, fields["limitAgeMs"])
        assertEquals("fixed", fields["limitState"])
        info.resolvedChargingTarget = ResolvedTarget(70, TargetSource.CUSTOM)
        info.status = BatteryInfo.STATUS_CHARGING
        info.prediction.update(7000, 70)
        val custom = ProbeFields().apply { addPresentation(info, emptySet(), limit, 3200) }
        assertEquals(70L, custom["targetPct"])
        assertEquals("custom", custom["targetSource"])
        assertEquals(false, custom["limitReached"])
        assertEquals(3800L, custom["predictedChargeMs"])
        assertNull(custom["predictedDischargeMs"])
        val pending = ProbeFields().apply {
            addPresentation(info, setOf("status"), ChargingLimitReading(null, 0, 1, null), 2000)
        }
        assertEquals("pending", pending["limitState"])
        assertEquals(true, pending["limitPending"])
        assertNull(pending["targetPct"])
        assertNull(pending["targetSource"])
        assertNull(pending["predictedChargeMs"])
        assertNull(pending["limitReached"])
        assertNull(pending["chargingRestricted"])
        assertNull(pending["limitAgeMs"])
    }

    @Test
    fun reportsOnlyOneUnambiguousFreshEnergyCounter() {
        val channel = PowerMonitorChannel(0, "name")
        val counter = PowerMonitorSample(channel, 60, 200)
        fun collect(count: Int, elapsed: Long): ProbeFields {
            val channels = List(count) { channel }
            val discovery = PowerMonitorDiscovery(channels, true, PowerMonitorStatus.AVAILABLE)
            val batch = PowerMonitorBatch(listOf(counter), 201, 202, channels)
            return ProbeFields().apply { addMonitors(PowerMonitorReadResult(discovery, batch), elapsed) }
        }
        assertEquals(60L, collect(1, 300)["powerMonitorEnergyUws"])
        assertNull(collect(1, 20_000)["powerMonitorEnergyUws"])
        val partial = collect(2, 300)
        assertEquals(2L, partial["powerMonitorCount"])
        assertEquals(true, partial["powerMonitorsAvailable"])
        assertNull(partial["powerMonitorEnergyUws"])
    }
}
