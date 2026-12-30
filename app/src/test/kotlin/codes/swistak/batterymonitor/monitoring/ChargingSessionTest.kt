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
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.PowerManager
import android.os.ResultReceiver
import androidx.core.content.edit
import codes.swistak.batterymonitor.common.DisplayStrings
import codes.swistak.batterymonitor.common.DurationFormatter
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.monitoring.charginglimit.AndroidBatteryChargingStateReader
import codes.swistak.batterymonitor.monitoring.charginglimit.BatteryContext
import codes.swistak.batterymonitor.monitoring.charginglimit.CHARGING_LIMIT_CACHE_MS
import codes.swistak.batterymonitor.monitoring.charginglimit.CHARGING_LIMIT_MAX_AGE_MS
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitAccess
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitDetector
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitReading
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitSnapshot
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitState
import codes.swistak.batterymonitor.monitoring.charginglimit.DEFAULT_CHARGING_LIMIT_ADAPTERS
import codes.swistak.batterymonitor.monitoring.charginglimit.DeviceProfile
import codes.swistak.batterymonitor.monitoring.charginglimit.ReadFailureReason
import codes.swistak.batterymonitor.monitoring.charginglimit.ReadResult
import codes.swistak.batterymonitor.monitoring.charginglimit.ReadSource
import codes.swistak.batterymonitor.monitoring.charginglimit.TargetSource
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringAvailability
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringConnection
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringSnapshot
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringUiState
import codes.swistak.batterymonitor.settings.LongDurationFormat
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.ui.current.CurrentCondition
import codes.swistak.batterymonitor.ui.current.CurrentDurationKind
import codes.swistak.batterymonitor.ui.current.currentStateModel
import codes.swistak.batterymonitor.widgets.WidgetSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.Date
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChargingSessionTest {
    private val app = RuntimeEnvironment.getApplication()
    private val prefs = app.getSharedPreferences("session", 0)
    private val context = BatteryContext()
    private val ac = BatteryManager.BATTERY_PLUGGED_AC
    private val charging = BatteryInfo.STATUS_CHARGING
    private val paused = BatteryInfo.STATUS_NOT_CHARGING
    private val detector = ChargingLimitDetector(
        DeviceProfile("Google", "Pixel", "test", 37),
        settings = { _, _ -> ReadResult.Failed(ReadFailureReason.EXCEPTION, ReadSource.CONTENT_RESOLVER) },
        battery = AndroidBatteryChargingStateReader(context),
        powerSupply = { ReadResult.Absent(ReadSource.APP_FILE) },
        adapters = DEFAULT_CHARGING_LIMIT_ADAPTERS,
    )
    private var alarms = 0
    private var callbacks = 0
    private var posts = 0
    private var live = ServiceSession()

    private inner class ServiceSession(val boot: Int = 1) {
        val service = Robolectric.buildService(BatteryInfoService::class.java).get()

        var notificationLine = ""
            private set

        private val sessions = BatterySessions()
        private val predictor = Predictor(app)
        private val evaluator = TargetAlarmEvaluator()
        private var previous: LimitNotification? = null
        val info = BatteryInfo()

        init {
            DisplayStrings.setResources(app.resources)
            set("info", info)
            set("sessions", sessions)
            set("spService", prefs)
            set("settings", prefs)
            set("res", app.resources)
            set("vitalSignsContent", setOf(SettingsContract.VITAL_SIGN_CURRENT))
            set(
                "mHandler",
                object : Handler(Looper.getMainLooper()) {
                    override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
                        callbacks++
                        return true
                    }
                },
            )
        }

        fun set(name: String, value: Any) {
            service.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
        }

        private fun call(name: String) =
            service.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(service)

        fun changed() = call("statusHasChanged") == true

        fun stop() = call("stopBatterySession")

        fun observe(
            seconds: Long,
            plugged: Int,
            status: Int,
            level: Int = 80,
            current: Long? = 0,
            wall: Long = 1_000_000L + seconds * 1000,
        ): MonitoringSnapshot {
            val elapsed = seconds * 1000
            info.plugged = plugged
            info.status = status
            info.percent = level
            info.health = BatteryInfo.HEALTH_GOOD
            val editor = prefs.edit()
            sessions.observe(info, elapsed, wall, boot, prefs, editor)
            context.broadcast(BatteryInfo.isConnected(plugged), 4, level, status)
            val limit = detector.readState()
            val targets = predictor.update(info, limit)
            val update = TargetAlarmUpdate(info, targets, ChargingLimitReading(limit, 1, null, null))
            if (evaluator.evaluate(update).chargingLimitReached) alarms++
            set("now", wall)
            set("observedElapsedMillis", elapsed)
            set("spsEditor", editor)
            val widget = WidgetSnapshot.fromBatteryInfo(info, current, wall)
            if (changed()) {
                service.javaClass.getDeclaredMethod("handleUpdateWithChangedStatus", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(service, widget.sameDeviceLimitHold(previous?.sample))
            } else call("handleUpdateWithSameStatus")
            val notification = LimitNotification(widget, call("statusMinutes") as Int, info.chargingOrFull)
            if (!notification.equivalentTo(previous)) posts++
            previous = notification
            notificationLine = call("statusDurationLine") as String
            call("syncSpsEditor")
            return MonitoringSnapshot.fromBundle(
                info.toBundle().apply {
                    putLong(MonitoringConnection.FIELD_OBSERVED_AT, wall)
                },
            )
        }
    }

    @Test
    fun stopWhileBoundDiscardsBothTimersEvenIfTheNextStatusIsIdentical() {
        live.observe(1, ac, charging, 78)
        live.stop()
        val restarted = live.observe(120, ac, charging, 79)
        assertTrue(restarted.connectionObservedOnly)
        assertEquals(120_000L, restarted.connectionStartElapsedMillis)
        assertEquals(120_000L, restarted.lastStatusElapsedMillis)
        assertEquals(79, restarted.lastPercent)
        assertEquals(120_000L, ServiceSession().observe(121, ac, charging, 79).lastStatusElapsedMillis)
    }

    @Test
    fun stopWhileBoundRejectsAnAlreadyAcquiredSample() {
        val (reads, acquired) = startRevalidation()
        live.stop()
        live.set("sessions", BatterySessions())
        reads.removeFirst().run()
        assertTrue(acquired.isEmpty())
    }

    @Test
    fun equivalentBroadcastsShareThePendingRefreshAndItsDeadline() {
        val (reads, acquired) = startRevalidation()
        enqueue(heldIntent(charging))
        enqueue(heldIntent(paused))
        assertTrue(acquired.isEmpty())
        reads.removeFirst().run()
        assertEquals(listOf(80), acquired)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun alreadyRunningRefreshIsReusedAfterExpiry() {
        val (reads, acquired) = startRevalidation(alreadyRefreshing = true)
        reads.removeFirst().run()
        assertEquals(listOf(80), acquired)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun routineRevalidationDoesNotPublishAnIntermediateDefaultTarget() {
        val (reads, acquired) = startRevalidation()
        reads.removeFirst().run()
        assertEquals(listOf(80), acquired)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun aStalledRevalidationDoesNotBlockTheQueueOrPublishAnExpiredTarget() {
        val (_, acquired) = startRevalidation()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(CHARGING_LIMIT_CACHE_MS - 1))
        enqueue(heldIntent(charging))
        assertTrue(acquired.isEmpty())
        main.idleFor(Duration.ofMillis(1))
        assertEquals(listOf(null), acquired)
    }

    @Test
    fun safetyWarningImmediatelyReleasesAQueuedSample() {
        val (_, acquired) = startRevalidation()
        enqueue(heldIntent(charging).putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_OVERHEAT))
        assertEquals(listOf(null), acquired)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CHARGING_LIMIT_CACHE_MS))
        assertEquals(1, acquired.size)
    }

    @Test
    fun anUnplugImmediatelyReleasesAQueuedSampleEvenDuringARefresh() {
        val (_, acquired) = startRevalidation()
        enqueue(Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_PLUGGED, 0))
        assertEquals(listOf(null), acquired)
    }

    private fun startRevalidation(alreadyRefreshing: Boolean = false): Pair<ArrayDeque<Runnable>, List<Int?>> {
        live.observe(1, ac, charging)
        var clock = 0L
        val reads = ArrayDeque<Runnable>()
        val acquired = mutableListOf<Int?>()
        val snapshot = ChargingLimitSnapshot(
            worker = { reads.add(it) },
            deliver = { it() },
            clock = { clock },
            currentAccess = { ChargingLimitAccess(false, 0, 0) },
            read = { detector.readState() },
            onTargetChanged = {
                if (clock > 0) live.service.javaClass.getDeclaredMethod("onLimitUpdated")
                    .apply { isAccessible = true }.invoke(live.service)
            },
        )
        snapshot.refresh()
        reads.removeFirst().run()
        live.set("chargingLimit", snapshot)
        live.set("mHandler", Handler(Looper.getMainLooper()))
        live.set("resolvingBatteryUpdate", true)
        val sample = live.service.PendingBatteryUpdate(heldIntent(paused), BatteryMeasurementTime.now())
        clock += CHARGING_LIMIT_MAX_AGE_MS
        if (alreadyRefreshing) snapshot.refresh()
        live.service.postBatteryUpdate(sample) { reading ->
            if (reading != null) acquired += (reading.state as? ChargingLimitState.Fixed)?.effectivePercent
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(acquired.isEmpty())
        assertEquals(1, reads.size)
        return reads to acquired
    }

    private fun heldIntent(status: Int) = Intent(Intent.ACTION_BATTERY_CHANGED)
        .putExtra(BatteryManager.EXTRA_STATUS, status)
        .putExtra(BatteryManager.EXTRA_LEVEL, 80)
        .putExtra(BatteryManager.EXTRA_SCALE, 100)
        .putExtra(BatteryManager.EXTRA_PLUGGED, ac)

    private fun enqueue(intent: Intent) {
        live.service.javaClass.getDeclaredMethod(
            "update",
            Intent::class.java,
            ResultReceiver::class.java,
            PowerManager.WakeLock::class.java,
        ).apply { isAccessible = true }.invoke(live.service, intent, null, null)
    }

    @Test
    fun connectedDurationRetainsTheOriginalPercentAcrossPauses() = replay(recreate = false)

    @Test
    fun recreationDuringTheHoldRestoresTheConnectionWithoutReplayingAlarms() = replay(recreate = true)

    private fun replay(recreate: Boolean) {
        // Synthetic sequence. The connected diagnostic snapshots themselves all reported CHARGING.
        live.observe(0, 0, BatteryInfo.STATUS_UNPLUGGED, 79)
        val times = listOf(0L, 120L, 180L, 360L, 480L, 600L, 720L, 780L)
        val statuses =
            listOf(charging, charging, paused, charging, paused, charging, BatteryInfo.STATUS_DISCHARGING, paused)
        val currents = listOf(320_000L, 7_500L, -6_000L, 6_562L, 0L, null, -90_000L, 0L)
        var label: String? = null
        times.forEachIndexed { index, seconds ->
            if (recreate && index == 3) live = ServiceSession()
            if (index > 0) ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds - times[index - 1]))
            val snapshot = live.observe(
                seconds + 1,
                if (index == 6) 0 else ac,
                statuses[index],
                if (index == 0) 79 else 80,
                currents[index],
            )
            val state = MonitoringUiState(MonitoringAvailability.LIVE, snapshot)
            val model = currentStateModel(state)
            val duration = model.duration(snapshot.observedAtMillis, (seconds + 1) * 1000)
            assertEquals(statuses[index], snapshot.status)
            assertEquals(if (index == 0) 0 else 1, alarms)
            if (index == 6) {
                assertNull(snapshot.connectionStartElapsedMillis)
                assertNull(model.reachedDeviceLimit)
                assertEquals(TargetSource.DEFAULT, snapshot.resolvedChargingTarget?.source)
                assertFalse(live.info.chargingOrFull)
            } else {
                assertEquals(CurrentDurationKind.CONNECTED, duration?.kind)
                assertEquals(if (index == 7) 80 else 79, duration?.startPercent)
                assertEquals(if (index == 7) 0L else seconds * 1000, duration?.millis)
                assertEquals(TargetSource.DEVICE, snapshot.resolvedChargingTarget?.source)
                assertEquals(index != 0, snapshot.configuredPrediction.targetReached)
                assertEquals(index == 0, model.showChargingIndicator)
                assertEquals(index == 0, live.info.showChargingIndicator(true, includeFull = true))
                assertTrue(live.info.chargingOrFull)
                if (index != 0) {
                    assertEquals(CurrentCondition.TARGET_REACHED, model.condition)
                    assertEquals(80, model.reachedDeviceLimit)
                    val full = currentStateModel(state, showingFullRange = true)
                    assertTrue(full.showingFullRange)
                    assertEquals(100, full.targetPercent)
                    val text = DisplayStrings.statusWithoutEstimate(live.info)
                    if (index == 1) label = text
                    assertEquals(label, text)
                }
                if (index in 2..5) {
                    assertEquals(80, snapshot.lastPercent)
                    assertEquals((seconds + 1) * 1000, snapshot.lastStatusElapsedMillis)
                }
            }
        }
        assertEquals(9, posts)
    }

    @Test
    fun aDropBelowTheLimitEndsTheReachedLabelWithoutEndingTheConnection() {
        live.observe(0, 0, BatteryInfo.STATUS_DISCHARGING, 79)
        val levels = listOf(79, 80, 80, 80, 79)
        for ((i, level) in levels.withIndex()) {
            val status = if (i == 2 || i == 4) paused else charging
            val sample = live.observe(i + 1L, ac, status, level)
            val model = currentStateModel(MonitoringUiState(MonitoringAvailability.LIVE, sample))
            assertEquals(if (level == 80) 80 else null, model.reachedDeviceLimit)
            assertEquals(i == 0, model.showChargingIndicator)
            assertEquals(1_000L, sample.connectionStartElapsedMillis)
            assertEquals(79, sample.connectionStartPercent)
        }
        assertNull(live.observe(6, 0, BatteryInfo.STATUS_DISCHARGING, 79).connectionStartElapsedMillis)
        assertEquals(7_000L, live.observe(7, ac, charging, 79).connectionStartElapsedMillis)
        assertEquals(1, alarms)
    }

    @Test
    fun aHotProfileOverridesAnEstimateAndReleasesAQueuedSample() {
        val (_, acquired) = startRevalidation()
        enqueue(
            heldIntent(charging).putExtra(BatteryManager.EXTRA_CHARGING_STATUS, AndroidChargingProfile.TOO_HOT.code),
        )
        assertEquals(listOf(null), acquired)
        live.info.load(
            heldIntent(charging).putExtra(BatteryManager.EXTRA_CHARGING_STATUS, AndroidChargingProfile.TOO_HOT.code),
        )
        live.info.prediction.whatHappened = BatteryInfo.Prediction.UNTIL_CHARGED
        live.set("res", app.resources)
        live.set("settings", prefs)
        val line = live.service.javaClass.getDeclaredMethod("predictionLine", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(live.service, false)
        assertEquals(DisplayStrings.statusWithoutEstimate(live.info), line)
    }

    @Test
    fun chargingOnlyLiveUpdateDoesNotSwitchChannelsAtTheDeviceLimit() {
        for ((index, status) in listOf(charging, paused, charging, paused, charging).withIndex()) {
            live.observe(index.toLong(), ac, status)
            for (mode in listOf("always", "never", "charging")) {
                assertEquals(mode != "never", shouldRequestLiveUpdate(true, true, mode, live.info.chargingOrFull))
            }
            assertFalse(live.info.showChargingIndicator(true))
            assertFalse(live.info.showChargingIndicator(true, includeFull = true))
        }
        assertEquals(1, posts)
        assertEquals(4, callbacks)
        live.observe(5, ac, paused, current = 4_000_000)
        live.observe(6, ac, charging, current = -3_000_000)
        assertEquals(3, posts)
        assertEquals(4, callbacks)
        live.observe(7, BatteryInfo.PLUGGED_USB, paused)
        assertEquals(4, posts)
        assertEquals(8, callbacks)
    }

    @Test
    fun duplicateAcquisitionDoesNotStartANewStatus() {
        live.observe(1, ac, charging, 79)
        assertFalse(live.changed())
        val initial = prefs.all
        live.observe(1, ac, charging, 79)
        assertEquals(initial, prefs.all)
        assertEquals(4, callbacks)
    }

    @Test
    fun firstObservationClockJumpsAndUnknownSourcesDoNotInventConnections() {
        val first = live.observe(20, ac, charging, 79)
        assertTrue(first.connectionObservedOnly)
        assertNull(live.observe(40, BatteryInfo.PLUGGED_UNKNOWN, charging).connectionStartElapsedMillis)
        val usb = live.observe(60, BatteryInfo.PLUGGED_USB, charging, wall = 1L)
        assertEquals(first.connectionStartElapsedMillis, usb.connectionStartElapsedMillis)
        assertEquals(first.lastStatusElapsedMillis, usb.lastStatusElapsedMillis)
        val wireless = live.observe(70, BatteryInfo.PLUGGED_WIRELESS, paused, wall = 5_000_000L)
        assertEquals(first.connectionStartElapsedMillis, wireless.connectionStartElapsedMillis)
        assertEquals(79, wireless.connectionStartPercent)
        assertEquals(80, wireless.lastPercent)
        assertEquals(70_000L, wireless.lastStatusElapsedMillis)
    }

    private fun saveLegacyUnplug(wall: Long = 1_030_000L) {
        prefs.edit {
            clear()
            putLong(BatteryInfo.KEY_LAST_STATUS_CTM, wall)
            putInt(BatteryInfo.KEY_LAST_STATUS, BatteryInfo.STATUS_UNPLUGGED)
            putInt(BatteryInfo.KEY_LAST_PLUGGED, BatteryInfo.PLUGGED_UNPLUGGED)
            putInt(BatteryInfo.KEY_LAST_PERCENT, 87)
            putInt("history_sample_boot", 1)
            putLong("history_sample_elapsed", 90_000L)
        }
    }

    @Test
    fun upgradePreservesUnplugTimeAndStartingLevelAcrossServiceRecreation() {
        saveLegacyUnplug()
        val upgraded = live.observe(150, 0, BatteryInfo.STATUS_UNPLUGGED, 82)
        assertEquals(30_000L, upgraded.lastStatusElapsedMillis)
        assertEquals(1_030_000L, upgraded.lastStatusTimeMillis)
        assertEquals(87, upgraded.lastPercent)
        assertFalse(upgraded.statusObservedOnly)
        assertTrue(live.notificationLine.contains(DisplayStrings.formatTime(app, Date(1_030_000L))))
        assertFalse(live.changed())

        val restarted = ServiceSession().observe(180, 0, BatteryInfo.STATUS_UNPLUGGED, 81, wall = 10L)
        assertEquals(upgraded.lastStatusElapsedMillis, restarted.lastStatusElapsedMillis)
        assertFalse(restarted.statusObservedOnly)
        assertEquals(87, restarted.lastPercent)
    }

    @Test
    fun unverifiedStartStaysAnObservationUntilTheNextRealUnplug() {
        val initial = live.observe(150, 0, BatteryInfo.STATUS_UNPLUGGED)
        assertTrue(initial.statusObservedOnly)
        assertFalse(live.notificationLine.contains(DisplayStrings.formatTime(app, Date(1_150_000L))))
        live = ServiceSession()
        val resumed = live.observe(270, 0, BatteryInfo.STATUS_UNPLUGGED)
        val state = currentStateModel(MonitoringUiState(MonitoringAvailability.LIVE, resumed))
        val duration = state.duration(resumed.observedAtMillis, 270_000L)
        assertEquals(CurrentDurationKind.OBSERVED, duration?.kind)
        assertEquals(120_000L, duration?.millis)
        val observed = DurationFormatter.formatShort(app.resources, 2, LongDurationFormat.fromPreference(null))
        assertTrue(live.notificationLine.contains(observed))
        assertFalse(live.notificationLine.contains(DisplayStrings.formatTime(app, Date(1_150_000L))))

        live.observe(290, ac, charging)
        val unplugged = live.observe(300, 0, BatteryInfo.STATUS_UNPLUGGED)
        assertFalse(unplugged.statusObservedOnly)
        assertEquals(300_000L, unplugged.lastStatusElapsedMillis)
        assertTrue(live.notificationLine.contains(DisplayStrings.formatTime(app, Date(1_300_000L))))
        val restarted = ServiceSession().observe(360, 0, BatteryInfo.STATUS_UNPLUGGED)
        assertFalse(restarted.statusObservedOnly)
        assertEquals(300_000L, restarted.lastStatusElapsedMillis)
    }

    @Test
    fun missingPowerSourceDoesNotEstablishAnUnplugTime() {
        live.observe(100, BatteryInfo.PLUGGED_UNKNOWN, BatteryInfo.STATUS_UNKNOWN)
        val unplugged = live.observe(150, 0, BatteryInfo.STATUS_UNPLUGGED)
        assertTrue(unplugged.statusObservedOnly)
        assertFalse(live.notificationLine.contains(DisplayStrings.formatTime(app, Date(1_150_000L))))
    }

    private fun saved224Session() {
        saveLegacyUnplug(wall = 1_180_000L)
        prefs.edit {
            putInt("battery_session_boot", 1)
            putLong(BatteryInfo.KEY_STATUS_ELAPSED, 180_000L)
            putInt(BatteryInfo.KEY_LAST_PERCENT, 86)
            putLong("history_sample_elapsed", 300_000L)
        }
    }

    private fun prepareHistory(plugged: Int = 0, seconds: Long = 310L): Boolean {
        live.set("historyBootCount", live.boot)
        live.set("mHandler", Handler(Looper.getMainLooper()))
        val intent = Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
        val elapsed = seconds * 1000
        val reading = live.service.PendingBatteryUpdate(intent, BatteryMeasurementTime(1_000_000L + elapsed, elapsed))
        return live.service.prepareUnplugRecovery(reading)
    }

    private fun withUnplugHistory(seconds: Long = 310L, check: () -> Unit) {
        val database = LogDatabase(app)
        try {
            val records = listOf(
                LogRecord(LogDatabase.encodeStatus(charging, ac, LogDatabase.STATUS_NEW), 87, 1_010_000L, null, null),
                LogRecord(LogDatabase.encodeStatus(0, 0, LogDatabase.STATUS_NEW), 87, 1_060_000L, null, null),
                LogRecord(LogDatabase.encodeStatus(0, 0, LogDatabase.STATUS_OLD), 86, 1_180_000L, null, null),
                LogRecord(LogDatabase.encodeStatus(0, 0, LogDatabase.STATUS_SAMPLE), 86, 1_300_000L, null, null),
            )
            database.replaceAllLogs(records)
            live.set("logDb", database)
            assertTrue(prepareHistory(seconds = seconds))
            BatteryInfoService.monitoringPersistence.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            check()
            assertEquals(records, database.readLogRecords { it.toList() })
        } finally {
            database.close()
        }
    }

    @Test
    fun historyRepairsTheVersion224UpdateTimeAndLevelBeforeTheFirstNotification() {
        saved224Session()
        withUnplugHistory {
            val restored = live.observe(310, 0, BatteryInfo.STATUS_UNPLUGGED, 85)
            assertEquals(1_060_000L, restored.lastStatusTimeMillis)
            assertEquals(60_000L, restored.lastStatusElapsedMillis)
            assertEquals(87, restored.lastPercent)
            assertFalse(restored.statusObservedOnly)
            assertFalse(live.changed())
            assertTrue(live.notificationLine.contains(DisplayStrings.formatTime(app, Date(1_060_000L))))
            val model = currentStateModel(MonitoringUiState(MonitoringAvailability.LIVE, restored))
            val duration = model.duration(restored.observedAtMillis, 310_000L)
            assertEquals(CurrentDurationKind.UNPLUGGED, duration?.kind)
            assertEquals(87, duration?.startPercent)
            assertEquals(250_000L, duration?.millis)
        }
        live = ServiceSession()
        assertFalse(prepareHistory())
        val restarted = live.observe(320, 0, BatteryInfo.STATUS_UNPLUGGED, 85, wall = 10L)
        assertEquals(60_000L, restarted.lastStatusElapsedMillis)
        assertEquals(87, restarted.lastPercent)
        assertFalse(restarted.statusObservedOnly)
    }

    @Test
    fun version224RecoveryKeepsTheOriginalUnplugAfterHoursWithoutANewSample() {
        saved224Session()
        val wake = 300L + 8 * 60 * 60
        withUnplugHistory(wake) {
            val restored = live.observe(wake, 0, BatteryInfo.STATUS_UNPLUGGED, 82)
            assertFalse(restored.statusObservedOnly)
            assertEquals(1_060_000L, restored.lastStatusTimeMillis)
            assertEquals(60_000L, restored.lastStatusElapsedMillis)
            assertEquals(87, restored.lastPercent)
        }
    }

    @Test
    fun historyCanSupplyAMissingStartButCannotOverrideANewConnection() {
        saved224Session()
        prefs.edit {
            remove(BatteryInfo.KEY_LAST_STATUS_CTM)
            remove(BatteryInfo.KEY_LAST_PERCENT)
        }
        withUnplugHistory {
            val restored = live.observe(310, 0, BatteryInfo.STATUS_UNPLUGGED, 85)
            assertEquals(60_000L, restored.lastStatusElapsedMillis)
            assertEquals(87, restored.lastPercent)
            val connected = live.observe(315, ac, charging, 85)
            assertEquals(315_000L, connected.connectionStartElapsedMillis)
            val next = live.observe(317, 0, BatteryInfo.STATUS_UNPLUGGED, 86)
            assertEquals(317_000L, next.lastStatusElapsedMillis)
            assertEquals(86, next.lastPercent)
        }
    }

    @Test
    fun historyCannotBeReusedForALaterReadingIfTheInitialAcquisitionFailed() {
        saved224Session()
        withUnplugHistory {
            val later = live.observe(400, 0, BatteryInfo.STATUS_UNPLUGGED, 85)
            assertTrue(later.statusObservedOnly)
            assertEquals(180_000L, later.lastStatusElapsedMillis)
            assertEquals(86, later.lastPercent)
        }
    }

    @Test
    fun recoveryRequiresLoggingAnUnpluggedReadingAndTheSameBootWithoutAStop() {
        saved224Session()
        assertFalse(prepareHistory(ac))
        prefs.edit { putBoolean(SettingsContract.KEY_ENABLE_LOGGING, false) }
        assertFalse(prepareHistory())
        prefs.edit { putBoolean(SettingsContract.KEY_ENABLE_LOGGING, true) }
        live = ServiceSession(boot = 2)
        assertFalse(prepareHistory())
        live = ServiceSession()
        prefs.edit { remove("battery_session_boot") }
        assertFalse(prepareHistory())
        live = ServiceSession()
        BatterySessions().stop(prefs)
        assertFalse(prepareHistory())
    }

    @Test
    fun version224StartWithoutTransitionEvidenceIsALowerBound() {
        saveLegacyUnplug()
        prefs.edit {
            putInt("battery_session_boot", 1)
            putLong(BatteryInfo.KEY_STATUS_ELAPSED, 30_000L)
        }
        val resumed = live.observe(150, 0, BatteryInfo.STATUS_UNPLUGGED)
        assertTrue(resumed.statusObservedOnly)
        assertEquals(30_000L, resumed.lastStatusElapsedMillis)
        assertFalse(live.notificationLine.contains(DisplayStrings.formatTime(app, Date(1_030_000L))))
    }

    @Test
    fun legacyTimeRequiresAnUninterruptedBootAndMatchingValidStatus() {
        fun checkRejected(boot: Int = 1) {
            val sample = ServiceSession(boot).observe(150, 0, BatteryInfo.STATUS_UNPLUGGED)
            assertTrue(sample.statusObservedOnly)
            assertEquals(150_000L, sample.lastStatusElapsedMillis)
            assertEquals(80, sample.lastPercent)
        }

        for (wall in listOf(999_999L, 1_150_001L, 1_100_000L)) {
            saveLegacyUnplug(wall)
            checkRejected()
        }
        saveLegacyUnplug()
        checkRejected(boot = 2)
        saveLegacyUnplug()
        checkRejected(boot = -1)
        saveLegacyUnplug()
        prefs.edit { remove("history_sample_boot") }
        checkRejected()
        saveLegacyUnplug()
        prefs.edit { putInt(BatteryInfo.KEY_LAST_PERCENT, -1) }
        checkRejected()
        saveLegacyUnplug()
        prefs.edit { putInt(BatteryInfo.KEY_LAST_STATUS, charging) }
        checkRejected()
        saveLegacyUnplug()
        prefs.edit { putInt(BatteryInfo.KEY_LAST_PLUGGED, ac) }
        checkRejected()
        saveLegacyUnplug()
        prefs.edit { putInt(BatteryInfoService.KEY_PREVIOUS_CHARGE, 40) }
        checkRejected()
        saveLegacyUnplug()
        BatterySessions().stop(prefs)
        checkRejected()
    }

    @Test
    fun legacyAndInvalidPersistenceCannotCrossRebootsOrExplicitStops() {
        prefs.edit {
            putInt(BatteryInfo.KEY_LAST_PERCENT, 10)
            putLong(BatteryInfo.KEY_LAST_STATUS_CTM, Long.MAX_VALUE)
        }
        assertTrue(live.observe(1, ac, charging).connectionObservedOnly)
        prefs.edit { putLong("connection_start_elapsed", Long.MAX_VALUE) }
        assertEquals(2_000L, ServiceSession().observe(2, ac, charging).connectionStartElapsedMillis)
        prefs.edit { putInt("connection_start_percent", -1) }
        assertEquals(3_000L, ServiceSession().observe(3, ac, charging).connectionStartElapsedMillis)
        assertEquals(4_000L, ServiceSession(boot = 2).observe(4, ac, paused).connectionStartElapsedMillis)
        BatterySessions().stop(prefs)
        assertEquals(5_000L, ServiceSession(boot = 2).observe(5, ac, paused).connectionStartElapsedMillis)
        assertEquals(6_000L, ServiceSession(boot = -1).observe(6, ac, charging).connectionStartElapsedMillis)
    }
}
