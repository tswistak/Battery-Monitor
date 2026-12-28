/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program. If not, see <https://www.gnu.org/licenses/>.
*/
package codes.swistak.batterymonitor.ui.current

import android.content.Intent
import android.os.BatteryManager
import android.os.Bundle
import codes.swistak.batterymonitor.common.DisplayStrings
import codes.swistak.batterymonitor.monitoring.BATTERY_READING_FIELDS
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.PrivilegedBatteryReading
import codes.swistak.batterymonitor.monitoring.charginglimit.ResolvedTarget
import codes.swistak.batterymonitor.monitoring.charginglimit.TargetSource
import codes.swistak.batterymonitor.monitoring.mergeBatteryFields
import codes.swistak.batterymonitor.monitoring.missingBatteryFields
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringAvailability
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringSnapshot
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringUiState
import codes.swistak.batterymonitor.monitoring.showChargingIndicator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class CurrentStateBundleTest {
    @Test
    fun android_thermal_profiles_override_target_without_replacing_health_or_status() {
        DisplayStrings.setResources(RuntimeEnvironment.getApplication().resources)
        val info = BatteryInfo().apply {
            effectivePredictionTargetPercent = 80
            resolvedChargingTarget = ResolvedTarget(80, TargetSource.DEVICE)
            prediction.markTargetReached(80)
        }
        fun observe(profile: Int?, status: Int = BatteryInfo.STATUS_CHARGING): CurrentStateModel {
            val fields = mutableMapOf(
                "status" to status,
                "health" to BatteryInfo.HEALTH_GOOD,
                "plugged" to BatteryInfo.PLUGGED_USB,
                "level" to 80,
                "scale" to 100,
                "voltage" to 4000,
                "temperature" to 200,
            )
            if (profile != null) fields[BatteryManager.EXTRA_CHARGING_STATUS] = profile
            val broadcast = Intent(Intent.ACTION_BATTERY_CHANGED)
            val copied = fields.filterKeys { it in BATTERY_READING_FIELDS }
            assertTrue(missingBatteryFields(copied).isEmpty())
            copied.forEach { (key, value) -> broadcast.putExtra(key, value) }
            if (info.reachedDeviceLimit != null && profile in 2..3) assertFalse(info.continuesHold(broadcast))
            info.load(broadcast)
            val bundle = info.toBundle().apply { putLong("monitoring_observed_at", 120_000L) }
            val snapshot = MonitoringSnapshot.fromBundle(bundle)
            assertEquals(status, snapshot.status)
            assertEquals(BatteryInfo.HEALTH_GOOD, snapshot.health)
            return currentStateModel(MonitoringUiState(MonitoringAvailability.LIVE, snapshot))
        }
        assertEquals(80, observe(4).reachedDeviceLimit)
        val reached = DisplayStrings.statusWithoutEstimate(info)
        val warnings = listOf(2, 3).map { profile ->
            val model = observe(profile)
            assertEquals(CurrentCondition.RESTRICTED, model.condition)
            assertFalse(model.showChargingIndicator)
            assertFalse(info.showChargingIndicator(enabled = true))
            assertNull(model.reachedDeviceLimit)
            assertNull(info.reachedDeviceLimit)
            val text = DisplayStrings.statusWithoutEstimate(info)
            assertNotEquals(reached, text)
            assertEquals(CurrentCondition.RESTRICTED, observe(profile, BatteryInfo.STATUS_NOT_CHARGING).condition)
            assertEquals(text, DisplayStrings.statusWithoutEstimate(info))
            text
        }
        assertNotEquals(warnings.first(), warnings.last())
        assertEquals(80, observe(null).reachedDeviceLimit)
        assertEquals(80, observe(1234).reachedDeviceLimit)
        assertEquals(CurrentCondition.DISCHARGING, observe(3, BatteryInfo.STATUS_DISCHARGING).condition)
    }

    @Test
    fun device_target_stays_reached_during_a_connected_pause() {
        val info = BatteryInfo().apply {
            percent = 80
            plugged = BatteryInfo.PLUGGED_USB
            health = BatteryInfo.HEALTH_GOOD
            status = BatteryInfo.STATUS_NOT_CHARGING
            effectivePredictionTargetPercent = 80
            resolvedChargingTarget = ResolvedTarget(80, TargetSource.DEVICE)
            prediction.markTargetReached(80)
        }
        val bundle = info.toBundle().apply {
            putLong("monitoring_observed_at", 120_000L)
        }
        fun condition() = currentStateModel(
            MonitoringUiState(MonitoringAvailability.LIVE, MonitoringSnapshot.fromBundle(bundle)),
        ).condition
        assertEquals(CurrentCondition.TARGET_REACHED, condition())
        val incomplete = listOf(
            Bundle(bundle).apply { remove("charging_target_percent") },
            Bundle(bundle).apply { putString("charging_target_source", "unsupported") },
            Bundle(bundle).apply { putInt("charging_target_percent", 0) },
            Bundle(bundle).apply { putInt("charging_target_percent", 100) },
            Bundle(bundle).apply { putInt("effective_prediction_target", 90) },
            Bundle(bundle).apply { remove("percent") },
            Bundle(bundle).apply { putInt("percent", 101) },
            Bundle(bundle).apply { remove("plugged") },
            Bundle(bundle).apply { remove("monitoring_observed_at") },
        )
        for (invalid in incomplete) assertNull(MonitoringSnapshot.fromBundle(invalid).reachedDeviceLimit)
        bundle.remove("charging_target_source")
        assertEquals(CurrentCondition.PAUSED, condition())
    }

    @Test
    fun incomplete_level_cannot_become_a_valid_held_limit_after_serialization() {
        val info = BatteryInfo().apply {
            load(
                Intent(Intent.ACTION_BATTERY_CHANGED)
                    .putExtra("level", 80)
                    .putExtra("plugged", BatteryInfo.PLUGGED_USB)
                    .putExtra("status", BatteryInfo.STATUS_NOT_CHARGING),
            )
            effectivePredictionTargetPercent = 80
            resolvedChargingTarget = ResolvedTarget(80, TargetSource.DEVICE)
        }
        assertNull(info.reachedDeviceLimit)
        val bundle = info.toBundle().apply { putLong("monitoring_observed_at", 1_000L) }
        assertNull(MonitoringSnapshot.fromBundle(bundle).reachedDeviceLimit)
    }

    @Test
    fun missing_level_and_temperature_remain_distinct_from_measured_zeroes() {
        fun reading(fields: Map<String, Int>, fallback: PrivilegedBatteryReading? = null): MonitoringSnapshot {
            val resolved = mergeBatteryFields(fields, fallback)
            val intent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
                resolved.forEach { (key, value) -> putExtra(key, value) }
            }
            val info = BatteryInfo().apply { load(intent) }
            return MonitoringSnapshot.fromBundle(info.toBundle(missingBatteryFields(resolved)))
        }

        val missing = reading(emptyMap())
        assertNull(missing.levelPercent)
        assertNull(missing.temperatureTenthsCelsius)
        assertNull(
            currentStateModel(
                MonitoringUiState(
                    MonitoringAvailability.LIVE,
                    missing,
                ),
            ).prediction,
        )

        val onlyTemperature = reading(mapOf("level" to 0, "scale" to 0, "temperature" to 0))
        assertNull(onlyTemperature.levelPercent)
        assertEquals(0, onlyTemperature.temperatureTenthsCelsius)

        val onlyLevel = reading(mapOf("level" to 0, "scale" to 100, "temperature" to 9999))
        assertEquals(0, onlyLevel.levelPercent)
        assertNull(onlyLevel.temperatureTenthsCelsius)

        val fallback =
            reading(emptyMap(), PrivilegedBatteryReading(percent = 0, temperatureTenthsC = 0))
        assertEquals(0, fallback.levelPercent)
        assertEquals(0, fallback.temperatureTenthsCelsius)

        val legacy = MonitoringSnapshot.fromBundle(
            Bundle().apply {
                putInt("percent", 50)
                putInt("temperature", 0)
            },
        )
        assertEquals(50, legacy.levelPercent)
        assertEquals(0, legacy.temperatureTenthsCelsius)
    }

    @Test
    fun monitoring_bundle_keeps_the_effective_target_when_the_full_range_ETA_is_cleared() {
        val info = BatteryInfo().apply {
            percent = 88
            status = BatteryInfo.STATUS_NOT_CHARGING
            plugged = BatteryInfo.PLUGGED_USB
            effectivePredictionTargetPercent = 80
            prediction.markTargetReached(80)
            fullRangePrediction.clear()
        }
        val bundle = info.toBundle()
        val snapshot = MonitoringSnapshot.fromBundle(bundle)
        assertEquals(80, snapshot.effectivePredictionTargetPercent)
        assertEquals(0, snapshot.fullRangePrediction.targetPercent)
        assertEquals(BatteryInfo.Prediction.NONE, snapshot.fullRangePrediction.direction)
        assertTrue(
            currentStateModel(
                MonitoringUiState(
                    MonitoringAvailability.LIVE,
                    snapshot,
                ),
            ).hasAlternative,
        )
        bundle.remove("effective_prediction_target")
        assertEquals(80, MonitoringSnapshot.fromBundle(bundle).effectivePredictionTargetPercent)
    }
}
