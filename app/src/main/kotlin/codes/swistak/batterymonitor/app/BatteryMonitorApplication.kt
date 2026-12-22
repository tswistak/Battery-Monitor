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
package codes.swistak.batterymonitor.app

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.os.Process
import codes.swistak.batterymonitor.diagnostics.DebugLogCollector
import codes.swistak.batterymonitor.logs.AutoLogExportProvider
import codes.swistak.batterymonitor.logs.AutoLogExportScheduler
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.migration.SettingsMigrationManager
import codes.swistak.batterymonitor.settings.processSettings
import codes.swistak.batterymonitor.widgets.WidgetSettingsReceiver
import codes.swistak.batterymonitor.widgets.WidgetTrendChart
import codes.swistak.batterymonitor.widgets.WidgetUpdateDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class BatteryMonitorApplication : Application() {
    private var notificationChannelLocales = LocaleList.getEmptyLocaleList()

    private val runningProcessName by lazy { currentProcessName() }
    internal val isMonitoringProcess by lazy {
        val widgetProcess = packageManager.getReceiverInfo(
            ComponentName(this, WidgetSettingsReceiver::class.java),
            0,
        ).processName
        runningProcessName == widgetProcess
    }

    private val channelRefreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        if (isMonitoringProcess) {
            AutoLogExportProvider.refreshMirror(this)
        } else {
            SettingsMigrationManager.migrate(getSharedPreferences(SettingsContract.SETTINGS_FILE, MODE_PRIVATE))
        }
        refreshChannelNames()
        notificationChannelLocales = resources.configuration.locales
        AutoLogExportScheduler.ensureScheduled(this)
        if (DebugLogCollector.shouldStartInProcess(runningProcessName)) {
            DebugLogCollector.sync(
                this,
                processSettings().getBoolean(SettingsContract.KEY_DEBUG_LOGGING, false),
            )
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) WidgetTrendChart.clearCache()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isMonitoringProcess) WidgetUpdateDispatcher.refresh(this)
        val locales = resources.configuration.locales
        if (locales != notificationChannelLocales) {
            refreshChannelNames()
            notificationChannelLocales = locales
        }
    }

    private fun refreshChannelNames() {
        NotificationChannels.refreshExistingChannelNames(this) { refresh ->
            channelRefreshScope.launch { refresh() }
        }
    }

    private fun currentProcessName(): String? {
        val frameworkProcessName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { getProcessName() }.getOrNull()
        } else {
            null
        }
        if (!frameworkProcessName.isNullOrEmpty()) return frameworkProcessName

        val activityManager = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
        return activityManager?.runningAppProcesses?.firstOrNull {
            it.pid == Process.myPid()
        }?.processName
    }
}
