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
*/
package codes.swistak.batterymonitor.monitoring

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.AlarmConfiguration
import codes.swistak.batterymonitor.alarms.AlarmDatabase
import codes.swistak.batterymonitor.alarms.AlarmSnapshot
import codes.swistak.batterymonitor.alarms.AlarmSoundSettings
import codes.swistak.batterymonitor.alarms.AlarmVolumeCategory
import codes.swistak.batterymonitor.app.BatteryInfoActivity
import codes.swistak.batterymonitor.app.StartupDialogViewModel
import codes.swistak.batterymonitor.common.DisplayStrings
import codes.swistak.batterymonitor.logs.BatteryHistorySampler
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.logs.historyQuery
import codes.swistak.batterymonitor.monitoring.charginglimit.ResolvedTarget
import codes.swistak.batterymonitor.monitoring.charginglimit.TargetSource
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBaseline
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorSample
import codes.swistak.batterymonitor.monitoring.presentation.CurrentDemand
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.SettingsSnapshot
import codes.swistak.batterymonitor.ui.navigation.SectionNavigator
import codes.swistak.batterymonitor.ui.navigation.SectionOwner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

class MonitoringRegressionInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var context: Context
    private lateinit var directory: File
    private lateinit var service: BatteryInfoService
    private lateinit var database: LogDatabase
    private val settings get() = context.getSharedPreferences(SettingsContract.SETTINGS_FILE, 0)
    private val servicePreferences
        get() = context.getSharedPreferences(SettingsContract.SP_SERVICE_FILE, 0)

    @Before
    fun setUp() {
        val target = instrumentation.targetContext
        directory = File(target.cacheDir, "monitoring-regression-${System.nanoTime()}")
        assertTrue(directory.mkdirs())
        context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                target.getSharedPreferences("${directory.name}-$name", mode)

            override fun getDatabasePath(name: String): File = File(directory, name)
            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
            ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)

            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?,
            ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(
                getDatabasePath(name).path,
                factory,
                errorHandler,
            )
        }
        database = LogDatabase(context)
        service = BatteryInfoService()
        service.readHistoryPowerMonitorBatch = { null }
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(service, context)
        set("settings", settings)
        set("spService", servicePreferences)
        set("spsEditor", servicePreferences.edit())
        set("res", context.resources)
        set("logDb", database)
        set("historySampler", BatteryHistorySampler())
        set("monitoredCurrent", BatteryCurrentReading(-123_000L, "fixture"))
        set("now", 1_000L)
        set(
            "info",
            BatteryInfo().apply {
                percent = 47
                temperature = 315
                voltage = 3_920
                remainingChargeUah = 2_100_000L
                health = BatteryInfo.HEALTH_GOOD
                lastStatusCtm = 100L
            },
        )
        DisplayStrings.setResources(context.resources)
        assertTrue(settings.edit().putString(SettingsContract.KEY_MAX_LOG_AGE, "-1").commit())
    }

    @After
    fun tearDown() {
        (field("currentAcquisition") as CurrentAcquisition).close()
        (field("currentWorker") as ExecutorService).shutdownNow()
        instrumentation.runOnMainSync {
            (field("mHandler") as Handler).removeCallbacks(field("currentTick") as Runnable)
        }
        (field("historyMaintenance") as ExecutorService).shutdownNow()
        database.close()
        for (name in listOf(
            SettingsContract.SETTINGS_FILE,
            SettingsContract.SP_SERVICE_FILE,
            SettingsContract.SP_MAIN_FILE,
        )) {
            assertTrue(context.getSharedPreferences(name, 0).edit().clear().commit())
        }
        assertTrue(directory.deleteRecursively())
    }

    @Test
    fun explicit_stop_remains_authoritative_after_reopening_storage_despite_legacy_running_state() {
        assertTrue(settings.edit().putString(SettingsContract.KEY_AUTOSTART, "always").commit())
        assertTrue(
            servicePreferences.edit().putBoolean(BatteryInfoService.KEY_SERVICE_DESIRED, true).commit(),
        )
        assertTrue(MonitoringDesiredState.write(context, desired = false))
        val reopened = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        assertFalse(MonitoringDesiredState.read(reopened))
        assertFalse(
            shouldStartMonitoringAfterSystemEvent(
                Intent.ACTION_MY_PACKAGE_REPLACED,
                "always",
                MonitoringDesiredState.read(reopened),
            ),
        )
        assertTrue(MonitoringDesiredState.write(reopened, desired = true))
        assertTrue(MonitoringDesiredState.read(context))
    }

    @Test
    fun first_observation_after_restart_does_not_duplicate_a_disconnect_when_the_level_changed() {
        val fields = mapOf("scale" to 100, "plugged" to 0, "status" to 3)
        val info = field("info") as BatteryInfo
        instrumentation.runOnMainSync {
            enqueueHistory(fields + ("level" to 47), 500L)
            set("now", 2_000L)
            info.percent = 46
            enqueueHistory(fields + ("level" to 46), 1_500L)
        }
        BatteryInfoService.monitoringPersistence.submit {}.get(5, TimeUnit.SECONDS)
        val statuses = database.readLogRecords { rows -> rows.map { LogDatabase.decodeStatus(it.status)[2] }.toList() }
        assertEquals(listOf(LogDatabase.STATUS_NEW, LogDatabase.STATUS_OLD), statuses)
    }

    @Test
    fun service_history_path_enqueues_in_order_while_storage_is_busy() {
        val fields = mapOf(
            "level" to 47,
            "scale" to 100,
            "plugged" to 0,
            "status" to 3,
            "temperature" to 315,
            "voltage" to 3_920,
        )
        val worker = BatteryInfoService.monitoringPersistence
        val releaseStorage = CountDownLatch(1)
        worker.execute { releaseStorage.await(10, TimeUnit.SECONDS) }
        try {
            instrumentation.runOnMainSync {
                val origin = SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER_AUTO
                val multiplier = SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER
                settings.edit().putString(multiplier, "1").putBoolean(origin, true).apply()
                enqueueHistory(fields, 500L)
                set("now", 121_000L)
                settings.edit().putString(multiplier, "-10").putBoolean(origin, false).apply()
                set("monitoredCurrent", BatteryCurrentReading(-123_000L, "other"))
                enqueueHistory(fields, 120_500L)
                call("recordServiceHeartbeat")
            }
            (field("currentWorker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            val stalled = MonitoringHealthStore.read(context)
            assertTrue(stalled.serviceHeartbeatElapsedTime > 0L)
            assertEquals(0L, stalled.databaseHeartbeatElapsedTime)
        } finally {
            releaseStorage.countDown()
        }
        worker.submit {}.get(5, TimeUnit.SECONDS)
        database.close()
        database = LogDatabase(context)
        val expected = listOf(
            LogRecord(0, 47, 1_000L, 315, 3_920, -123_000L, 2_100_000L)
                .copy(currentSource = "fixture", currentMultiplier = 1, currentMultiplierAutomatic = true),
            LogRecord(200, 47, 121_000L, 315, 3_920, -123_000L, 2_100_000L)
                .copy(currentSource = "other", currentMultiplier = -10, currentMultiplierAutomatic = false),
        )
        val actual = database.readHistory(historyQuery(HistoryRangeState(0, Long.MAX_VALUE))) { rows ->
            rows.map { it.record }.toList()
        }
        assertEquals(expected, actual)
        assertTrue(MonitoringHealthStore.read(context).databaseHeartbeatElapsedTime > 0L)
    }

    @Test
    @SdkSuppress(minSdkVersion = 35)
    fun history_samples_eligible_rows_with_or_without_a_live_baseline() {
        val channel = PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "CPU test rail")
        val fields = mapOf("level" to 47, "scale" to 100, "plugged" to 0, "status" to 3)
        val worker = BatteryInfoService.monitoringPersistence
        fun batch(energy: Long, elapsed: Long) =
            PowerMonitorBatch(listOf(PowerMonitorSample(channel, energy, elapsed)), 10_000, 30_000)

        fun log(elapsed: Long) {
            set("now", elapsed + 1_000)
            enqueueHistory(fields, elapsed)
            worker.submit {}.get(5, TimeUnit.SECONDS)
        }

        for (openDiagnostics in listOf(false, true)) {
            database.deleteHistory(null)
            set("historySampler", BatteryHistorySampler())
            var platformRead = batch(0, 100)
            var historyReads = 0
            service.readHistoryPowerMonitorBatch = {
                assertFalse(Looper.myLooper() == Looper.getMainLooper())
                historyReads++
                platformRead
            }

            log(0)
            if (openDiagnostics) {
                val live = PowerMonitorBaseline()
                live.commit(live.preview(platformRead))
                live.commit(live.preview(batch(180_000, 1_600)))
            }
            log(5_000)
            assertEquals(1, historyReads)

            assertTrue(
                settings.edit().putBoolean(SettingsContract.KEY_ENABLE_LOGGING, false).commit(),
            )
            log(120_000)
            assertEquals(1, historyReads)
            assertEquals(1, database.readLogRecords { it.count() })
            assertTrue(
                settings.edit().putBoolean(SettingsContract.KEY_ENABLE_LOGGING, true).commit(),
            )

            platformRead = batch(240_000, 2_100)
            log(120_000)
            log(240_000)
            assertEquals(3, historyReads)
            val rows = database.readLogRecords { it.toList() }
            assertEquals(3, rows.size)
            val first = rows[0].powerMonitors.single()
            val second = rows[1].powerMonitors.single()
            assertEquals(first.segment, second.segment)
            assertEquals(2_000L, second.intervalMillis)
            assertEquals(120.0, requireNotNull(second.averagePowerMilliwatts), 0.0)
            assertEquals(22_100L, second.sourceTimeMillis)
            assertTrue(rows[2].powerMonitors.isEmpty())
        }
    }

    @Test
    fun failed_history_write_keeps_the_service_heartbeat_and_success_updates_database_health() {
        val fields = mapOf("level" to 47, "scale" to 100, "plugged" to 0, "status" to 3)
        val worker = BatteryInfoService.monitoringPersistence
        context.openOrCreateDatabase("logs.db", Context.MODE_PRIVATE, null).use { sqlite ->
            sqlite.execSQL(
                "CREATE TRIGGER fail_observation BEFORE INSERT ON logs " +
                    "BEGIN SELECT RAISE(ABORT, 'synthetic monitoring failure'); END",
            )
            enqueueHistory(fields, 500L)
            call("recordServiceHeartbeat")
            (field("currentWorker") as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
            worker.submit {}.get(5, TimeUnit.SECONDS)

            val failed = MonitoringHealthStore.read(context)
            assertTrue(failed.serviceHeartbeatElapsedTime > 0L)
            assertEquals(0L, failed.databaseHeartbeatElapsedTime)

            sqlite.execSQL("DROP TRIGGER fail_observation")
            set("now", 121_000L)
            enqueueHistory(fields, 120_500L)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(MonitoringHealthStore.read(context).databaseHeartbeatElapsedTime > 0L)
        }
    }

    private fun enqueueHistory(fields: Map<String, Int>, elapsed: Long) {
        BatteryInfoService::class.java.getDeclaredMethod(
            "recordHistory",
            Map::class.java,
            Long::class.javaPrimitiveType,
            String::class.java,
            Long::class.javaObjectType,
        ).apply { isAccessible = true }.invoke(service, fields, elapsed, null, null)
    }

    @Test
    fun ordinary_notification_has_vital_details_even_when_live_update_details_are_disabled() {
        val prepare = BatteryInfoService::class.java.getDeclaredMethod(
            "prepareNotification",
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        assertTrue(
            settings.edit().putString(SettingsContract.KEY_TEMPERATURE_UNIT, "celsius")
                .putBoolean(SettingsContract.KEY_EXPANDED_NOTIFICATION_DETAILS, true)
                .putBoolean(SettingsContract.KEY_EXPANDED_LIVE_UPDATE_DETAILS, false).commit(),
        )
        val notification = prepare.invoke(service, false) as Notification
        assertEquals(NotificationChannels.CHAN_ID_MAIN, notification.channelId)
        val expanded = notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue("Fallback notification lost its details: $expanded", expanded.isNotBlank())
        assertTrue(
            "Fallback details lost the actual temperature: $expanded",
            expanded.contains(DisplayStrings.formatTemp(315, false)),
        )
        assertTrue(
            "Fallback details lost the actual voltage: $expanded",
            expanded.contains(DisplayStrings.formatVoltage(3_920)),
        )
        assertTrue(
            settings.edit().putBoolean(SettingsContract.KEY_EXPANDED_NOTIFICATION_DETAILS, false).commit(),
        )
        assertFalse(
            (
                prepare.invoke(
                    service,
                    false,
                ) as Notification
                ).extras.containsKey(Notification.EXTRA_BIG_TEXT),
        )
    }

    @Test
    @SdkSuppress(minSdkVersion = 36)
    fun device_limit_keeps_main_companion_and_live_chip_stable_while_showing_the_raw_status_duration() {
        val prepare = BatteryInfoService::class.java.getDeclaredMethod(
            "prepareNotification",
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val battery = field("info") as BatteryInfo
        battery.percent = 80
        battery.plugged = BatteryInfo.PLUGGED_USB
        battery.resolvedChargingTarget = ResolvedTarget(80, TargetSource.DEVICE)
        battery.prediction.markTargetReached(80)
        assertTrue(
            settings.edit().putString(SettingsContract.KEY_TOP_LINE, "remaining")
                .putString(SettingsContract.KEY_BOTTOM_LINE, "since")
                .putBoolean(SettingsContract.KEY_CHIP_INDICATE_CHARGING, true)
                .putBoolean(SettingsContract.KEY_INDICATE_CHARGING, true).commit(),
        )
        val held = listOf(BatteryInfo.STATUS_CHARGING, BatteryInfo.STATUS_NOT_CHARGING).map { status ->
            battery.status = status
            val main = prepare.invoke(service, false) as Notification
            val live = prepare.invoke(service, true) as Notification
            val companion = call("prepareCompanionMainNotification") as Notification
            for (notification in listOf(main, live, companion)) {
                assertEquals(
                    context.getString(R.string.current_target_reached, 80),
                    notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
                )
                val since = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
                assertTrue(context.getString(R.string.time_since_status_change) in since)
            }
            assertEquals(status, battery.status)
            assertEquals(main.smallIcon.resId, companion.smallIcon.resId)
            assertEquals(false, call("shouldShowChipChargingIndicator"))
            main.smallIcon.resId to live.shortCriticalText.toString()
        }
        assertEquals(held.first(), held.last())
        battery.status = BatteryInfo.STATUS_CHARGING
        battery.resolvedChargingTarget = ResolvedTarget(80, TargetSource.CUSTOM)
        assertEquals(true, call("shouldShowChipChargingIndicator"))
        assertTrue(settings.edit().putBoolean(SettingsContract.KEY_CHIP_INDICATE_CHARGING, false).commit())
        assertEquals(false, call("shouldShowChipChargingIndicator"))
    }

    @Test
    fun main_notifications_prefer_the_configured_small_icon_and_live_updates_keep_the_brand_icon() {
        val prepare = BatteryInfoService::class.java.getDeclaredMethod(
            "prepareNotification",
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        for ((content, expectedIcon) in listOf(
            "percentage" to R.drawable.plain_percentage047,
            "temperature" to R.drawable.plain_temp032,
        )) {
            assertTrue(
                settings.edit().putString(SettingsContract.KEY_ICON_CONTENT, content)
                    .putString(SettingsContract.KEY_TEMPERATURE_UNIT, "celsius")
                    .putBoolean(SettingsContract.KEY_SHOW_ICON_UNIT, true).commit(),
            )

            val standalone = prepare.invoke(service, false) as Notification
            assertTrue(standalone.extras.getBoolean(Notification.EXTRA_PREFER_SMALL_ICON))
            assertEquals(expectedIcon, standalone.smallIcon.resId)

            val liveUpdate = prepare.invoke(service, true) as Notification
            val companion = call("prepareCompanionMainNotification") as Notification
            assertTrue(companion.extras.getBoolean(Notification.EXTRA_PREFER_SMALL_ICON))
            assertEquals(expectedIcon, companion.smallIcon.resId)
            assertFalse(liveUpdate.extras.containsKey(Notification.EXTRA_PREFER_SMALL_ICON))
            assertEquals(R.drawable.ic_notification_brand, liveUpdate.smallIcon.resId)
        }
    }

    @Test
    fun selected_power_uses_the_battery_reading_in_notifications_and_the_live_update_chip() {
        set("vitalSignsContent", setOf(SettingsContract.VITAL_SIGN_POWER))
        assertTrue(
            settings.edit().putStringSet(
                SettingsContract.KEY_CHIP_CONTENT,
                setOf(SettingsContract.CHIP_CONTENT_POWER),
            ).putBoolean(SettingsContract.KEY_CHIP_INDICATE_CHARGING, false)
                .putBoolean(SettingsContract.KEY_EXPANDED_LIVE_UPDATE_DETAILS, true).commit(),
        )
        call("configureChipContent")
        val prepare = BatteryInfoService::class.java.getDeclaredMethod(
            "prepareNotification",
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val locale = context.resources.configuration.locales[0]
        val watts = 3.92 * BatteryCurrent.scaleMicroAmps(-123_000L) / 1000
        val reading = BatteryCurrent.formatWatts(watts, locale)
        val labeled = context.getString(
            R.string.pref_expanded_notification_format,
            context.getString(R.string.battery_power),
            reading,
        )
        for (live in listOf(false, true)) {
            if (live && Build.VERSION.SDK_INT < 36) continue
            val notification = prepare.invoke(service, live) as Notification
            assertEquals(
                reading,
                notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
            )
            assertTrue(
                labeled in notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().lines(),
            )
            @Suppress("KotlinConstantConditions")
            if (live && Build.VERSION.SDK_INT >= 36) {
                assertEquals(
                    BatteryCurrent.formatWatts(watts, locale, compact = true),
                    notification.shortCriticalText,
                )
            }
        }

        (field("info") as BatteryInfo).voltage = null
        assertEquals("", call("vitalStatsLine"))
        assertEquals("—", call("chipContentText"))
    }

    @Test
    fun alarm_notification_action_opens_current_state_from_the_alarms_screen() {
        val target = instrumentation.targetContext
        val mainPreferences = target.getSharedPreferences(SettingsContract.SP_MAIN_FILE, 0)
        val targetSettings = target.getSharedPreferences(SettingsContract.SETTINGS_FILE, 0)
        val mainBefore = SettingsSnapshot.capture(mainPreferences)
        val settingsBefore = SettingsSnapshot.capture(targetSettings)
        val desiredBefore = MonitoringDesiredState.read(target)
        val current = PendingIntent.getActivity(
            target,
            9_130,
            Intent(
                target,
                BatteryInfoActivity::class.java,
            ).putExtra(BatteryInfoService.EXTRA_CURRENT_INFO, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val alarms = PendingIntent.getActivity(
            target,
            9_131,
            Intent(
                target,
                BatteryInfoActivity::class.java,
            ).putExtra(BatteryInfoService.EXTRA_EDIT_ALARMS, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        set("currentInfoPendingIntent", current)
        set("alarmsPendingIntent", alarms)
        val notificationManager = target.getSystemService(NotificationManager::class.java)
        val channel = "alarm-navigation-${directory.name}"
        val alarmDatabase = AlarmDatabase(context)
        set("alarms", alarmDatabase)
        var activity: BatteryInfoActivity? = null
        try {
            assertTrue(MonitoringDesiredState.write(target, desired = false))
            target.stopService(Intent(target, BatteryInfoService::class.java))
            if (Build.VERSION.SDK_INT >= 33 && !notificationManager.areNotificationsEnabled()) {
                instrumentation.uiAutomation.grantRuntimePermission(
                    target.packageName,
                    Manifest.permission.POST_NOTIFICATIONS,
                )
            }
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    channel,
                    channel,
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                    setSound(null, attributes)
                },
            )
            val version = PackageInfoCompat.getLongVersionCode(
                target.packageManager.getPackageInfo(target.packageName, 0),
            )
            assertTrue(
                mainPreferences.edit().putBoolean(SettingsContract.KEY_FIRST_RUN, false)
                    .putBoolean(SettingsContract.KEY_MIGRATED_SERVICE_DESIRED, true)
                    .putLong(StartupDialogViewModel.KEY_ACKNOWLEDGED_VERSION, version).commit(),
            )
            activity = instrumentation.startActivitySync(
                Intent(
                    target,
                    BatteryInfoActivity::class.java,
                ).putExtra(BatteryInfoService.EXTRA_EDIT_ALARMS, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            ) as BatteryInfoActivity
            val launched = activity
            instrumentation.runOnMainSync {
                assertEquals(SectionOwner.ALARMS, navigator(launched).selected)
            }
            val type = "fully_charged"
            alarmDatabase.setLogicalEnabled(type, emptyList(), true)
            val snapshot = alarmDatabase.getSnapshot()
            // The worker must use the channel saved after the battery reading was taken.
            alarmDatabase.saveSharedSettings(
                type,
                null,
                AlarmConfiguration(
                    AlarmSoundSettings(volumeCategory = AlarmVolumeCategory.ALARMS),
                    channel,
                ),
            )
            val handleAlarms = BatteryInfoService::class.java.getDeclaredMethod(
                "handleAlarms",
                TargetAlarmResult::class.java,
                TargetAlarmUpdate::class.java,
                AlarmSnapshot::class.java,
            ).apply { isAccessible = true }
            instrumentation.runOnMainSync {
                (field("info") as BatteryInfo).apply {
                    plugged = BatteryInfo.PLUGGED_USB
                    lastStatus = BatteryInfo.STATUS_CHARGING
                    status = BatteryInfo.STATUS_FULLY_CHARGED
                    percent = 100
                }
                handleAlarms.invoke(
                    service,
                    TargetAlarmResult(
                        chargingLimitReached = false,
                        dischargingLimitReached = false,
                    ),
                    TargetAlarmUpdate(100, BatteryInfo.PLUGGED_USB, 100, 0),
                    snapshot,
                )
            }
            val postDeadline = SystemClock.elapsedRealtime() + 5_000L
            var posted: Notification? = null
            while (posted == null && SystemClock.elapsedRealtime() < postDeadline) {
                posted = notificationManager.activeNotifications.singleOrNull {
                    it.notification.channelId == channel
                }?.notification
                if (posted == null) SystemClock.sleep(40)
            }
            val notification = checkNotNull(posted) { "Fully charged alarm notification was not posted" }
            assertEquals(current, notification.contentIntent)
            assertEquals(Notification.CATEGORY_ALARM, notification.category)
            notification.contentIntent.send()
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            var selected = SectionOwner.ALARMS
            while (SystemClock.elapsedRealtime() < deadline && selected != SectionOwner.CURRENT) {
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync { selected = navigator(launched).selected }
            }
            assertEquals(
                "Alarm notification should show Current State",
                SectionOwner.CURRENT,
                selected,
            )
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
            instrumentation.waitForIdleSync()
            notificationManager.deleteNotificationChannel(channel)
            alarmDatabase.close()
            current.cancel()
            alarms.cancel()
            assertTrue(MonitoringDesiredState.write(target, desiredBefore))
            assertTrue(SettingsSnapshot.apply(targetSettings, settingsBefore))
            assertTrue(SettingsSnapshot.apply(mainPreferences, mainBefore))
        }
    }

    @Test
    fun current_refresh_joins_one_acquisition_without_history_prediction_alarm_or_widget_updates() {
        val pending = ArrayDeque<Runnable>()
        var reads = 0
        set("clientMessengers", hashMapOf<Messenger, Any>())
        set(
            "currentAcquisition",
            CurrentAcquisition(
                readNow = {
                    reads++
                    BatteryCurrentReading(
                        -400_000,
                        "fake/current_now",
                        BatteryMeasurementTime(2_000L, 2_000L),
                    )
                },
                readAverage = { error("Average current was not requested") },
                executor = { pending.addLast(it) },
                deliver = { it() },
            ),
        )
        assertTrue(MonitoringDesiredState.write(context, true))
        val client = Messenger(Handler(Looper.getMainLooper()))
        val sequence = field("monitoringSequence")
        instrumentation.runOnMainSync {
            registerCurrentClient(client, 4)
            sendCurrentDemand(client, 4, 20, CurrentDemand(3_600_000, false))
            serviceMessage(
                Message.obtain().apply {
                    what = BatteryInfoService.RemoteConnection.SERVICE_REFRESH_CURRENT
                    replyTo = client
                    arg1 = 4
                    data.putLong("current_token", 20)
                },
            )
            assertEquals(1, pending.size)
            pending.removeFirst().run()
        }
        instrumentation.waitForIdleSync()
        assertEquals(1, reads)
        assertEquals(sequence, field("monitoringSequence"))
        assertEquals(-123_000L, (field("monitoredCurrent") as BatteryCurrentReading).microAmps)
        assertEquals(1_000L, field("now"))
        assertNull(field("lastWidgetSnapshot"))
        assertEquals(-400_000L, (field("latestCurrent") as CurrentSample).now?.microAmps)
        assertTrue(
            database.readHistory(
                historyQuery(
                    HistoryRangeState(
                        0,
                        Long.MAX_VALUE,
                    ),
                ),
            ) { it.none() },
        )
        instrumentation.runOnMainSync { service.onUnbind(null) }
    }

    @Test
    fun current_demand_expires_on_cancel_unregister_binder_death_and_last_unbind() {
        set("clientMessengers", hashMapOf<Messenger, Any>())
        set(
            "currentAcquisition",
            CurrentAcquisition(
                readNow = { null },
                readAverage = { null },
                executor = { },
                deliver = { it() },
            ),
        )
        assertTrue(MonitoringDesiredState.write(context, true))
        for (ending in listOf("cancel", "unregister", "death", "unbind")) {
            val client = Messenger(Handler(Looper.getMainLooper()))
            instrumentation.runOnMainSync {
                registerCurrentClient(client, 1)
                sendCurrentDemand(client, 1, 1, CurrentDemand(3_600_000, false))
                val registration = currentClients().getValue(client)
                when (ending) {
                    "cancel" -> sendCurrentDemand(client, 1, 2, null)

                    "unregister" -> serviceMessage(
                        Message.obtain().apply {
                            what = BatteryInfoService.RemoteConnection.SERVICE_UNREGISTER_CLIENT
                            replyTo = client
                            arg1 = 1
                        },
                    )

                    "death" -> {
                        val death =
                            registration.javaClass.getDeclaredField("deathRecipient").apply { isAccessible = true }
                                .get(registration) as IBinder.DeathRecipient
                        death.binderDied()
                    }

                    "unbind" -> service.onUnbind(null)
                }
            }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val registration = currentClients()[client]
                if (registration != null) {
                    assertNull(
                        registration.javaClass.getDeclaredField("demand").apply { isAccessible = true }
                            .get(registration),
                    )
                }
                service.onUnbind(null)
            }
        }
        assertTrue(currentClients().isEmpty())
    }

    @Test
    fun average_demand_upgrades_the_in_flight_service_read_without_waiting_for_the_next_interval() {
        val pending = ArrayDeque<Runnable>()
        var nowReads = 0
        var averageReads = 0
        set("clientMessengers", hashMapOf<Messenger, Any>())
        set(
            "currentAcquisition",
            CurrentAcquisition(
                readNow = {
                    nowReads++
                    BatteryCurrentReading(
                        -400_000,
                        "fake/current_now",
                        BatteryMeasurementTime(2_000, 2_000),
                    )
                },
                readAverage = {
                    averageReads++
                    BatteryCurrentReading(
                        -350_000,
                        "fake/current_average",
                        BatteryMeasurementTime(2_001, 2_001),
                    )
                },
                executor = { pending.addLast(it) },
                deliver = { it() },
            ),
        )
        assertTrue(MonitoringDesiredState.write(context, true))
        val client = Messenger(Handler(Looper.getMainLooper()))
        instrumentation.runOnMainSync {
            registerCurrentClient(client, 1)
            sendCurrentDemand(client, 1, 1, CurrentDemand(3_600_000, false))
            sendCurrentDemand(client, 1, 2, CurrentDemand(3_600_000, true))
            assertEquals(1, pending.size)
            pending.removeFirst().run()
        }
        instrumentation.waitForIdleSync()
        assertEquals(1, nowReads)
        assertEquals(1, averageReads)
        assertEquals(-350_000L, (field("latestCurrent") as CurrentSample).selected(true)?.microAmps)
        instrumentation.runOnMainSync { service.onUnbind(null) }
    }

    @Test
    fun delayed_unknown_time_fallback_cannot_replace_a_newer_direct_observation() {
        val record = BatteryInfoService::class.java.getDeclaredMethod(
            "recordDirectCurrent",
            CurrentSample::class.java,
        ).apply { isAccessible = true }
        val publish = BatteryInfoService::class.java.getDeclaredMethod(
            "publishCurrent",
            CurrentSample::class.java,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val direct = CurrentSample(
            BatteryCurrentReading(
                -500_000,
                "direct",
                BatteryMeasurementTime(2_000, 2_000),
            ),
            null,
        )
        instrumentation.runOnMainSync {
            val oldRequest = record.invoke(service, CurrentSample(null, null)) as Long
            val newRequest = record.invoke(service, direct) as Long
            publish.invoke(service, direct, newRequest)
            publish.invoke(
                service,
                CurrentSample(BatteryCurrentReading(-400_000, "old privileged"), null),
                oldRequest,
            )
            assertEquals(direct, field("latestCurrent"))
        }
    }

    @Test
    fun old_generation_cannot_remove_a_reregistered_client_or_install_current_demand() {
        set("clientMessengers", hashMapOf<Messenger, Any>())
        val client = Messenger(Handler(Looper.getMainLooper()))
        instrumentation.runOnMainSync {
            registerCurrentClient(client, 1)
            registerCurrentClient(client, 2)
            sendCurrentDemand(client, 1, 99, CurrentDemand(1_000, false))
            serviceMessage(
                Message.obtain().apply {
                    what = BatteryInfoService.RemoteConnection.SERVICE_UNREGISTER_CLIENT
                    replyTo = client
                    arg1 = 1
                },
            )
            val registration = currentClients().getValue(client)
            assertNull(
                registration.javaClass.getDeclaredField("demand").apply { isAccessible = true }.get(registration),
            )
            service.onUnbind(null)
        }
    }

    @Test
    fun current_demand_cannot_restart_explicitly_disabled_monitoring() {
        set("clientMessengers", hashMapOf<Messenger, Any>())
        var acquisitions = 0
        set(
            "currentAcquisition",
            CurrentAcquisition(
                readNow = { null },
                readAverage = { null },
                executor = { acquisitions++ },
                deliver = { it() },
            ),
        )
        assertTrue(MonitoringDesiredState.write(context, false))
        val client = Messenger(Handler(Looper.getMainLooper()))
        instrumentation.runOnMainSync {
            registerCurrentClient(client, 1)
            sendCurrentDemand(client, 1, 1, CurrentDemand(1_000, false))
            val registration = currentClients().getValue(client)
            assertNull(
                registration.javaClass.getDeclaredField("demand").apply { isAccessible = true }.get(registration),
            )
            assertEquals(0, acquisitions)
            assertFalse(MonitoringDesiredState.read(context))
            service.onUnbind(null)
        }
    }

    @Test
    fun service_destruction_stops_acquisition_and_revokes_process_privileged_access() {
        val previousAccess = PrivilegedAccess.settings
        try {
            set("clientMessengers", hashMapOf<Messenger, Any>())
            instrumentation.runOnMainSync {
                PrivilegedAccess.setEnabled(PrivilegedAccessSettings(root = true))
                call("stopAcquisition")
                assertFalse(PrivilegedAccess.isEnabled())
                assertEquals(true, field("destroyed"))
                assertTrue((field("currentWorker") as ExecutorService).isShutdown)
                (field("currentAcquisition") as CurrentAcquisition).read(false) {
                    error("Destroyed service must not deliver another native reading")
                }
            }
        } finally {
            instrumentation.runOnMainSync { PrivilegedAccess.setEnabled(previousAccess) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun currentClients() = field("clientMessengers") as MutableMap<Messenger, Any>

    private fun registerCurrentClient(client: Messenger, generation: Int) {
        BatteryInfoService::class.java.getDeclaredMethod(
            "registerClient",
            Messenger::class.java,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(service, client, generation)
    }

    private fun sendCurrentDemand(client: Messenger, generation: Int, token: Long, demand: CurrentDemand?) {
        serviceMessage(
            Message.obtain().apply {
                what = BatteryInfoService.RemoteConnection.SERVICE_SET_CURRENT_DEMAND
                replyTo = client
                arg1 = generation
                data = demand?.toBundle(token) ?: android.os.Bundle().apply { putLong("current_token", token) }
            },
        )
    }

    private fun serviceMessage(message: Message) {
        val type = BatteryInfoService::class.java.declaredClasses.first { it.simpleName == "MessageHandler" }
        val handler = type.getDeclaredConstructor(BatteryInfoService::class.java).apply { isAccessible = true }
            .newInstance(service) as Handler
        handler.handleMessage(message)
    }

    private fun navigator(activity: BatteryInfoActivity): SectionNavigator =
        BatteryInfoActivity::class.java.getDeclaredField("navigator").apply { isAccessible = true }
            .get(activity) as SectionNavigator

    private fun set(name: String, value: Any) {
        BatteryInfoService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
    }

    private fun field(name: String): Any? =
        BatteryInfoService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)

    private fun call(name: String): Any? =
        BatteryInfoService::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(service)
}
