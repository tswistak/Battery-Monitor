package codes.swistak.batterymonitor.monitoring.probe

import android.app.Application
import android.content.Intent
import android.os.BatteryManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProbeBroadcastTest {
    private fun broadcast(fill: Intent.() -> Unit): ProbeFields = ProbeFields().apply {
        addBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED).apply(fill))
    }

    @Test
    fun keepsRawStatusWhileUnpluggedAndScalesLevelWithoutOverflow() {
        val fields = broadcast {
            putExtra(BatteryManager.EXTRA_LEVEL, 500_000_000)
            putExtra(BatteryManager.EXTRA_SCALE, 2_000_000_000)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
            putExtra(BatteryManager.EXTRA_PLUGGED, 0)
            putExtra(BatteryManager.EXTRA_TEMPERATURE, -27)
            putExtra(BatteryManager.EXTRA_VOLTAGE, 3900)
            putExtra("max_charging_current", 0)
            putExtra("max_charging_voltage", 0)
            putExtra(BatteryManager.EXTRA_CYCLE_COUNT, 0)
            putExtra(BatteryManager.EXTRA_CHARGING_STATUS, 4)
        }
        assertEquals(25L, fields["levelPct"])
        assertEquals(3L, fields["status"])
        assertEquals(2L, fields["health"])
        assertEquals(0L, fields["plugged"])
        assertEquals(-27L, fields["temperatureDeciC"])
        assertEquals(3900L, fields["voltageMv"])
        assertEquals(0L, fields["maxChargingCurrentUa"])
        assertEquals(0L, fields["maxChargingVoltageUv"])
        assertEquals(0L, fields["cycleCount"])
        assertEquals(4L, fields["chargingStatus"])
    }

    @Test
    fun omitsInvalidAndAbsentExtrasWithoutInventingDefaults() {
        val fields = broadcast {
            putExtra(BatteryManager.EXTRA_LEVEL, 70)
            putExtra(BatteryManager.EXTRA_SCALE, 0)
            putExtra(BatteryManager.EXTRA_VOLTAGE, 4_000_000)
            putExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            putExtra(BatteryManager.EXTRA_PLUGGED, -1)
            putExtra("max_charging_current", -1)
            putExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1)
            putExtra(BatteryManager.EXTRA_CHARGING_STATUS, -1)
        }
        assertNull(fields["levelPct"])
        assertNull(fields["status"])
        assertNull(fields["health"])
        assertNull(fields["temperatureDeciC"])
        assertNull(fields["plugged"])
        assertNull(fields["voltageMv"])
        assertNull(fields["maxChargingCurrentUa"])
        assertNull(fields["maxChargingVoltageUv"])
        assertNull(fields["cycleCount"])
        assertNull(fields["chargingStatus"])
    }

    @Test
    fun reportsOnlyExplicitOemValuesIncludingFalseAndZero() {
        val fields = broadcast {
            putExtra("charger_type", 3)
            putExtra("ChargerTechnology", 0)
            putExtra("hv_charger", false)
            putExtra("protocol_type", 4L)
            putExtra("adapter_power_w", 65)
            putExtra("ChargeFastCharger", false)
            putExtra("ChargeSuperFastCharger", 1)
        }
        assertEquals("broadcast", fields["oemSource"])
        assertEquals(3L, fields["oemChargeType"])
        assertEquals(0L, fields["oemChargerTechnology"])
        assertEquals(0L, fields["oemHvCharger"])
        assertEquals(4L, fields["oemProtocolType"])
        assertEquals(65L, fields["oemAdapterPowerW"])
        assertEquals(false, fields["oemFastCharge"])
        assertEquals(true, fields["oemSuperFastCharge"])
        assertNull(fields["powerMw"])
    }

    @Test
    fun rejectsStringsAndAmbiguousRatingsWithoutInferringAProtocol() {
        val fields = broadcast {
            putExtra("serial", "sensitive")
            putExtra("ChargeFastCharger", "true")
            putExtra("ChargeSuperFastCharger", 9)
            putExtra("ChargerTechnology", "private vendor text")
            putExtra("hv_charger", -1)
            putExtra("adapter_power", 65)
            putExtra("max_charging_current", 5_000_000)
            putExtra("max_charging_voltage", 12_000_000)
        }
        assertNull(fields["serial"])
        assertNull(fields["oemSource"])
        assertNull(fields["oemChargerTechnology"])
        assertNull(fields["oemFastCharge"])
        assertNull(fields["oemSuperFastCharge"])
        assertNull(fields["oemHvCharger"])
        assertNull(fields["oemProtocolType"])
        assertNull(fields["oemAdapterPowerW"])
        assertNull(fields["powerMw"])
    }

    @Test
    @Config(sdk = [26])
    fun olderSystemsOmitNewerFrameworkExtrasWhileKeepingVendorFlags() {
        val fields = broadcast {
            putExtra("android.os.extra.CYCLE_COUNT", 6)
            putExtra("android.os.extra.CHARGING_STATUS", 2)
            putExtra("hv_charger", true)
        }
        assertNull(fields["cycleCount"])
        assertNull(fields["chargingStatus"])
        assertEquals(1L, fields["oemHvCharger"])
        assertNull(fields["oemFastCharge"])
    }
}
