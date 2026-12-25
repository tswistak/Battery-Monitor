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

import org.junit.Assert
import org.junit.Test

class ChargingTargetPredictionTest {
    private companion object {
        const val ONE_MINUTE = 60_000L
    }

    @Test
    fun `reaching a limit stops the target countdown while preserving the optional full range`() {
        val modes = listOf(
            PredictorCore.AUTOMAGIC,
            PredictorCore.SINCE_STATUS_CHANGE,
            PredictorCore.FIVE_MINUTES,
            5,
            PredictorCore.LONG_TERM,
        )
        for (mode in modes) {
            val predictor = PredictorCore(-1f, -1f, -1f, -1f)
            predictor.setPredictionType(mode)
            predictor.setTargets(chargingTargetPercent = 80, dischargingTargetPercent = 20)
            val info = BatteryInfo().apply {
                status = BatteryInfo.STATUS_CHARGING
                plugged = 1
            }
            for ((index, percent) in listOf(79, 80, 80, 81).withIndex()) {
                val now = index * ONE_MINUTE
                info.percent = percent
                predictor.update(info, now)
                Assert.assertEquals(percent, info.percent)
                Assert.assertEquals(BatteryInfo.STATUS_CHARGING, info.status)
                Assert.assertEquals(80, info.effectivePredictionTargetPercent)
                Assert.assertEquals(80, info.prediction.targetPercent)
                Assert.assertEquals(percent >= 80, info.prediction.targetReached)
                if (percent < 80) {
                    Assert.assertTrue(info.prediction.whenHappened > now)
                } else {
                    info.prediction.updateRelativeTime()
                    Assert.assertEquals(0L, info.prediction.whenHappened)
                    Assert.assertEquals(BatteryInfo.Prediction.NONE, info.prediction.whatHappened)
                    Assert.assertEquals(0, info.prediction.lastRTime.minutes)
                }
                Assert.assertEquals(100, info.fullRangePrediction.targetPercent)
                Assert.assertTrue(info.fullRangePrediction.whenHappened > now)
            }

            predictor.setTargets(chargingTargetPercent = 90, dischargingTargetPercent = 20)
            predictor.update(info, 4 * ONE_MINUTE)
            Assert.assertFalse(info.prediction.targetReached)
            Assert.assertEquals(90, info.prediction.targetPercent)
            Assert.assertTrue(info.prediction.whenHappened > 4 * ONE_MINUTE)
        }
    }
}
