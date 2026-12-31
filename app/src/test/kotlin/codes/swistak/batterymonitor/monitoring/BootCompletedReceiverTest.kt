package codes.swistak.batterymonitor.monitoring

import android.app.AlarmManager
import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import androidx.core.content.edit
import codes.swistak.batterymonitor.logs.AutoLogExportProvider
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.monitoringSettings
import codes.swistak.batterymonitor.widgets.StatusWidgetProvider
import codes.swistak.batterymonitor.widgets.WidgetUpdateDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BootCompletedReceiverTest {
    private val app = RuntimeEnvironment.getApplication()
    private val settings = app.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)

    private fun boot(count: Int) {
        assertTrue(Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, count))
    }

    private fun deliver(action: String = Intent.ACTION_BOOT_COMPLETED) {
        app.sendBroadcast(Intent(app, BootCompletedReceiver::class.java).setAction(action))
        shadowOf(Looper.getMainLooper()).idle()
        BatteryInfoService.monitoringPersistence.submit {}.get(5, TimeUnit.SECONDS)
        val idle = CountDownLatch(1)
        // Drain callbacks without requesting an additional widget render.
        WidgetUpdateDispatcher.refresh(app, intArrayOf()) { idle.countDown() }
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun reboots(): Int {
        val database = LogDatabase(app)
        return try {
            database.readLogRecords { rows -> rows.count { it.status == LogDatabase.STATUS_BOOT_COMPLETED } }
        } finally {
            database.close()
        }
    }

    @Test
    fun reopeningAfterForceStopRestoresTheServiceWidgetsAndAlarmsWithoutRecordingAReboot() {
        Robolectric.setupContentProvider(AutoLogExportProvider::class.java, "${app.packageName}.log-export")
        settings.edit {
            putString(SettingsContract.KEY_AUTOSTART, "never")
            putString(SettingsContract.KEY_AUTO_LOG_EXPORT_FREQUENCY, "24")
            putString(SettingsContract.KEY_AUTO_LOG_EXPORT_DIRECTORY, "content://export/tree/root")
        }
        boot(12)
        assertTrue(MonitoringDesiredState.write(app, true))
        val widgets = shadowOf(AppWidgetManager.getInstance(app))
        widgets.addBoundWidget(
            7,
            AppWidgetProviderInfo().apply {
                provider = ComponentName(app, StatusWidgetProvider::class.java)
            },
        )
        assertNull(widgets.getViewFor(7))
        deliver()
        assertNotNull(widgets.getViewFor(7))
        assertEquals(BatteryInfoService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms
        assertTrue(alarms.any { it.triggerAtMs == settings.getLong(SettingsContract.KEY_NEXT_AUTO_LOG_EXPORT_TIME, 0) })
        assertTrue(alarms.any { it.getType() == AlarmManager.ELAPSED_REALTIME_WAKEUP })
        assertEquals(0, reboots())
    }

    @Test
    fun anExisting225SessionSurvivesAnUpdateAndReopenBeforeTheNextReboot() {
        val saved = File(app.noBackupFilesDir, "monitoring_desired_state")
        saved.writeBytes(byteArrayOf(0x42, 0x4d, 0x44, 0x53, 0, 0, 0, 2, 1, 0, 0, 0, 12))
        boot(12)
        deliver(Intent.ACTION_MY_PACKAGE_REPLACED)
        deliver()
        assertEquals(0, reboots())
        boot(13)
        assertTrue(MonitoringDesiredState.write(app, false))
        deliver()
        assertEquals(1, reboots())
    }

    @Test
    fun aRealRebootIsRecordedOnceEvenIfTheWatchdogRunsFirst() {
        boot(12)
        assertTrue(MonitoringDesiredState.write(app, false))
        boot(13)
        BackgroundServiceWatchdog.schedule(app)
        deliver()
        assertEquals(1, reboots())
        deliver()
        assertEquals(1, reboots())
        assertNull(shadowOf(app).nextStartedService)
        boot(14)
        deliver()
        assertEquals(2, reboots())
    }

    @Test
    fun aBootWithLoggingDisabledCannotBeReplayedByReopeningTheApp() {
        boot(12)
        assertTrue(MonitoringDesiredState.write(app, false))
        boot(13)
        app.monitoringSettings().edit { putBoolean(SettingsContract.KEY_ENABLE_LOGGING, false) }
        deliver()
        assertEquals(0, reboots())
        app.monitoringSettings().edit { putBoolean(SettingsContract.KEY_ENABLE_LOGGING, true) }
        deliver()
        assertEquals(0, reboots())
    }

    @Test
    fun installationUpdateAndMissingBootCountDoNotProveAReboot() {
        boot(20)
        deliver()
        deliver(Intent.ACTION_MY_PACKAGE_REPLACED)
        boot(-1)
        deliver()
        boot(20)
        deliver()
        assertEquals(0, reboots())
        boot(21)
        deliver()
        assertEquals(1, reboots())
    }

    @Test
    fun temporaryReadFailureKeepsTheLastKnownBootAndCounterResetStartsANewBaseline() {
        boot(12)
        assertTrue(MonitoringDesiredState.write(app, false))
        boot(-1)
        deliver()
        assertEquals(0, reboots())
        boot(13)
        deliver()
        assertEquals(1, reboots())
        boot(0)
        deliver()
        assertEquals(1, reboots())
        boot(1)
        deliver()
        assertEquals(2, reboots())
    }
}
