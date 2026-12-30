package codes.swistak.batterymonitor.monitoring.probe

import android.Manifest
import android.app.Application
import android.os.BatteryManager
import android.os.PowerManager
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProbeSystemTest {
    private val app = RuntimeEnvironment.getApplication()
    private val battery = shadowOf(app.getSystemService(BatteryManager::class.java))
    private val probe = ProbeSystem(app)

    private fun collect() = probe.collect(0)

    @Test
    fun keepsDirectSignedValuesAndZerosWhenScreenIsOff() {
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, -32_300)
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE, 0)
        battery.setLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER, 3_000_000_000L)
        battery.setLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER, 0)
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 0)
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
        battery.setIsCharging(false)
        battery.setChargeTimeRemaining(0)
        val power = shadowOf(app.getSystemService(PowerManager::class.java))
        power.setIsPowerSaveMode(true)
        power.setIsDeviceIdleMode(true)
        power.setIsInteractive(false)
        power.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)

        val fields = collect()
        assertEquals(-32_300L, fields["currentNowUa"])
        assertEquals(0L, fields["currentAverageUa"])
        assertEquals(3_000_000_000L, fields["chargeCounterUah"])
        assertEquals(0L, fields["energyCounterNwh"])
        assertEquals(0L, fields["capacityPct"])
        assertEquals(BatteryManager.BATTERY_STATUS_DISCHARGING.toLong(), fields["bmStatus"])
        assertEquals(false, fields["isCharging"])
        assertEquals(0L, fields["chargeTimeRemainingMs"])
        assertEquals(true, fields["isPowerSaveMode"])
        assertEquals(true, fields["isDeviceIdleMode"])
        assertEquals(false, fields["isInteractive"])
        assertEquals(0L, fields["thermalStatus"])
        assertNull(fields["selectedCurrentUa"])
        assertNull(fields["remainingUah"])
    }

    @Test
    fun unsupportedAndOutOfRangeValuesAreAbsent() {
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, Int.MIN_VALUE)
        battery.setLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER, -1)
        battery.setLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER, Long.MIN_VALUE)
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 101)
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS, 0)
        battery.setChargeTimeRemaining(-1)
        val fields = collect()
        assertNull(fields["currentNowUa"])
        assertNull(fields["currentAverageUa"])
        assertNull(fields["chargeCounterUah"])
        assertNull(fields["energyCounterNwh"])
        assertNull(fields["capacityPct"])
        assertNull(fields["bmStatus"])
        assertNull(fields["chargeTimeRemainingMs"])
        assertNull(fields["dischargeTimeRemainingMs"])
    }

    @Test
    @Config(sdk = [26])
    fun oreoDoesNotNarrowUnsupportedPropertiesToZeroOrCallNewerApis() {
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, 0)
        battery.setLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, Long.MIN_VALUE)
        battery.setLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER, 0)
        val fields = collect()
        assertNull(fields["currentNowUa"])
        assertEquals(0L, fields["chargeCounterUah"])
        assertNull(fields["chargeTimeRemainingMs"])
        assertNull(fields["dischargeTimeRemainingMs"])
        assertNull(fields["thermalStatus"])
        assertNull(fields["thermalHeadroom"])
    }

    @Test
    fun protectedPolicyRequiresBothOptInAndExistingPermission() {
        battery.setIntProperty(9, 2)
        battery.setIntProperty(10, 87)
        val previous = PrivilegedAccess.settings
        try {
            shadowOf(app).grantPermissions(Manifest.permission.BATTERY_STATS)
            PrivilegedAccess.setEnabled(PrivilegedAccessSettings())
            val disabled = collect()
            assertNull(disabled["chargingPolicy"])
            assertNull(disabled["stateOfHealthPct"])
            PrivilegedAccess.setEnabled(PrivilegedAccessSettings(adb = true))
            val enabled = collect()
            assertEquals(2L, enabled["chargingPolicy"])
            assertEquals(87L, enabled["stateOfHealthPct"])
            shadowOf(app).denyPermissions(Manifest.permission.BATTERY_STATS)
            assertNull(collect()["chargingPolicy"])
        } finally {
            PrivilegedAccess.setEnabled(previous)
        }
    }

    @Test
    fun headroomUsesTenSecondCooldownEvenAfterFailureAndNeverReplaysTheLastValue() {
        val sampler = ThermalHeadroomSampler()
        var calls = 0
        fun sample(ms: Long, value: Float) = sampler.sample(ms) {
            calls++
            value
        }

        assertEquals(0f, checkNotNull(sample(0, 0f)), 0f)
        assertNull(sample(9_999, 1f))
        assertNull(sample(10_000, Float.NaN))
        assertNull(sample(15_000, 1f))
        assertNull(sample(20_000, Float.POSITIVE_INFINITY))
        assertNull(sample(30_000, -1f))
        assertEquals(1.25f, checkNotNull(sample(40_000, 1.25f)), 0f)
        assertEquals(5, calls)
    }
}
