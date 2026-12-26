package codes.swistak.batterymonitor.analysis

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.os.BatteryManager
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.monitoring.ScreenUsageRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ScreenUsageTest {
    private val context = RuntimeEnvironment.getApplication()
    private val start = 1_760_000_000_000L
    private var previous: ScreenReading? = null

    private fun hour(n: Int) = start + n * 3_600_000L

    private fun record(h: Int, level: Int, on: Boolean = true, plugged: Boolean = false, stop: Boolean = false) {
        val reading = ScreenReading(hour(h), hour(h) - start, on, plugged, level)
        ScreenUsage.record(context, previous, reading, stop)
        previous = if (stop) null else reading
    }

    @Test
    fun averagesOnlyUseTimeOffPowerAndRememberThePreviousDischargeWhileCharging() {
        record(0, 98, plugged = true)
        record(1, 100, plugged = true)
        record(2, 100)
        record(3, 92, on = false)
        record(6, 89)
        record(7, 85, plugged = true)
        record(8, 84, plugged = true)
        val marks = ScreenUsage.anchors(context, hour(8))
        assertTrue(marks.plugged)
        assertEquals(hour(2), marks.sessionStart)
        assertEquals(hour(7), marks.sessionEnd)
        assertEquals(hour(1), marks.full)
        assertEquals(hour(3), marks.idleStart)
        assertEquals(hour(6), marks.idleEnd)
        val session = ScreenUsage.report(context, hour(2), hour(7))
        assertFalse(session.partial)
        assertEquals(6.0, session.on.rate)
        assertEquals(1.0, session.off.rate)
        assertEquals(100, session.startLevel)
        assertEquals(85, session.endLevel)
        val whole = ScreenUsage.report(context, start, hour(8))
        assertEquals(15.0, whole.drain, 0.0)
        assertEquals(10_800_000L, whole.pluggedMs)
        assertEquals(session.on, whole.on)
        assertEquals(session.off, whole.off)
    }

    @Test
    fun resettingDoesNotDeleteEarlierDataOrChangeTheMeasurementAnchor() {
        record(0, 90)
        ScreenUsage.startMeasurement(context, hour(1))
        ScreenUsage.reset(context, hour(2))
        record(3, 84, on = false)
        record(5, 82)
        val marks = ScreenUsage.anchors(context, hour(5))
        assertEquals(hour(1), marks.measurement)
        assertEquals(hour(2), marks.reset)
        val recent = ScreenUsage.report(context, hour(2), hour(4))
        assertEquals(2.0, recent.on.drain, 0.0)
        assertEquals(1.0, recent.off.drain, 0.0)
        assertEquals(listOf(hour(2), hour(3)), recent.segments.map { it.start })
        assertEquals(hour(4), recent.segments.last().end)
        val summary = ScreenUsage.report(context, hour(2), hour(4), includeSegments = false)
        assertEquals(recent.on, summary.on)
        assertEquals(recent.off, summary.off)
        assertTrue(summary.segments.isEmpty())
        assertEquals(8.0, ScreenUsage.report(context, start, hour(5)).drain, 0.0)
    }

    @Test
    fun monthsOfCountersSurvivePruningUntilExplicitReset() {
        record(0, 90)
        record(2, 80, on = false)
        record(6, 78, stop = true)
        record(2400, 90)
        record(2401, 84, stop = true)
        record(4800, 80)
        record(4801, 74)
        val longTerm = ScreenUsage.report(context, start, hour(4801))
        assertEquals(1, longTerm.segments.size)
        assertEquals(22.0, longTerm.on.drain, 0.0)
        assertEquals(5.5, longTerm.on.rate)
        assertEquals(0.5, longTerm.off.rate)
        assertTrue(longTerm.partial)
        ScreenUsage.reset(context, hour(4801))
        record(4802, 73)
        val recent = ScreenUsage.report(context, hour(4801), hour(4802))
        assertEquals(1.0, recent.on.rate)
        assertNull(recent.off.rate)
    }

    @Test
    fun restartClockChangesAndGaugeRecoveryNeverBecomeDischarge() {
        record(0, 80)
        record(1, 81)
        record(2, 80, stop = true)
        assertNull(ScreenUsage.report(context, start, hour(2)).on.rate)
        record(3, 70)
        record(4, 69)
        ScreenUsage.record(
            context,
            previous,
            ScreenReading(
                hour(8),
                4 * 3_600_000L,
                on = true,
                plugged = false,
                level = 60,
            ),
        )
        val result = ScreenUsage.report(context, start, hour(8))
        assertEquals(1.0, result.drain, 0.0)
        assertEquals(10_800_000L, result.on.durationMs)
        assertTrue(result.partial)
        assertNull(result.endLevel)
    }

    @Test
    fun rollingTheClockBackCannotCountTheSameHourTwice() {
        record(0, 80)
        record(1, 79)
        record(3, 74)
        val after = ScreenReading(hour(2), 4 * 3_600_000L, on = false, plugged = false, level = 70)
        ScreenUsage.record(context, previous, after)
        ScreenUsage.record(context, after, after.copy(time = hour(3), elapsed = 5 * 3_600_000L, level = 69))
        val report = ScreenUsage.report(context, start, hour(3))
        val summary = ScreenUsage.report(context, start, hour(3), includeSegments = false)
        assertTrue(report.partial)
        assertEquals(ScreenTotals(3_600_000, 1.0), report.on)
        assertEquals(ScreenTotals(3_600_000, 1.0), report.off)
        assertEquals(report.on, summary.on)
        assertEquals(report.off, summary.off)
        assertEquals(hour(2), ScreenUsage.anchors(context, hour(3)).sessionStart)
    }

    @Test
    fun liveDurationsStopWhenObservationsBecomeStaleOrServiceStops() {
        record(0, 60)
        assertEquals(30_000L, ScreenUsage.report(context, start, start + 30_000).on.durationMs)
        assertEquals(0L, ScreenUsage.report(context, start, hour(1)).on.durationMs)
        record(1, 59, stop = true)
        assertEquals(hour(1), ScreenUsage.anchors(context, hour(1) + 60_000).sessionEnd)
        assertTrue(ScreenUsage.report(context, start, hour(1) + 60_000).partial)
    }

    @Test
    fun liveScreenTimeNeedsASecondBatteryReadingToEstablishZeroDrain() {
        val app = AppInterval(start, start + 30_000, "app", 1)
        fun drain(): Double? {
            val screen = ScreenUsage.report(context, app.start, app.end)
            return foregroundDrain(listOf(app), screen.segments)[app]
        }
        record(0, 60)
        assertNull(drain())
        record(1, 60)
        assertEquals(0.0, drain())
    }

    @Test
    fun stoppingMonitoringKeepsScreenTimeWithoutInventingAnAppReading() {
        val recorder = ScreenUsageRecorder(context, { it.run() }, {})
        val battery = Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, 90)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        recorder.observe(battery, BatteryMeasurementTime(start, 0), true)
        battery.putExtra(BatteryManager.EXTRA_LEVEL, 89)
        recorder.observe(battery, BatteryMeasurementTime(start + 120_000, 120_000), true)
        recorder.stop(BatteryMeasurementTime(start + 150_000, 150_000))

        val app = AppInterval(start + 120_000, start + 150_000, "app", 1)
        val report = ScreenUsage.report(context, start, app.end)
        assertNull(foregroundDrain(listOf(app), report.segments)[app])
        assertEquals(ScreenTotals(150_000, 1.0), report.on)
        val tail = ScreenUsage.report(context, app.start, app.end, includeSegments = false)
        assertEquals(ScreenTotals(30_000, 0.0), tail.on)

        record(2400, 80)
        assertEquals(report.on, ScreenUsage.report(context, start, hour(2400)).on)
    }

    @Test
    fun monitorOnlySchedulesAppReadsOnBoundariesAndPeriodicRefresh() {
        var scheduled = 0
        val recorder = ScreenUsageRecorder(context, { it.run() }, { scheduled++ })
        assertNull(ScreenUsage.anchors(context, start).sessionEnd)
        fun observe(seconds: Long, on: Boolean = true, plugged: Int = 0, level: Int = 150) {
            val battery = Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, level)
                .putExtra(BatteryManager.EXTRA_SCALE, 200)
                .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
            recorder.observe(battery, BatteryMeasurementTime(start + seconds * 1000, seconds * 1000), on)
        }
        observe(0)
        observe(1)
        observe(120, on = false)
        observe(300, level = 148)
        assertEquals(1, scheduled)
        observe(901, level = 148)
        observe(910, plugged = 1, level = 148)
        assertEquals(3, scheduled)
        val report = ScreenUsage.report(context, start, start + 910_000)
        assertEquals(75, report.startLevel)
        assertEquals(74, report.endLevel)
        assertEquals(180_000L, report.off.durationMs)
        assertEquals(1.0, report.off.drain, 0.0)
        observe(920, level = -1)
        observe(930, level = 146)
        val incomplete = ScreenUsage.report(context, start, start + 930_000)
        assertTrue(incomplete.partial)
        assertEquals(0L, incomplete.pluggedMs)
    }

    @Test
    fun eachQueueNotifiesTheAppOnlyAfterWritingAndNeverIncludesReadings() {
        val notifications = mutableListOf<Intent>()
        val target = object : ContextWrapper(context) {
            override fun sendBroadcast(intent: Intent) {
                notifications.add(intent)
            }
        }
        val writes = mutableListOf<Runnable>()
        val collections = mutableListOf<Runnable>()
        val recorder = ScreenUsageRecorder(target, { writes.add(it) }, { collections.add(it) })
        val battery = Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, 90)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        recorder.observe(battery, BatteryMeasurementTime(start, 0), true)
        assertTrue(notifications.isEmpty())
        writes.single().run()
        assertEquals(start, ScreenUsage.anchors(context, start).sessionStart)
        assertEquals(1, notifications.size)
        collections.single().run()
        assertEquals(2, notifications.size)
        for (intent in notifications) {
            assertEquals(ScreenUsageRecorder.ACTION_ANALYSIS_CHANGED, intent.action)
            assertEquals(context.packageName, intent.`package`)
            assertNull(intent.extras)
        }
    }
}
