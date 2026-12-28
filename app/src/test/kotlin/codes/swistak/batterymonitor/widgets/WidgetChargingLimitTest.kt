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
package codes.swistak.batterymonitor.widgets

import android.app.Application
import android.content.Intent
import android.os.BatteryManager
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.edit
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.Predictor
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitEvidence
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitEvidenceKind
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitState
import codes.swistak.batterymonitor.monitoring.charginglimit.ReadSource
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.processSettings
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
@Config(sdk = [36], application = Application::class)
class WidgetChargingLimitTest {
    private val context = RuntimeEnvironment.getApplication()
    private val predictor = Predictor(context)
    private val limit = ChargingLimitState.Fixed(
        80,
        evidence = ChargingLimitEvidence(
            ChargingLimitEvidenceKind.HARDWARE_STATE,
            setOf(ReadSource.SYSTEM_API),
        ),
    )
    private val observedAt = System.currentTimeMillis()

    private fun snapshot(
        status: Int,
        source: Int = BatteryManager.BATTERY_PLUGGED_AC,
        health: Int = BatteryInfo.HEALTH_GOOD,
        level: Int = 80,
        profile: Int? = null,
    ): WidgetSnapshot {
        val info = BatteryInfo().apply {
            if (profile != null) {
                load(
                    Intent(Intent.ACTION_BATTERY_CHANGED)
                        .putExtra(BatteryManager.EXTRA_CHARGING_STATUS, profile)
                        .putExtra(BatteryManager.EXTRA_LEVEL, level)
                        .putExtra(BatteryManager.EXTRA_SCALE, 100),
                )
            }
            this.status = status
            plugged = source
            percent = level
            this.health = health
        }
        predictor.update(info, limit)
        val sample = WidgetSnapshot.fromBatteryInfo(info, 0, observedAt)
        return requireNotNull(WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(sample))).also {
            assertEquals(status, it.status)
        }
    }

    @Test
    fun `thermal profile changes are visible after caching even when health stays good`() {
        val held = snapshot(BatteryInfo.STATUS_CHARGING)
        val cold = snapshot(BatteryInfo.STATUS_CHARGING, profile = 2)
        val hot = snapshot(BatteryInfo.STATUS_CHARGING, profile = 3)
        val paused = snapshot(BatteryInfo.STATUS_NOT_CHARGING, profile = 3)
        for (blocked in listOf(cold, hot, paused)) {
            assertEquals(BatteryInfo.HEALTH_GOOD, blocked.health)
            assertFalse(blocked.deviceLimitReached)
            assertFalse(blocked.targetReached)
        }
        val policy = WidgetUpdatePolicy()
        assertTrue(policy.shouldPublish(held, 0))
        assertTrue(policy.shouldPublish(cold, 1))
        assertTrue(policy.shouldPublish(hot, 2))
        assertFalse(policy.shouldPublish(hot, 3))
        assertTrue(policy.shouldPublish(held, 4))
        for (height in listOf(110, 220)) {
            assertNotEquals(labels(held, height), labels(hot, height))
            assertNotEquals(labels(cold, height), labels(hot, height))
            assertEquals(labels(hot, height), labels(paused, height))
        }
    }

    @Test
    fun `raw flips at a device limit do not bypass the widget throttle`() {
        val policy = WidgetUpdatePolicy()
        val charging = snapshot(BatteryInfo.STATUS_CHARGING)
        val paused = snapshot(BatteryInfo.STATUS_NOT_CHARGING)
        val updates = listOf(charging, paused, charging, paused, charging)
        val published = updates.filterIndexed { index, sample ->
            policy.shouldPublish(sample, index * 1_000L)
        }
        assertEquals(1, published.size)
        val legacyRenderCount = updates.indices.count {
            !updates[it].sameDeviceLimitHold(updates.getOrNull(it - 1))
        }
        assertEquals(1, legacyRenderCount)
        assertTrue(policy.shouldPublish(paused, 60_000))
        assertTrue(policy.shouldPublish(charging, 60_001, force = true))
        val usb = snapshot(BatteryInfo.STATUS_CHARGING, BatteryInfo.PLUGGED_USB)
        assertFalse(usb.sameDeviceLimitHold(charging))
        assertTrue(policy.shouldPublish(usb, 60_002))
        assertTrue(policy.shouldPublish(usb.copy(levelPercent = 81), 60_003))
    }

    @Test
    fun `inconsistent cached markers cannot promote a stale or unsafe reading to a device limit`() {
        val reached = snapshot(BatteryInfo.STATUS_CHARGING)
        assertTrue(reached.deviceLimitReached)
        for (invalid in listOf(
            reached.copy(levelPercent = 79),
            reached.copy(health = BatteryInfo.HEALTH_COLD),
            reached.copy(plugged = BatteryInfo.PLUGGED_UNPLUGGED),
            reached.copy(plugged = BatteryInfo.PLUGGED_UNKNOWN),
            reached.copy(status = BatteryInfo.STATUS_DISCHARGING),
            reached.copy(predictionTarget = null),
        )) {
            assertNull(WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(invalid)))
        }
        val stale = reached.copy(observedAtMillis = observedAt - 900_001)
        for (hidden in listOf(reached.copy(monitoringEnabled = false), stale)) {
            assertFalse(labels(hidden, 220).any { it.contains("80") })
        }
    }

    @Test
    fun `compact and regular widgets present the same reached limit on either raw status`() {
        val charging = snapshot(BatteryInfo.STATUS_CHARGING)
        val paused = snapshot(BatteryInfo.STATUS_NOT_CHARGING)
        for (height in listOf(110, 220)) {
            val labels = labels(charging, height)
            assertEquals(labels, labels(paused, height))
            assertEquals(1, labels.count { it.contains("80") })
        }
    }

    @Test
    fun `full and safety stops take priority over a prediction at the device limit`() {
        val hot = snapshot(BatteryInfo.STATUS_NOT_CHARGING, health = BatteryManager.BATTERY_HEALTH_OVERHEAT)
        val full = snapshot(BatteryInfo.STATUS_FULLY_CHARGED, level = 100)
        assertFalse(hot.targetReached)
        assertFalse(full.targetReached)
    }

    @Test
    fun `the safety warning replaces both the charging status and the forecast`() {
        val hot = snapshot(BatteryInfo.STATUS_CHARGING, health = BatteryManager.BATTERY_HEALTH_OVERHEAT)
        val paused = snapshot(BatteryInfo.STATUS_NOT_CHARGING, health = BatteryManager.BATTERY_HEALTH_OVERHEAT)
        val cold = snapshot(BatteryInfo.STATUS_CHARGING, health = BatteryInfo.HEALTH_COLD)
        val below = snapshot(BatteryInfo.STATUS_CHARGING, health = BatteryManager.BATTERY_HEALTH_OVERHEAT, level = 79)
        for (height in listOf(110, 220)) {
            val warning = labels(hot, height)
            assertEquals(warning, labels(paused, height))
            assertEquals(warning, labels(below, height))
            assertNotEquals(warning, labels(cold, height))
            assertFalse(warning.any { it.contains("80") })
        }
    }

    @Test
    fun `entering changing and leaving a safety warning publishes immediately`() {
        val policy = WidgetUpdatePolicy()
        val reached = snapshot(BatteryInfo.STATUS_CHARGING)
        val hot = snapshot(BatteryInfo.STATUS_CHARGING, health = BatteryManager.BATTERY_HEALTH_OVERHEAT)
        val cold = snapshot(BatteryInfo.STATUS_CHARGING, health = BatteryInfo.HEALTH_COLD)
        assertTrue(policy.shouldPublish(reached, 0))
        assertTrue(policy.shouldPublish(hot, 1))
        assertFalse(policy.shouldPublish(hot, 2))
        assertTrue(policy.shouldPublish(cold, 3))
        assertTrue(policy.shouldPublish(reached, 4))
    }

    @Test
    fun `switching to a manual target keeps the prediction without merging raw states`() {
        val device = snapshot(BatteryInfo.STATUS_CHARGING)
        context.processSettings().edit {
            putString(SettingsContract.KEY_CHARGING_TARGET_MODE, SettingsContract.CHARGING_TARGET_MODE_CUSTOM)
            putInt(SettingsContract.KEY_CUSTOM_CHARGING_TARGET, 80)
        }
        val charging = snapshot(BatteryInfo.STATUS_CHARGING)
        val paused = snapshot(BatteryInfo.STATUS_NOT_CHARGING)
        assertTrue(charging.targetReached)
        assertTrue(paused.targetReached)
        assertNotEquals(labels(charging, 220), labels(paused, 220))
        val policy = WidgetUpdatePolicy()
        assertTrue(policy.shouldPublish(device, 0))
        assertTrue(policy.shouldPublish(charging, 1))
        assertTrue(policy.shouldPublish(paused, 2))
    }

    private fun labels(sample: WidgetSnapshot, height: Int): List<String> {
        val root = WidgetRenderer.render(
            context,
            1,
            WidgetFamily.STATUS,
            WidgetConfiguration.defaults(WidgetFamily.STATUS),
            sample,
            widthDp = 220,
            heightDp = height,
            trend = null,
        ).apply(context, FrameLayout(context))
        return listOf(R.id.widget_title, R.id.widget_status, R.id.widget_prediction)
            .map { root.findViewById<TextView>(it) }
            .filter { it.visibility == View.VISIBLE }
            .map { it.text.toString() }
    }
}
