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
package codes.swistak.batterymonitor.monitoring

import android.app.Application
import android.content.Intent
import android.os.BatteryManager
import android.os.SystemClock
import androidx.core.content.edit
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitEvidenceKind
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitState
import codes.swistak.batterymonitor.monitoring.charginglimit.chargingLimitEvidence
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.processSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DeviceLimitPredictionTest {
    private val app = RuntimeEnvironment.getApplication()
    private val predictor = Predictor(app)
    private val info = BatteryInfo().apply {
        plugged = BatteryManager.BATTERY_PLUGGED_AC
        health = BatteryInfo.HEALTH_GOOD
    }

    private fun sample(minutesLater: Long, percent: Int, status: Int = BatteryInfo.STATUS_CHARGING, limit: Int? = 80) {
        ShadowSystemClock.advanceBy(Duration.ofMinutes(minutesLater))
        info.percent = percent
        info.status = status
        val state = limit?.let {
            ChargingLimitState.Fixed(it, evidence = chargingLimitEvidence(ChargingLimitEvidenceKind.HARDWARE_STATE))
        }
        predictor.update(info, state)
    }

    @Test
    fun `raw flips preserve the configured target and hypothetical full range without learning hold time`() {
        predictor.setPredictionType(PredictorCore.SINCE_STATUS_CHANGE.toString())
        sample(0, 79)
        sample(2, 80)
        val stored = predictor.storedState()
        val remaining = info.fullRangePrediction.whenHappened - SystemClock.elapsedRealtime()
        assertTrue(remaining > 0)
        repeat(2) {
            sample(1, 80, BatteryInfo.STATUS_NOT_CHARGING)
            assertTrue(info.prediction.targetReached)
            assertEquals(BatteryInfo.Prediction.UNTIL_CHARGED, info.fullRangePrediction.whatHappened)
            assertEquals(remaining, info.fullRangePrediction.whenHappened - SystemClock.elapsedRealtime())
            sample(3, 80)
            assertTrue(info.prediction.targetReached)
            assertEquals(remaining, info.fullRangePrediction.whenHappened - SystemClock.elapsedRealtime())
            assertEquals(stored, predictor.storedState())
        }
        sample(1, 79)
        assertFalse(info.prediction.targetReached)
        val resumed = requireNotNull(predictor.recentState())
        assertEquals(PredictorCore.SINCE_STATUS_CHANGE, resumed.predictionType)
        assertEquals(0, resumed.observedPoints)
        assertEquals(0L, resumed.observationDurationMillis)
    }

    @Test
    fun `a first paused reading at the limit retains the charging window and last real increase`() {
        predictor.setPredictionType(PredictorCore.SINCE_STATUS_CHANGE.toString())
        sample(0, 78)
        sample(2, 79)
        sample(2, 80, BatteryInfo.STATUS_NOT_CHARGING)
        assertEquals(BatteryInfo.STATUS_NOT_CHARGING, info.status)
        assertTrue(info.prediction.targetReached)
        assertEquals(BatteryInfo.Prediction.UNTIL_CHARGED, info.fullRangePrediction.whatHappened)
        val window = requireNotNull(predictor.recentState())
        assertEquals(2, window.observedPoints)
        assertEquals(120_000.0, window.sessionMsPerPoint, 0.0)
        sample(60, 80)
        assertEquals(window, predictor.recentState())
    }

    @Test
    fun `a pending limit check at the first pause keeps the original charging interval`() {
        sample(0, 79)
        info.chargingTargetPending = true
        sample(2, 80, BatteryInfo.STATUS_NOT_CHARGING, limit = null)
        assertFalse(info.prediction.targetReached)
        assertEquals(BatteryInfo.Prediction.NONE, info.prediction.whatHappened)
        info.chargingTargetPending = false
        sample(1, 80, BatteryInfo.STATUS_NOT_CHARGING)
        assertTrue(info.prediction.targetReached)
        assertEquals(120_000.0, requireNotNull(predictor.recentState()).sessionMsPerPoint, 0.0)
    }

    @Test
    fun `a pending pause below the confirmed limit releases the old charging window`() {
        sample(0, 78)
        info.chargingTargetPending = true
        sample(2, 79, BatteryInfo.STATUS_NOT_CHARGING, limit = null)
        assertEquals(BatteryInfo.Prediction.NONE, info.fullRangePrediction.whatHappened)
        info.chargingTargetPending = false
        sample(1, 79, BatteryInfo.STATUS_NOT_CHARGING)
        assertFalse(info.prediction.targetReached)
        assertNull(predictor.recentState())
        sample(60, 79)
        assertEquals(0, requireNotNull(predictor.recentState()).observedPoints)
        assertEquals(BatteryInfo.Prediction.UNTIL_CHARGED, info.prediction.whatHappened)
    }

    @Test
    fun `a missing level or scale cannot create charging progress or estimates`() {
        val complete = Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_STATUS, BatteryInfo.STATUS_CHARGING)
            .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)
            .putExtra(BatteryManager.EXTRA_LEVEL, 80)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
        sample(0, 79)
        sample(2, 80)
        val stored = predictor.storedState()
        for (missing in listOf(BatteryManager.EXTRA_LEVEL, BatteryManager.EXTRA_SCALE)) {
            info.load(Intent(complete).apply { removeExtra(missing) })
            sample(1, info.percent)
            assertFalse(info.prediction.targetReached)
            assertEquals(BatteryInfo.Prediction.NONE, info.prediction.whatHappened)
            assertEquals(BatteryInfo.Prediction.NONE, info.fullRangePrediction.whatHappened)
            assertNull(predictor.recentState())
            info.load(complete)
            sample(60, info.percent)
            assertTrue(info.prediction.targetReached)
            assertEquals(stored, predictor.storedState())
        }
    }

    @Test
    fun `a long device hold cannot become a partial charging point`() {
        sample(0, 79)
        sample(2, 80)
        val state = requireNotNull(predictor.recentState())
        sample(240, 80)
        val held = requireNotNull(predictor.recentState())
        assertFalse(held.usesPartial)
        assertEquals(state, held)
        predictor.setPredictionType(PredictorCore.FIVE_MINUTES.toString())
        sample(1, 80, BatteryInfo.STATUS_NOT_CHARGING)
        val selected = requireNotNull(predictor.recentState())
        assertEquals(PredictorCore.FIVE_MINUTES, selected.predictionType)
        assertEquals(state.fiveMinuteMsPerPoint, selected.effectiveMsPerPoint, 0.0)
        assertFalse(selected.usesPartial)
    }

    @Test
    fun `raising then disabling the device limit excludes plateau time from learned rates`() {
        sample(0, 79)
        sample(2, 80)
        val before = requireNotNull(predictor.recentState()).longTermMsPerPoint
        sample(240, 80, limit = 81)
        assertFalse(info.prediction.targetReached)
        assertEquals(81, info.prediction.targetPercent)
        sample(2, 81, limit = 81)
        val afterRaise = requireNotNull(predictor.recentState()).longTermMsPerPoint
        assertTrue(afterRaise > before && afterRaise <= 120_000.0)
        sample(240, 81, limit = null)
        assertEquals(100, info.prediction.targetPercent)
        sample(2, 82, limit = null)
        val afterDisable = requireNotNull(predictor.recentState()).longTermMsPerPoint
        assertTrue(afterDisable > afterRaise && afterDisable <= 120_000.0)
    }

    @Test
    fun `a pending refresh suspends the configured estimate without losing a confirmed pre-pause rate`() {
        sample(0, 79)
        sample(2, 80)
        val before = requireNotNull(predictor.recentState())
        info.chargingTargetPending = true
        sample(10, 80, BatteryInfo.STATUS_NOT_CHARGING, limit = null)
        assertFalse(info.prediction.targetReached)
        assertEquals(BatteryInfo.Prediction.NONE, info.prediction.whatHappened)
        info.chargingTargetPending = false
        sample(0, 80, BatteryInfo.STATUS_NOT_CHARGING)
        assertTrue(info.prediction.targetReached)
        assertEquals(before, predictor.recentState())
        sample(1, 80, BatteryInfo.STATUS_DISCHARGING)
        assertFalse(info.prediction.targetReached)
        assertEquals(BatteryInfo.Prediction.UNTIL_DRAINED, info.prediction.whatHappened)
        assertEquals(PredictorCore.DISCHARGE, requireNotNull(predictor.recentState()).chargingStatus)
    }

    @Test
    fun `already paused without a rate does not invent progress or persist another source`() {
        val stored = predictor.storedState()
        sample(0, 80, BatteryInfo.STATUS_NOT_CHARGING)
        sample(30, 80)
        assertTrue(info.prediction.targetReached)
        assertEquals(BatteryInfo.Prediction.NONE, info.fullRangePrediction.whatHappened)
        assertEquals(stored, predictor.storedState())
        sample(1, 79)
        assertEquals(BatteryInfo.Prediction.UNTIL_CHARGED, info.prediction.whatHappened)
    }

    @Test
    fun `manual target still learns beyond the target and discharge uses a separate window`() {
        app.processSettings().edit {
            putString(SettingsContract.KEY_CHARGING_TARGET_MODE, SettingsContract.CHARGING_TARGET_MODE_CUSTOM)
            putInt(SettingsContract.KEY_CUSTOM_CHARGING_TARGET, 80)
            putInt(SettingsContract.KEY_DISCHARGING_TARGET, 20)
        }
        sample(0, 79)
        sample(2, 80)
        sample(3, 81)
        assertTrue(info.prediction.targetReached)
        assertEquals(2, requireNotNull(predictor.recentState()).observedPoints)
        info.plugged = BatteryInfo.PLUGGED_UNPLUGGED
        sample(1, 81, BatteryInfo.STATUS_UNPLUGGED)
        assertEquals(BatteryInfo.Prediction.UNTIL_DRAINED, info.prediction.whatHappened)
        assertEquals(20, info.prediction.targetPercent)
        assertEquals(0, requireNotNull(predictor.recentState()).observedPoints)
    }
}
