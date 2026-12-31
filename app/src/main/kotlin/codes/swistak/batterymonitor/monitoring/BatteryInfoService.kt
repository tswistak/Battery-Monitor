/*
    Copyright (c) 2009-2020 Darshan Computing, LLC
    Modified in 2026 by Tomasz Świstak <tomasz@swistak.codes> for the Battery Monitor fork.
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

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.database.ContentObserver
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PatternMatcher
import android.os.PowerManager
import android.os.RemoteException
import android.os.ResultReceiver
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.AlarmDatabase
import codes.swistak.batterymonitor.alarms.AlarmSnapshot
import codes.swistak.batterymonitor.alarms.LogicalAlarm
import codes.swistak.batterymonitor.alarms.projectAlarms
import codes.swistak.batterymonitor.app.BatteryInfoActivity
import codes.swistak.batterymonitor.common.DisplayStrings
import codes.swistak.batterymonitor.common.DurationFormatter
import codes.swistak.batterymonitor.logs.AutoLogExportProvider.Companion.applyMonitoringSnapshot
import codes.swistak.batterymonitor.logs.AutoLogExporter
import codes.swistak.batterymonitor.logs.BatteryHistorySampler
import codes.swistak.batterymonitor.logs.HISTORY_MAINTENANCE_INTERVAL_MS
import codes.swistak.batterymonitor.logs.HISTORY_SAMPLE_INTERVAL_MS
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogResult
import codes.swistak.batterymonitor.logs.historyCurrentMultiplier
import codes.swistak.batterymonitor.logs.maintainHistory
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageResolver
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageSource
import codes.swistak.batterymonitor.monitoring.charge.ChargeMonitor
import codes.swistak.batterymonitor.monitoring.charge.includeVital
import codes.swistak.batterymonitor.monitoring.charginglimit.CHARGING_LIMIT_CACHE_MS
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitAccess
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitContentProvider
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitReading
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitSnapshot
import codes.swistak.batterymonitor.monitoring.charginglimit.DeviceProfileSignals
import codes.swistak.batterymonitor.monitoring.notifications.AlarmNotifications
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_A_CDROP
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_A_CHARGED
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_A_CHARGING_LIMIT
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_A_CRISE
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_A_DISCHARGING_LIMIT
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_A_HFAIL
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_A_TRISE
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_LIVE_UPDATE
import codes.swistak.batterymonitor.monitoring.notifications.NotificationChannels.CHAN_ID_MAIN
import codes.swistak.batterymonitor.monitoring.notifications.RemainingTimeMessage
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorReader
import codes.swistak.batterymonitor.monitoring.presentation.CurrentDemand
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringConnection
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringSnapshot
import codes.swistak.batterymonitor.monitoring.presentation.toBundle
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import codes.swistak.batterymonitor.rating.RatingMonitoring
import codes.swistak.batterymonitor.settings.ChipContentOrder
import codes.swistak.batterymonitor.settings.LongDurationFormat
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.SettingsSnapshot
import codes.swistak.batterymonitor.settings.VitalSignsOrder
import codes.swistak.batterymonitor.settings.monitoringSettings
import codes.swistak.batterymonitor.settings.temperatureUnit
import codes.swistak.batterymonitor.widgets.BatteryInfoAppWidgetProvider
import codes.swistak.batterymonitor.widgets.CircleWidgetBackground
import codes.swistak.batterymonitor.widgets.FullAppWidgetProvider
import codes.swistak.batterymonitor.widgets.LegacyWidgetRenderer
import codes.swistak.batterymonitor.widgets.WidgetSnapshot
import codes.swistak.batterymonitor.widgets.WidgetSnapshotStore
import codes.swistak.batterymonitor.widgets.WidgetUpdateDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class BatteryInfoService : Service() {

    private val serviceDiagnostics = ServiceDiagnostics()

    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>?) {
        if (!serviceDiagnostics.dump(writer, args)) super.dump(fd, writer, args)
    }

    private class ClientRegistration(
        var generation: Int,
        val deathRecipient: IBinder.DeathRecipient,
        var demand: CurrentDemand? = null,
        var token: Long = 0L,
    )

    enum class ServiceStartResult {
        START_REQUESTED,
        FALLBACK_REQUESTED,
        NOT_ALLOWED,
        FAILED,
    }

    companion object {
        private const val LOG_TAG = "BatteryInfoService"
        internal val monitoringPersistence = Executors.newSingleThreadExecutor { task ->
            Thread(task, "MonitoringPersistence").apply { isDaemon = true }
        }

        private var clientMessengers: HashMap<Messenger, ClientRegistration>? = null

        private var messenger: Messenger? = null
        private val widgetIds = HashSet<Int>()
        private var widgetManager: AppWidgetManager? = null
        private const val NOTIFICATION_PRIMARY = 1
        private const val NOTIFICATION_MAIN_COMPANION = 2

        private const val RC_MAIN = 100
        private const val RC_ALARMS_EDIT = 101
        const val KEY_PREVIOUS_CHARGE: String = "previous_charge"
        const val KEY_PREVIOUS_TEMP: String = "previous_temp"
        const val KEY_PREVIOUS_HEALTH: String = "previous_health"
        const val KEY_SERVICE_DESIRED: String = "serviceDesired"
        const val LAST_SDK_API: String = "last_sdk_api"

        const val EXTRA_CURRENT_INFO: String = "codes.swistak.batterymonitor.EXTRA_CURRENT_INFO"
        const val EXTRA_EDIT_ALARMS: String = "codes.swistak.batterymonitor.EXTRA_EDIT_ALARMS"

        // Carries fresh preference values to the service's separate BIS process.
        private const val EXTRA_SETTINGS_SNAPSHOT =
            "codes.swistak.batterymonitor.EXTRA_SETTINGS_SNAPSHOT"
        const val EXTRA_PREDICTOR_SNAPSHOT = "predictor_snapshot"

        private const val ACTION_DIAGNOSTICS_CHECK =
            "codes.swistak.batterymonitor.action.DIAGNOSTICS_CHECK"
        private const val EXTRA_DIAGNOSTICS_RECEIVER =
            "codes.swistak.batterymonitor.EXTRA_DIAGNOSTICS_RECEIVER"
        const val DIAGNOSTICS_RESULT_FAILED = 0
        const val DIAGNOSTICS_RESULT_OK = 1
        const val DIAGNOSTICS_RESULT_TIMESTAMP = "diagnostics_result_timestamp"

        private const val CONTENT_PERCENTAGE = "percentage"
        private const val CONTENT_TEMPERATURE = "temperature"
        private const val LIVE_UPDATE_MODE_ALWAYS = "always"
        private const val LIVE_UPDATE_MODE_CHARGING = "charging"
        private const val LIVE_UPDATE_MODE_NEVER = "never"

        private fun sendClientMessage(
            clientMessenger: Messenger,
            what: Int,
            data: Bundle? = null,
            generation: Int = 0,
        ): Boolean {
            val outgoing = Message.obtain()
            outgoing.what = what
            outgoing.arg1 = generation
            outgoing.replyTo = messenger
            outgoing.data = data
            try {
                clientMessenger.send(outgoing)
                return true
            } catch (_: RemoteException) {
                return false
            }
        }

        fun onWidgetUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
            widgetManager = appWidgetManager

            val ownedIds = appWidgetIds.filter { id ->
                val provider = appWidgetManager.getAppWidgetInfo(id)?.provider
                provider == ComponentName(
                    context,
                    BatteryInfoAppWidgetProvider::class.java,
                ) || provider == ComponentName(context, FullAppWidgetProvider::class.java)
            }
            widgetIds.addAll(ownedIds)
            if (ownedIds.isEmpty()) return

            if (BackgroundServiceWatchdog.isServiceDesired(context)) {
                startForegroundServiceSafely(context)
            } else {
                LegacyWidgetRenderer.renderStopped(context, ownedIds.toIntArray())
            }
        }

        fun startForegroundServiceSafely(context: Context, settingsSnapshot: Bundle? = null): ServiceStartResult {
            val serviceIntent = Intent(context, BatteryInfoService::class.java)
            if (settingsSnapshot != null) {
                serviceIntent.putExtra(EXTRA_SETTINGS_SNAPSHOT, settingsSnapshot)
            }
            return startServiceSafely(context, serviceIntent)
        }

        fun requestDiagnosticsCheck(context: Context, receiver: ResultReceiver): ServiceStartResult {
            if (!BackgroundServiceWatchdog.isServiceDesired(context)) return ServiceStartResult.NOT_ALLOWED
            return startServiceSafely(
                context,
                Intent(context, BatteryInfoService::class.java).setAction(ACTION_DIAGNOSTICS_CHECK)
                    .putExtra(EXTRA_DIAGNOSTICS_RECEIVER, receiver),
            )
        }

        private fun startServiceSafely(context: Context, serviceIntent: Intent): ServiceStartResult {
            try {
                context.startForegroundService(serviceIntent)
                return ServiceStartResult.START_REQUESTED
            } catch (foregroundError: RuntimeException) {
                Log.w(
                    LOG_TAG,
                    "Foreground-service start request failed; trying startService",
                    foregroundError,
                )
                try {
                    context.startService(serviceIntent)
                    Log.w(LOG_TAG, "Fallback startService request was accepted")
                    return ServiceStartResult.FALLBACK_REQUESTED
                } catch (fallbackError: RuntimeException) {
                    fallbackError.addSuppressed(foregroundError)
                    val notAllowed =
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            foregroundError is ForegroundServiceStartNotAllowedException
                    val result = if (notAllowed) {
                        ServiceStartResult.NOT_ALLOWED
                    } else {
                        ServiceStartResult.FAILED
                    }
                    Log.e(
                        LOG_TAG,
                        "Both service start requests failed; result=$result",
                        fallbackError,
                    )
                    return result
                }
            }
        }

        fun onWidgetDeleted(appWidgetIds: IntArray) {
            for (i in appWidgetIds.indices) {
                widgetIds.remove(appWidgetIds[i])
            }
        }

        fun supportsLiveUpdates(): Boolean {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA
        }

        fun isLiveUpdateEnabledInSystem(context: Context): Boolean {
            return !supportsLiveUpdates() || NotificationManagerCompat.from(context)
                .canPostPromotedNotifications()
        }
    }

    private val batteryChanged = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    private var currentInfoPendingIntent: PendingIntent? = null
    private var alarmsPendingIntent: PendingIntent? = null
    private var alarmsIntent: Intent? = null

    private var mNotificationManager: NotificationManager? = null
    private var alarmManager: AlarmManager? = null
    private lateinit var settings: SharedPreferences
    private lateinit var spService: SharedPreferences
    private var spsEditor: SharedPreferences.Editor? = null
    private var vitalSignsContent: Set<String> = SettingsContract.DEFAULT_VITAL_SIGNS_CONTENT

    private var vitalSignsOrder: List<String> = SettingsContract.ALL_VITAL_SIGNS_CONTENT
    private var chipContent: Set<String> = SettingsContract.DEFAULT_CHIP_CONTENT
    private var chipContentOrder: List<String> = SettingsContract.ALL_CHIP_CONTENT
    private var chipContentIndex = 0

    private lateinit var res: Resources

    private var alarms: AlarmDatabase? = null
    private var logDb: LogDatabase? = null

    @Volatile
    private var historySampler: BatteryHistorySampler? = null

    private var historyBootCount = -1
    private var historyPowerSegmentPrefix: String? = null
    internal var readHistoryPowerMonitorBatch: suspend (Context) -> PowerMonitorBatch? = {
        PowerMonitorReader.readForHistory(it)
    }
    private var lastHistoryMaintenance: Long? = null
    private val historyMaintenance = Executors.newSingleThreadExecutor { task ->
        Thread(task, "HistoryMaintenance").apply { isDaemon = true }
    }

    private val batteryLevel by lazy(LazyThreadSafetyMode.NONE) { BatteryLevel() }
    private val circleBackground by lazy(LazyThreadSafetyMode.NONE) { CircleWidgetBackground(this) }

    private var monitoredCurrent: BatteryCurrentReading? = null
    private val currentMicroAmps get() = monitoredCurrent?.microAmps

    private val currentWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "CurrentAcquisition").apply { isDaemon = true }
    }
    private val currentAcquisition = CurrentAcquisition(
        readNow = {
            BatteryCurrent.readWithSource(false, readPrivileged = { null })
        },
        readAverage = { BatteryCurrent.readWithSource(true, readPrivileged = { null }) },
        executor = currentWorker,
        deliver = { callback -> mHandler.post { callback() } },
    )
    private var latestCurrent = CurrentSample(null, null)
    private var latestDirectCurrent = CurrentSample(null, null)
    private var currentRequestId = 0L
    private var currentSequence = 0L
    private var currentAccessRevision: Long? = null
    private var currentRefreshInFlight = false
    private var currentPrivilegedInFlight = false
    private var currentPrivilegedRevision: Long? = null
    private var currentPrivilegedRequestId = 0L
    private val currentTick = Runnable { refreshCurrent() }

    private var forceWidgetUpdate = true
    private var lastWidgetSnapshot: WidgetSnapshot? = null

    private var sessions: BatterySessions? = BatterySessions()
    private var observedElapsedMillis = 0L
    private var lastLimitNotification: LimitNotification? = null

    private var info: BatteryInfo? = null
    private val monitoringProcessId = UUID.randomUUID().toString()
    private var monitoringSequence = 0L

    private var missingMonitorFields = BATTERY_READING_FIELDS.toSet()

    private fun monitoringBundle() = info!!.toBundle(missingMonitorFields).apply {
        putString(MonitoringConnection.FIELD_PROCESS_ID, monitoringProcessId)
        putLong(MonitoringConnection.FIELD_SEQUENCE, monitoringSequence)
        putLong(MonitoringConnection.FIELD_OBSERVED_AT, now)
        predictor?.storedState()?.let { state ->
            putBundle(
                MonitoringSnapshot.FIELD_PREDICTOR_DATA,
                Bundle().apply {
                    state.averages.forEach { (key, value) -> putFloat(key, value) }
                    state.version?.let { putInt(Predictor.KEY_STATE_VERSION, it) }
                },
            )
        }
        predictor?.recentState()?.let { state ->
            putBundle(
                MonitoringSnapshot.FIELD_RECENT_PREDICTOR_DATA,
                MonitoringSnapshot.recentPredictorBundle(state),
            )
        }

        putString("aod_top_line", mainNotificationTopLine ?: "")
        putString("aod_bottom_line", mainNotificationBottomLine ?: "")
        putString("aod_chip_text", chipContentText())
    }

    private val voltageResolver = BatteryVoltageResolver()

    private val chargeMonitor by lazy {
        ChargeMonitor(applicationContext) { id ->
            val database = logDb ?: LogDatabase(applicationContext).also { logDb = it }
            database.markSuspect(id) !is LogResult.Failed
        }
    }
    private val refreshChargeNotification = Runnable {
        if (!destroyed && mainNotificationForegroundStarted) {
            configureVitalSigns()
            configureChipContent()
            chipContentIndex = 0
            startForegroundWithRetry()
        }
    }
    private val chargeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SettingsContract.KEY_SHOW_REMAINING_CHARGE ||
            key == SettingsContract.KEY_VITAL_SIGNS_CONTENT || key == SettingsContract.KEY_CHIP_CONTENT
        ) {
            mHandler.removeCallbacks(refreshChargeNotification)
            mHandler.post(refreshChargeNotification)
        }
    }

    private lateinit var remainingChargeReader: RemainingChargeReader

    internal inner class PendingBatteryUpdate(
        val intent: Intent,
        val acquiredAt: BatteryMeasurementTime,
        val diagnosticsReceiver: ResultReceiver? = null,
        val historySampleWakeLock: PowerManager.WakeLock? = null,
    ) {
        // A bound service may outlive an explicit stop and restart.
        private val session = sessions

        fun currentLimit(): ChargingLimitReading? {
            if (session == null || session !== sessions || destroyed) return null
            return try {
                chargingLimit.refresh()
            } catch (error: RejectedExecutionException) {
                Log.e(LOG_TAG, "Could not refresh the charging limit", error)
                null
            }
        }
    }

    private val pendingBatteryUpdates = java.util.ArrayDeque<PendingBatteryUpdate>()

    private var resolvingBatteryUpdate = false

    @Volatile
    private var destroyed = false

    private var now: Long = 0
    private var updatedLasts = false

    private var mainNotificationTopLine: String? = null
    private var mainNotificationBottomLine: String? = null
    private var mainNotificationForegroundStarted = false
    private val iconResCache = HashMap<String?, Int?>()
    private var predictor: Predictor? = null
    private val targetAlarmEvaluator = TargetAlarmEvaluator()
    private val thresholdAlarmEvaluator = ThresholdAlarmEvaluator()
    private var alarmSettingsGeneration = 0L

    private val mHandler = Handler(Looper.getMainLooper())

    private val chargingLimitScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var chargingProviderEpoch = 0L
    private val chargingLimit = ChargingLimitSnapshot(
        worker = Dispatchers.IO.asExecutor(),
        deliver = { task -> mHandler.post { task() } },
        clock = SystemClock::elapsedRealtime,
        currentAccess = {
            if (destroyed || settings.getString(
                    SettingsContract.KEY_CHARGING_TARGET_MODE,
                    SettingsContract.CHARGING_TARGET_MODE_AUTOMATIC,
                ) == SettingsContract.CHARGING_TARGET_MODE_CUSTOM
            ) null else ChargingLimitAccess(
                privileged = PrivilegedAccessSettings.read(settings).shellEnabled && PrivilegedAccess.isShellEnabled(),
                revision = PrivilegedAccess.accessRevision,
                changes = PrivilegedAccess.accessChanges.value,
                providerEpoch = chargingProviderEpoch,
            )
        },
        read = {
            ChargingLimitContentProvider.read(applicationContext)
        },
        onTargetChanged = ::onLimitUpdated,
    )
    private val chargingLimitObserver = object : ContentObserver(mHandler) {
        override fun onChange(selfChange: Boolean) {
            chargingProviderEpoch++
            chargingLimit.refresh()
            if (mainNotificationForegroundStarted) update(null)
        }
    }
    private val lineageProviderReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent) {
            chargingProviderEpoch++
            chargingLimit.refresh()
            if (mainNotificationForegroundStarted) update(null)
        }
    }

    private val ratingMonitoring by lazy(LazyThreadSafetyMode.NONE) {
        RatingMonitoring.create(applicationContext, monitoringPersistence)
    }

    private var historySamplingSession = false
    private var historyPowerReceiverRegistered = false
    private val historySampling by lazy {
        BackgroundHistorySampling(
            this,
            mHandler,
            requestedMode = {
                if (historySamplingSession && settings.getBoolean(
                        SettingsContract.KEY_ENABLE_LOGGING,
                        true,
                    )
                ) {
                    settings.getString(SettingsContract.KEY_HISTORY_SAMPLING_MODE, null)
                        ?.takeIf { BackgroundServiceWatchdog.isServiceDesired(this) }
                } else null
            },
            lastSampleElapsed = { historySampler?.lastRecordedElapsed },
            sample = { lock -> update(null, historySampleWakeLock = lock) },
        )
    }
    private val historyPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            historySampling.reconcile()
            // A bound client can keep the service alive after the user stops monitoring.
            if (intent.action == MonitoringDesiredState.ACTION_CHANGED &&
                intent.hasExtra(MonitoringDesiredState.EXTRA_STOPPED_AT)
            ) {
                ratingMonitoring?.stop(intent.getLongExtra(MonitoringDesiredState.EXTRA_STOPPED_AT, 0L))
                serviceDiagnostics.stop()
                stopBatterySession()
            }
        }
    }
    private val runPredictorUpdate = Runnable {
        historySampling.reconcile()
        update(null)
    }
    private var chipSwitchScheduled = false
    private val runChipSwitch: Runnable = object : Runnable {
        override fun run() {
            chipSwitchScheduled = false
            if (!mainNotificationForegroundStarted) return
            if (!shouldRequestLiveUpdateChip()) {
                startForegroundWithRetry()
                return
            }
            val selectedContent = selectedChipContent()
            if (selectedContent.size < 2) return
            chipContentIndex = (chipContentIndex + 1) % selectedContent.size
            mNotificationManager!!.notify(NOTIFICATION_PRIMARY, prepareNotification(true))
            updateChipSwitcher(true)
        }
    }
    private val notificationBlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || monitoringSequence == 0L) return
            val channel = intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID)
            if (intent.action == NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED || channel == CHAN_ID_MAIN ||
                channel == CHAN_ID_LIVE_UPDATE
            ) startForegroundWithRetry()
        }
    }

    private val runRenotify: Runnable =
        Runnable { registerReceiver(mBatteryInfoReceiver, batteryChanged) }

    private fun setUpChannels() {
        if (mNotificationManager == null) mNotificationManager = getSystemService(
            NOTIFICATION_SERVICE,
        ) as NotificationManager?
        NotificationChannels.ensureMonitoringChannelsCreated(this)
    }

    override fun onCreate() {
        super.onCreate()

        BackgroundServiceWatchdog.schedule(this)

        mNotificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager?
        setUpMinimalForegroundChannel()
        if (!startForegroundImmediately()) {
            stopSelf()
            return
        }

        res = resources
        DisplayStrings.setResources(res)

        info = BatteryInfo()

        remainingChargeReader = RemainingChargeReader(applicationContext)

        messenger = Messenger(MessageHandler(this))
        clientMessengers = HashMap()

        predictor = Predictor(this)

        alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager?

        loadSettingsFiles()
        settings.registerOnSharedPreferenceChangeListener(chargeListener)
        historyBootCount = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
        setUpChannels()
        currentWorker.execute {
            if (!destroyed) runCatching {
                NotificationChannels.ensureChannelsCreated(applicationContext)
            }.onFailure { Log.w(LOG_TAG, "Could not synchronize alarm channels", it) }
        }

        sdkVersioning()

        BatteryCurrent.setContext(this)
        PrivilegedAccess.initialize(this)
        configureBatteryCurrent()
        configureChipContent()

        val currentInfoIntent = Intent(this, BatteryInfoActivity::class.java).putExtra(
            EXTRA_CURRENT_INFO,
            true,
        )
        currentInfoPendingIntent = PendingIntent.getActivity(
            this,
            RC_MAIN,
            currentInfoIntent,
            PendingIntent.FLAG_IMMUTABLE,
        )

        alarmsIntent =
            Intent(this, BatteryInfoActivity::class.java).putExtra(EXTRA_EDIT_ALARMS, true)

        alarmsPendingIntent = PendingIntent.getActivity(
            this,
            RC_ALARMS_EDIT,
            alarmsIntent,
            PendingIntent.FLAG_IMMUTABLE,
        )

        widgetManager = AppWidgetManager.getInstance(this)

        val appWidgetProviders = arrayOf<Class<*>?>(
            BatteryInfoAppWidgetProvider::class.java,
            FullAppWidgetProvider::class.java,
        )

        for (i in appWidgetProviders.indices) {
            val ids: IntArray =
                widgetManager!!.getAppWidgetIds(ComponentName(this, appWidgetProviders[i]!!))

            for (j in ids.indices) {
                widgetIds.add(ids[j])
            }
        }

        val bcIntent = registerReceiver(mBatteryInfoReceiver, batteryChanged)
        applyBatteryIntent(bcIntent)
        chargingLimitScope.launch {
            PrivilegedAccess.accessChanges.drop(1).collect {
                chargingLimit.refresh()
                if (mainNotificationForegroundStarted) update(null)
            }
        }
        contentResolver.registerContentObserver(
            ChargingLimitContentProvider.uri(this),
            false,
            chargingLimitObserver,
        )
        ContextCompat.registerReceiver(
            this,
            lineageProviderReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
                addDataSchemeSpecificPart(
                    DeviceProfileSignals.LINEAGE_PROVIDER_PACKAGE,
                    PatternMatcher.PATTERN_LITERAL,
                )
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        if (supportsLiveUpdates()) {
            ContextCompat.registerReceiver(
                this,
                notificationBlockReceiver,
                IntentFilter().apply {
                    addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                    addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        ContextCompat.registerReceiver(
            this,
            historyPowerReceiver,
            IntentFilter().apply {
                addAction(MonitoringDesiredState.ACTION_CHANGED)
                addAction(BackgroundHistorySampling.ACTION_POWER_ALLOWLIST_CHANGED)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    addAction(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
                }
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        historyPowerReceiverRegistered = true
    }

    private fun stopMonitoringSession() {
        serviceDiagnostics.stop()
        ratingMonitoring?.stop()
        historySamplingSession = false
        historySampling.stop()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(LOG_TAG, "Foreground service timeout reached for type: $fgsType")
        stopMonitoringSession()
        stopSelf()
    }

    override fun onDestroy() {
        stopMonitoringSession()
        if (::settings.isInitialized) settings.unregisterOnSharedPreferenceChangeListener(chargeListener)
        mHandler.removeCallbacks(refreshChargeNotification)
        if (historyPowerReceiverRegistered) unregisterReceiver(historyPowerReceiver)
        chargingLimitScope.cancel()
        contentResolver.unregisterContentObserver(chargingLimitObserver)
        stopAcquisition()
        pendingBatteryUpdates.clear()
        // Accepted history writes finish before closing their database, even if this service stops.
        monitoringPersistence.execute {
            try {
                logDb?.close()
            } finally {
                historyMaintenance.shutdown()
            }
        }
        try {
            unregisterReceiver(mBatteryInfoReceiver)
        } catch (_: IllegalArgumentException) {
        }
        try {
            unregisterReceiver(notificationBlockReceiver)
        } catch (_: IllegalArgumentException) {
        }
        try {
            unregisterReceiver(lineageProviderReceiver)
        } catch (_: IllegalArgumentException) {
        }
        mHandler.removeCallbacks(runRenotify)
        mHandler.removeCallbacks(runChipSwitch)
        mHandler.removeCallbacks(runPredictorUpdate)
        if (mNotificationManager != null) mNotificationManager!!.cancelAll()
        if (::spService.isInitialized && !BackgroundServiceWatchdog.isServiceDesired(this)) stopBatterySession()
        if (currentInfoPendingIntent != null && widgetIds.isNotEmpty()) {
            if (BackgroundServiceWatchdog.isServiceDesired(this)) updateWidgets(null)
            else LegacyWidgetRenderer.renderStopped(this, widgetIds.toIntArray())
        }
        (lastWidgetSnapshot ?: WidgetSnapshotStore.read(this))?.let {
            WidgetUpdateDispatcher.publish(
                this,
                it.copy(monitoringEnabled = BackgroundServiceWatchdog.isServiceDesired(this)),
                force = true,
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        mainNotificationForegroundStarted = false
    }

    private fun stopAcquisition() {
        synchronized(this) { destroyed = true }
        deferredUpdate?.let { mHandler.removeCallbacks(it) }
        deferredUpdate = null
        PrivilegedAccess.setEnabled(PrivilegedAccessSettings())
        mHandler.removeCallbacks(currentTick)
        currentAcquisition.close()
        currentWorker.execute { alarms?.close() }
        currentWorker.shutdown()
        clientMessengers?.keys?.toList()?.forEach(::removeClient)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        BackgroundServiceWatchdog.schedule(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val diagnosticsReceiver = intent?.takeIf { it.action == ACTION_DIAGNOSTICS_CHECK }?.let {
            IntentCompat.getParcelableExtra(
                it,
                EXTRA_DIAGNOSTICS_RECEIVER,
                ResultReceiver::class.java,
            )
        }
        if (!mainNotificationForegroundStarted) {
            diagnosticsReceiver?.send(DIAGNOSTICS_RESULT_FAILED, Bundle.EMPTY)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!BackgroundServiceWatchdog.isServiceDesired(this)) {
            stopMonitoringSession()
            diagnosticsReceiver?.send(DIAGNOSTICS_RESULT_FAILED, Bundle.EMPTY)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (sessions == null) sessions = BatterySessions()
        ratingMonitoring?.start()
        historySamplingSession = true
        serviceDiagnostics.start(this, chargingLimitScope, settings) { latestCurrent }
        if (diagnosticsReceiver != null) {
            historySampling.reconcile()
            update(null, diagnosticsReceiver)
            return START_STICKY
        }
        intent?.getBundleExtra(EXTRA_SETTINGS_SNAPSHOT)?.let { snapshot ->
            alarmSettingsGeneration++
            thresholdAlarmEvaluator.reset()
            applySettingsSnapshot(snapshot)
            snapshot.getBundle(EXTRA_PREDICTOR_SNAPSHOT)?.let(::reloadPredictor)
        }
        historySampling.reconcile()
        configureBatteryCurrent()
        configureChipContent()
        updateChipSwitcher(false)
        // An explicit start can be a legacy widget provider requesting its first render.
        forceWidgetUpdate = true
        update(null)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? {
        return messenger!!.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clientMessengers?.keys?.toList()?.forEach(::removeClient)
        return super.onUnbind(intent)
    }

    private fun registerClient(client: Messenger, generation: Int) {
        val registrations = clientMessengers ?: return
        val old = registrations[client]
        if (old == null) {
            val death = IBinder.DeathRecipient { mHandler.post { removeClient(client) } }
            try {
                client.binder.linkToDeath(death, 0)
            } catch (_: RemoteException) {
                return
            }
            registrations[client] = ClientRegistration(generation, death)
        } else if (old.generation != generation) {
            old.generation = generation
            old.demand = null
            old.token = 0
            scheduleCurrentTick()
        }
        if (!sendClientMessage(
                client,
                RemoteConnection.CLIENT_BATTERY_INFO_UPDATED,
                monitoringBundle(),
                generation,
            )
        ) {
            removeClient(client)
        }
    }

    private fun removeClient(client: Messenger) {
        val registration = clientMessengers?.remove(client) ?: return
        runCatching { client.binder.unlinkToDeath(registration.deathRecipient, 0) }
        scheduleCurrentTick()
    }

    private fun setCurrentDemand(message: Message) {
        val registration = clientMessengers?.get(message.replyTo) ?: return
        if (registration.generation != message.arg1) return
        val token = message.data.getLong("current_token", -1)
        if (token < registration.token || token < 0) return
        registration.token = token
        registration.demand = CurrentDemand.fromBundle(message.data).takeIf {
            BackgroundServiceWatchdog.isServiceDesired(this) && !destroyed
        }
        if (registration.demand != null) {
            sendCurrentTo(message.replyTo, registration)
            refreshCurrent()
        } else scheduleCurrentTick()
    }

    private fun wantsAverageCurrent(): Boolean =
        clientMessengers?.values?.any { it.demand?.preferAverage == true } == true

    private fun scheduleCurrentTick() {
        mHandler.removeCallbacks(currentTick)
        if (destroyed || currentRefreshInFlight) return
        val interval =
            clientMessengers?.values?.mapNotNull { it.demand?.refreshMillis }?.minOrNull() ?: return
        mHandler.postDelayed(currentTick, interval)
    }

    private fun refreshCurrent() {
        if (destroyed || clientMessengers?.values?.none { it.demand != null } != false) return
        if (currentRefreshInFlight) {
            if (wantsAverageCurrent()) currentAcquisition.requestAverage()
            return
        }
        currentRefreshInFlight = true
        mHandler.removeCallbacks(currentTick)
        currentAcquisition.read(wantsAverageCurrent()) { direct ->
            currentRefreshInFlight = false
            if (destroyed || clientMessengers?.values?.none { it.demand != null } != false) {
                return@read
            }
            recordDirectCurrent(direct)
            val needsFallback =
                direct.now == null || (wantsAverageCurrent() && direct.average == null)
            val revision = PrivilegedAccess.accessRevision
            val cached =
                if (needsFallback && PrivilegedAccess.isShellEnabled()) PrivilegedBatteryReader.shared.read() else null
            val allowed =
                PrivilegedAccess.isShellEnabled() && revision == PrivilegedAccess.accessRevision
            publishCurrent(resolveCurrent(direct, cached.takeIf { allowed }))
            scheduleCurrentTick()
            if (needsFallback && PrivilegedAccess.isShellEnabled() &&
                (!currentPrivilegedInFlight || currentPrivilegedRevision != revision)
            ) {
                currentPrivilegedInFlight = true
                currentPrivilegedRevision = revision
                val requestId = ++currentPrivilegedRequestId
                PrivilegedBatteryReader.shared.readWhenReady(false) { reading ->
                    mHandler.post {
                        if (requestId != currentPrivilegedRequestId) return@post
                        currentPrivilegedInFlight = false
                        val allowed =
                            PrivilegedAccess.isShellEnabled() && revision == PrivilegedAccess.accessRevision
                        if (!destroyed && allowed && clientMessengers?.values?.any { it.demand != null } == true) {
                            val fallback = reading ?: PrivilegedBatteryReader.shared.read()
                            publishCurrent(resolveCurrent(latestDirectCurrent, fallback))
                        }
                    }
                }
            }
        }
    }

    private fun recordDirectCurrent(sample: CurrentSample): Long {
        if (sample !== latestDirectCurrent) {
            latestDirectCurrent = sample
            currentRequestId++
        }
        return currentRequestId
    }

    private fun resolveCurrent(direct: CurrentSample, fallback: PrivilegedBatteryReading?): CurrentSample {
        fun privileged(average: Boolean): BatteryCurrentReading? {
            val key = if (average) "current_average" else "current_now"
            val raw = if (average) fallback?.currentAverageUa else fallback?.currentNowUa
            return raw?.let {
                BatteryCurrentReading(
                    it,
                    fallback?.fieldSources?.get(key),
                    fallback?.fieldMeasurementTimes?.get(key),
                )
            }
        }
        return CurrentSample(direct.now ?: privileged(false), direct.average ?: privileged(true))
    }

    private fun publishCurrent(sample: CurrentSample, requestId: Long = currentRequestId) {
        if (requestId < currentRequestId) return
        fun newer(next: BatteryCurrentReading?, previous: BatteryCurrentReading?): BatteryCurrentReading? {
            val nextElapsed = next?.acquiredAt?.elapsedMillis
            val previousElapsed = previous?.acquiredAt?.elapsedMillis
            return if (nextElapsed != null && previousElapsed != null &&
                nextElapsed < previousElapsed
            ) previous else next
        }

        val accepted = CurrentSample(
            newer(sample.now, latestCurrent.now),
            newer(sample.average, latestCurrent.average),
        )
        if (accepted == latestCurrent) return
        latestCurrent = accepted
        currentSequence++
        clientMessengers?.toList()?.forEach { (client, registration) ->
            if (registration.demand != null) sendCurrentTo(client, registration)
        }
    }

    private fun sendCurrentTo(client: Messenger, registration: ClientRegistration) {
        val bundle = latestCurrent.toBundle().apply {
            putString(MonitoringConnection.FIELD_PROCESS_ID, monitoringProcessId)
            putLong("current_sequence", currentSequence)
            putLong("current_token", registration.token)
        }
        if (!sendClientMessage(
                client,
                RemoteConnection.CLIENT_CURRENT_UPDATED,
                bundle,
                registration.generation,
            )
        ) {
            removeClient(client)
        }
    }

    private class MessageHandler(private val bis: BatteryInfoService) : Handler(Looper.getMainLooper()) {
        override fun handleMessage(incoming: Message) {
            when (incoming.what) {
                RemoteConnection.SERVICE_CLIENT_CONNECTED -> sendClientMessage(
                    incoming.replyTo,
                    RemoteConnection.CLIENT_SERVICE_CONNECTED,
                    Bundle().apply {
                        putString(MonitoringConnection.FIELD_PROCESS_ID, bis.monitoringProcessId)
                    },
                    incoming.arg1,
                )

                RemoteConnection.SERVICE_REGISTER_CLIENT -> bis.registerClient(
                    incoming.replyTo,
                    incoming.arg1,
                )

                RemoteConnection.SERVICE_UNREGISTER_CLIENT -> {
                    if (clientMessengers?.get(incoming.replyTo)?.generation == incoming.arg1) {
                        bis.removeClient(incoming.replyTo)
                    }
                }

                RemoteConnection.SERVICE_SET_CURRENT_DEMAND -> bis.setCurrentDemand(incoming)

                RemoteConnection.SERVICE_REFRESH_CURRENT -> {
                    val registration = clientMessengers?.get(incoming.replyTo)
                    if (registration?.generation == incoming.arg1 && registration.demand != null &&
                        registration.token == incoming.data.getLong(
                            "current_token",
                            -1,
                        )
                    ) bis.refreshCurrent()
                }

                RemoteConnection.SERVICE_RELOAD_SETTINGS -> bis.reloadSettings(incoming.data)

                RemoteConnection.SERVICE_RELOAD_DEVICE_DATA -> {
                    bis.reloadPredictor(incoming.data.getBundle(EXTRA_PREDICTOR_SNAPSHOT))
                    bis.reloadSettings(incoming.data)
                }

                else -> super.handleMessage(incoming)
            }
        }
    }

    internal class RemoteConnection(
        private val clientMessenger: Messenger?,
        private val generation: () -> Int = { 0 },
        private val onConnected: () -> Unit = {},
        private val onDisconnected: () -> Unit = {},
    ) : ServiceConnection {
        companion object {
            const val SERVICE_CLIENT_CONNECTED: Int = 0
            const val SERVICE_REGISTER_CLIENT: Int = 1
            const val SERVICE_UNREGISTER_CLIENT: Int = 2
            const val SERVICE_RELOAD_SETTINGS: Int = 3
            const val SERVICE_RELOAD_DEVICE_DATA: Int = 5
            const val SERVICE_SET_CURRENT_DEMAND: Int = 6
            const val SERVICE_REFRESH_CURRENT: Int = 7

            const val CLIENT_SERVICE_CONNECTED: Int = 0
            const val CLIENT_BATTERY_INFO_UPDATED: Int = 1
            const val CLIENT_CURRENT_UPDATED: Int = 2

            const val CLIENT_ALARM_TRIGGERED: Int = 3
        }

        var serviceMessenger: Messenger? = null

        override fun onServiceConnected(name: ComponentName?, iBinder: IBinder?) {
            serviceMessenger = Messenger(iBinder)
            onConnected()

            val outgoing = Message.obtain()
            outgoing.what = SERVICE_CLIENT_CONNECTED
            outgoing.arg1 = generation()
            outgoing.replyTo = clientMessenger
            try {
                serviceMessenger!!.send(outgoing)
            } catch (_: RemoteException) {
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            onDisconnected()
        }
    }

    private fun loadSettingsFiles() {
        settings = monitoringSettings()
        spService = getSharedPreferences(SettingsContract.SP_SERVICE_FILE, MODE_PRIVATE)
    }

    private fun reloadSettings(settingsSnapshot: Bundle?) {
        forceWidgetUpdate = true
        alarmSettingsGeneration++
        thresholdAlarmEvaluator.reset()
        loadSettingsFiles()
        settingsSnapshot?.let(::applySettingsSnapshot)
        historySampling.reconcile()
        configureBatteryCurrent()
        configureChipContent()

        DisplayStrings.setResources(res)

        applyNewSettings()
    }

    private fun reloadPredictor(snapshot: Bundle?) {
        if (snapshot != null && !SettingsSnapshot.apply(
                getSharedPreferences(Predictor.STORE_NAME, MODE_PRIVATE),
                snapshot,
            )
        ) {
            Log.e(LOG_TAG, "Failed to apply imported predictor data")
            return
        }
        predictor = Predictor(this)
    }

    private fun applySettingsSnapshot(snapshot: Bundle) {
        forceWidgetUpdate = true
        if (!applyMonitoringSnapshot(
                this,
                settings,
                snapshot,
            )
        ) {
            Log.e(LOG_TAG, "Failed to apply cross-process settings snapshot")
        }
    }

    private fun configureVitalSigns() {
        vitalSignsContent = settings.getStringSet(
            SettingsContract.KEY_VITAL_SIGNS_CONTENT,
            SettingsContract.DEFAULT_VITAL_SIGNS_CONTENT,
        )?.toSet() ?: SettingsContract.DEFAULT_VITAL_SIGNS_CONTENT
        vitalSignsOrder = VitalSignsOrder.parse(
            settings.getString(SettingsContract.KEY_VITAL_SIGNS_ORDER, null),
        )
    }

    private fun configureBatteryCurrent() {
        configureVitalSigns()
        val access = PrivilegedAccessSettings.read(settings)
        if (access.shizuku) PrivilegedAccess.enableShizukuMultiProcessSupport(this)
        PrivilegedAccess.setEnabled(access)
        if (currentAccessRevision != PrivilegedAccess.accessRevision) {
            currentAccessRevision = PrivilegedAccess.accessRevision
            publishCurrent(CurrentSample(null, null))
        }
        val multiplier = settings.getString(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER, "1")
        BatteryCurrent.setMultiplier(multiplier?.toIntOrNull() ?: 1)
        chargingLimit.refresh()
    }

    private fun configureChipContent() {
        chipContent = settings.getStringSet(
            SettingsContract.KEY_CHIP_CONTENT,
            SettingsContract.DEFAULT_CHIP_CONTENT,
        )?.filterTo(linkedSetOf()) { it in SettingsContract.ALL_CHIP_CONTENT }
            ?.ifEmpty { SettingsContract.DEFAULT_CHIP_CONTENT }
            ?: SettingsContract.DEFAULT_CHIP_CONTENT
        chipContentOrder = ChipContentOrder.parse(
            settings.getString(SettingsContract.KEY_CHIP_CONTENT_ORDER, null),
        )
    }

    private fun applyNewSettings() {
        chipContentIndex = 0
        setUpChannels()
        registerReceiver(mBatteryInfoReceiver, batteryChanged)
        updateChipSwitcher(false)
        update(null)
    }

    private fun updateChipSwitcher(chipActive: Boolean) {
        if (!chipActive || selectedChipContent().size < 2) {
            mHandler.removeCallbacks(runChipSwitch)
            chipSwitchScheduled = false
        } else if (!chipSwitchScheduled) {
            chipSwitchScheduled = true
            mHandler.postDelayed(runChipSwitch, chipSwitchingIntervalMillis())
        }
    }

    private val mBatteryInfoReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent) {
            if (Intent.ACTION_BATTERY_CHANGED != intent.action) return

            update(intent)
        }
    }

    private fun sdkVersioning() {
        val spsEditor = spService.edit()
        val settingsEditor = settings.edit()

        spsEditor.putInt(LAST_SDK_API, Build.VERSION.SDK_INT)

        spsEditor.apply()
        settingsEditor.apply()
    }

    private fun batteryFields(
        intent: Intent?,
        acquiredAt: BatteryMeasurementTime,
        includeSysfs: Boolean,
    ): Triple<Map<String, Int>, String?, Map<String, BatteryMeasurementTime>> {
        val fields = BATTERY_READING_FIELDS.filter { intent?.hasExtra(it) == true }
            .associateWith { intent!!.getIntExtra(it, Int.MIN_VALUE) }.toMutableMap()
        var voltageSource = "ACTION_BATTERY_CHANGED / voltage".takeIf {
            BatteryInfo.EXTRA_VOLTAGE in fields
        }
        val times = fields.keys.associateWith { acquiredAt }.toMutableMap()
        val voltageReadAt = BatteryMeasurementTime.now()
        if (includeSysfs) voltageResolver.resolve(fields[BatteryInfo.EXTRA_VOLTAGE] ?: 0)?.let {
            fields[BatteryInfo.EXTRA_VOLTAGE] = it.millivolts
            voltageSource = it.sourceDetail
            times[BatteryInfo.EXTRA_VOLTAGE] =
                if (it.source == BatteryVoltageSource.BROADCAST) acquiredAt else voltageReadAt
        }
        return Triple(fields, voltageSource, times)
    }

    private fun applyBatteryIntent(intent: Intent?) {
        if (intent != null) {
            val (fields, voltageSource, times) = batteryFields(
                intent,
                BatteryMeasurementTime.now(),
                includeSysfs = false,
            )
            applyBatteryFields(fields, null, voltageSource, times)
        }
    }

    private fun applyBatteryFields(
        fields: Map<String, Int>,
        fallback: PrivilegedBatteryReading?,
        voltageSource: String?,
        times: Map<String, BatteryMeasurementTime>,
    ): Map<String, Int> {
        val merged = mergeBatteryFields(fields, fallback)
        missingMonitorFields = missingBatteryFields(merged)
        val resolved = Intent(Intent.ACTION_BATTERY_CHANGED)
        merged.forEach { (key, value) ->
            resolved.putExtra(
                key,
                value,
            )
        }
        info!!.load(
            resolved,
            mergeBatteryFieldSources(fields, fallback, voltageSource),
            mergeBatteryFieldMeasurementTimes(fields, fallback, times),
        )
        return merged
    }

    private fun stopBatterySession() {
        sessions?.stop(spService)
        sessions = null
    }

    private fun update(
        intent: Intent?,
        diagnosticsReceiver: ResultReceiver? = null,
        historySampleWakeLock: PowerManager.WakeLock? = null,
    ) {
        if (sessions == null) {
            diagnosticsReceiver?.send(DIAGNOSTICS_RESULT_FAILED, Bundle.EMPTY)
            historySampleWakeLock?.release()
            return
        }
        val acquiredAt = BatteryMeasurementTime.now()
        val batteryIntent = try {
            intent ?: registerReceiver(null, batteryChanged)
        } catch (error: RuntimeException) {
            if (diagnosticsReceiver == null) throw error
            Log.e(LOG_TAG, "Diagnostic battery acquisition failed", error)
            null
        }
        if (diagnosticsReceiver != null && batteryIntent == null) {
            diagnosticsReceiver.send(DIAGNOSTICS_RESULT_FAILED, Bundle.EMPTY)
            return
        }
        serviceDiagnostics.battery(batteryIntent, acquiredAt, intent != null)
        pendingBatteryUpdates.addLast(
            PendingBatteryUpdate(
                batteryIntent?.let(::Intent) ?: Intent(Intent.ACTION_BATTERY_CHANGED),
                acquiredAt,
                diagnosticsReceiver,
                historySampleWakeLock,
            ),
        )
        if (deferredUpdate != null && !canAwaitLimit(pendingBatteryUpdates.last)) onLimitUpdated()
        else processNextBatteryUpdate()
    }

    private var deferredUpdate: Runnable? = null

    private fun onLimitUpdated() {
        val deferred = deferredUpdate ?: return update(null)
        mHandler.removeCallbacks(deferred)
        deferred.run()
    }

    // Check at delivery because the limit can expire while the battery fields are being acquired.
    // Equivalent broadcasts share one deadline. A different sample releases the queue immediately.
    internal fun postBatteryUpdate(pending: PendingBatteryUpdate, deliver: (ChargingLimitReading?) -> Unit) {
        mHandler.post {
            val limit = pending.currentLimit()
            if (limit?.awaitingResult == true &&
                canAwaitLimit(pending) && pendingBatteryUpdates.all(::canAwaitLimit)
            ) {
                deferredUpdate = Runnable {
                    deferredUpdate = null
                    deliver(pending.currentLimit())
                }.also { mHandler.postDelayed(it, CHARGING_LIMIT_CACHE_MS) }
            } else deliver(limit)
        }
    }

    private fun canAwaitLimit(next: PendingBatteryUpdate): Boolean =
        next.diagnosticsReceiver == null && next.historySampleWakeLock == null &&
            info?.continuesHold(next.intent) == true

    // Read before recording this sample so a restart cannot supply its own evidence of an unplug.
    internal fun prepareUnplugRecovery(pending: PendingBatteryUpdate): Boolean {
        val session = sessions
        val plugged = pending.intent.getIntExtra("plugged", BatteryInfo.PLUGGED_UNKNOWN)
        val logging = settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)
        val lookup = if (logging && plugged == BatteryInfo.PLUGGED_UNPLUGGED) {
            session?.unplugLookup(pending.acquiredAt, historyBootCount, spService)
        } else null
        if (session == null || lookup == null) return false
        monitoringPersistence.execute {
            val recovered = try {
                lookup(logDb ?: LogDatabase(applicationContext).also { logDb = it })
            } catch (error: Exception) {
                Log.w(LOG_TAG, "Could not read the last unplug from history", error)
                null
            }
            mHandler.post {
                val stillLogging = settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)
                if (!destroyed && sessions === session && stillLogging) {
                    session.recoveredUnplug = recovered
                }
                resolvingBatteryUpdate = false
                processNextBatteryUpdate()
            }
        }
        return true
    }

    private fun processNextBatteryUpdate() {
        if (destroyed || resolvingBatteryUpdate || pendingBatteryUpdates.isEmpty()) return
        resolvingBatteryUpdate = true
        if (monitoringSequence == 0L && prepareUnplugRecovery(pendingBatteryUpdates.first)) return
        acquireBatteryUpdate(pendingBatteryUpdates.removeFirst())
    }

    private fun acquireBatteryUpdate(pending: PendingBatteryUpdate) {
        val settingsGeneration = alarmSettingsGeneration
        currentWorker.execute {
            if (destroyed) return@execute
            try {
                val (fields, voltageSource, fieldTimes) = batteryFields(
                    pending.intent,
                    pending.acquiredAt,
                    includeSysfs = true,
                )
                val remainingChargeTime = BatteryMeasurementTime.now()
                val remainingCharge = remainingChargeReader.readMicroAmpHours()
                val times = if (remainingCharge != null) {
                    fieldTimes + ("charge_counter" to remainingChargeTime)
                } else fieldTimes
                val alarmSnapshot = try {
                    val database = alarms ?: AlarmDatabase(applicationContext).also { alarms = it }
                    database.getSnapshot()
                } catch (error: Exception) {
                    Log.e(LOG_TAG, "Could not read alarm rules", error)
                    null
                }
                mHandler.post {
                    if (destroyed) pending.diagnosticsReceiver?.send(
                        DIAGNOSTICS_RESULT_FAILED,
                        Bundle.EMPTY,
                    )
                    else completeBatteryUpdate(
                        pending,
                        fields,
                        voltageSource,
                        times,
                        remainingCharge,
                    ) {
                        if (settingsGeneration == alarmSettingsGeneration) alarmSnapshot
                        else {
                            Log.i(
                                LOG_TAG,
                                "Skipping alarm evaluation because settings changed during acquisition",
                            )
                            null
                        }
                    }
                }
            } catch (error: Exception) {
                Log.e(LOG_TAG, "Could not acquire battery readings", error)
                pending.historySampleWakeLock?.release()
                mHandler.post {
                    pending.diagnosticsReceiver?.send(DIAGNOSTICS_RESULT_FAILED, Bundle.EMPTY)
                    resolvingBatteryUpdate = false
                    if (!destroyed) processNextBatteryUpdate()
                }
            }
        }
    }

    private fun completeBatteryUpdate(
        pending: PendingBatteryUpdate,
        fields: Map<String, Int>,
        voltageSource: String?,
        times: Map<String, BatteryMeasurementTime>,
        remainingCharge: Long?,
        currentAlarmSnapshot: () -> AlarmSnapshot?,
    ) {
        currentAcquisition.read(wantsAverageCurrent()) { direct ->
            if (destroyed) {
                pending.diagnosticsReceiver?.send(DIAGNOSTICS_RESULT_FAILED, Bundle.EMPTY)
                return@read
            }
            val requestId = recordDirectCurrent(direct)
            if (direct.now != null || direct.average != null) {
                publishCurrent(direct)
                scheduleCurrentTick()
            }
            val needsFallback =
                missingBatteryFields(fields).isNotEmpty() || remainingCharge == null ||
                    (direct.now == null && PrivilegedAccess.isShellEnabled())
            val revision = PrivilegedAccess.accessRevision
            val complete: (PrivilegedBatteryReading?) -> Unit = { reading ->
                postBatteryUpdate(pending) { limit ->
                    try {
                        if (limit == null) {
                            pending.diagnosticsReceiver?.send(
                                DIAGNOSTICS_RESULT_FAILED,
                                Bundle.EMPTY,
                            )
                            return@postBatteryUpdate
                        }
                        val allowed =
                            PrivilegedAccess.isMonitoringEnabled() && revision == PrivilegedAccess.accessRevision
                        val fallback = reading.takeIf { allowed }
                        val current = resolveCurrent(direct, fallback)
                        if (current.now != null || current.average != null) {
                            publishCurrent(current, requestId)
                            scheduleCurrentTick()
                        }
                        updateResolved(
                            fields,
                            fallback,
                            current.now,
                            remainingCharge,
                            pending.acquiredAt,
                            limit,
                            voltageSource,
                            times,
                            currentAlarmSnapshot(),
                        )
                        pending.diagnosticsReceiver?.send(
                            DIAGNOSTICS_RESULT_OK,
                            Bundle().apply {
                                putLong(DIAGNOSTICS_RESULT_TIMESTAMP, SystemClock.elapsedRealtime())
                                putString(
                                    MonitoringConnection.FIELD_PROCESS_ID,
                                    monitoringProcessId,
                                )
                                putLong(MonitoringConnection.FIELD_SEQUENCE, monitoringSequence)
                            },
                        )
                    } catch (error: Exception) {
                        Log.e(LOG_TAG, "Battery monitoring update failed", error)
                        pending.diagnosticsReceiver?.send(DIAGNOSTICS_RESULT_FAILED, Bundle.EMPTY)
                    } finally {
                        pending.historySampleWakeLock?.let { lock ->
                            monitoringPersistence.execute { lock.release() }
                        }
                        resolvingBatteryUpdate = false
                        processNextBatteryUpdate()
                    }
                }
            }
            if (pending.diagnosticsReceiver != null) {
                complete(PrivilegedBatteryReader.shared.cached())
            } else if (needsFallback && PrivilegedAccess.isMonitoringEnabled()) {
                PrivilegedBatteryReader.shared.readWhenReady(
                    allowCached = false,
                    onResult = complete,
                )
            } else complete(null)
        }
    }

    private fun updateResolved(
        fields: Map<String, Int>,
        fallback: PrivilegedBatteryReading?,
        current: BatteryCurrentReading?,
        remainingCharge: Long?,
        acquiredAt: BatteryMeasurementTime,
        limitReading: ChargingLimitReading,
        voltageSource: String?,
        times: Map<String, BatteryMeasurementTime>,
        alarmSnapshot: AlarmSnapshot?,
    ) {
        monitoredCurrent = current
        now = acquiredAt.wallMillis
        val observedElapsed = acquiredAt.elapsedMillis ?: SystemClock.elapsedRealtime()
        spsEditor = spService.edit()
        updatedLasts = false

        val resolvedFields = applyBatteryFields(fields, fallback, voltageSource, times)
        observedElapsedMillis = observedElapsed
        sessions!!.observe(info!!, observedElapsed, now, historyBootCount, spService, spsEditor!!)
        info!!.remainingChargeUah = remainingCharge ?: fallback?.remainingChargeUah
        val remainingChargeSource = if (remainingCharge != null) {
            "BatteryManager / BATTERY_PROPERTY_CHARGE_COUNTER"
        } else fallback?.fieldSources?.get("charge_counter")
            ?.takeIf { fallback.remainingChargeUah != null }
        if (remainingChargeSource != null) {
            info!!.fieldSources += "charge_counter" to remainingChargeSource
        }
        val chargeTime = if (remainingCharge != null) times["charge_counter"]
        else fallback?.fieldMeasurementTimes?.get("charge_counter")
            ?.takeIf { fallback.remainingChargeUah != null }
        if (chargeTime != null) info!!.fieldMeasurementTimes += "charge_counter" to chargeTime
        recordHistory(resolvedFields, observedElapsed, remainingChargeSource, chargeTime?.elapsedMillis)

        predictor!!.setPredictionType(
            settings.getString(
                SettingsContract.KEY_PREDICTION_TYPE,
                DisplayStrings.defaultPredictionType,
            )!!,
        )
        info!!.chargingTargetPending = limitReading.awaitingResult
        val resolvedTargets = predictor!!.update(info!!, limitReading.state)
        val targetUpdate = TargetAlarmUpdate(info!!, resolvedTargets, limitReading)
        val targetAlarmResult = targetAlarmEvaluator.evaluate(targetUpdate)
        info!!.prediction.updateRelativeTime()
        info!!.fullRangePrediction.updateRelativeTime()
        serviceDiagnostics.resolved(info!!, limitReading, missingMonitorFields)

        val widgetSnapshot = WidgetSnapshot.fromBatteryInfo(info!!, currentMicroAmps, now)
        val sameHold = widgetSnapshot.sameDeviceLimitHold(lastWidgetSnapshot)
        if (statusHasChanged()) handleUpdateWithChangedStatus(sameHold)
        else handleUpdateWithSameStatus()

        val notification = if (widgetSnapshot.deviceLimitReached) {
            LimitNotification(widgetSnapshot, statusMinutes(), shouldRequestLiveUpdateChip())
        } else null
        if (forceWidgetUpdate || !mainNotificationForegroundStarted ||
            notification?.equivalentTo(lastLimitNotification) != true
        ) {
            lastLimitNotification = if (startForegroundWithRetry()) notification else null
        }

        if (alarmSnapshot != null) handleAlarms(targetAlarmResult, targetUpdate, alarmSnapshot)
        else thresholdAlarmEvaluator.reset()

        if (forceWidgetUpdate || !sameHold) updateWidgets(info)
        lastWidgetSnapshot = widgetSnapshot
        WidgetUpdateDispatcher.publish(this, widgetSnapshot, force = forceWidgetUpdate)
        forceWidgetUpdate = false

        syncSpsEditor()

        monitoringSequence++
        for ((messenger, registration) in clientMessengers!!.toList()) {
            if (!sendClientMessage(
                    messenger,
                    RemoteConnection.CLIENT_BATTERY_INFO_UPDATED,
                    monitoringBundle(),
                    registration.generation,
                )
            ) removeClient(messenger)
        }

        recordServiceHeartbeat()
        mHandler.removeCallbacks(runPredictorUpdate)
        if (pendingBatteryUpdates.isEmpty()) {
            val nextUpdateDelay =
                if (settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)) {
                    historySampler?.nextUpdateDelay(SystemClock.elapsedRealtime(), observedElapsed)
                        ?: HISTORY_SAMPLE_INTERVAL_MS
                } else HISTORY_SAMPLE_INTERVAL_MS
            mHandler.postDelayed(runPredictorUpdate, nextUpdateDelay)
        }
    }

    private fun setUpMinimalForegroundChannel() {
        if (mNotificationManager == null) return
        NotificationChannels.ensureForegroundChannelCreated(this)
    }

    private fun startForegroundImmediately(): Boolean {
        val notification: Notification = NotificationCompat.Builder(this, CHAN_ID_MAIN)
            .setSmallIcon(R.drawable.ic_notification_brand)
            .setContentTitle(getString(R.string.background_service_starting)).setOngoing(true)
            .setShowWhen(false).build()

        try {
            startForegroundWithNotification(notification)
            mainNotificationForegroundStarted = true
            return true
        } catch (_: RuntimeException) {
            try {
                setUpMinimalForegroundChannel()
                startForegroundWithNotification(notification)
                mainNotificationForegroundStarted = true
                return true
            } catch (retryError: RuntimeException) {
                Log.e(LOG_TAG, "Unable to enter foreground mode during service startup", retryError)
                return false
            }
        }
    }

    private fun startForegroundWithRetry(): Boolean {
        lastLimitNotification = null
        var posted = true
        var requestLiveUpdate = shouldRequestLiveUpdateChip()
        var mainNotification = prepareNotification(requestLiveUpdate)

        try {
            if (mainNotificationForegroundStarted) {
                mNotificationManager!!.notify(NOTIFICATION_PRIMARY, mainNotification)
            } else {
                startForegroundWithNotification(mainNotification)
                mainNotificationForegroundStarted = true
            }
        } catch (_: RuntimeException) {
            try {
                setUpChannels()
                requestLiveUpdate = shouldRequestLiveUpdateChip()
                mainNotification = prepareNotification(requestLiveUpdate)

                if (mainNotificationForegroundStarted) {
                    mNotificationManager!!.notify(NOTIFICATION_PRIMARY, mainNotification)
                } else {
                    startForegroundWithNotification(mainNotification)
                    mainNotificationForegroundStarted = true
                }
            } catch (retryError: RuntimeException) {
                Log.e(LOG_TAG, "Unable to enter foreground mode", retryError)
                posted = false
            }
        }

        updateCompanionMainNotification(requestLiveUpdate)
        updateChipSwitcher(requestLiveUpdate && mainNotificationForegroundStarted)
        return posted
    }

    private fun startForegroundWithNotification(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_PRIMARY,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_PRIMARY, notification)
        }
    }

    private fun updateWidgets(info: BatteryInfo?) {
        var circleBitmap: Bitmap? = null
        var batteryBitmap: Bitmap? = null

        for (widgetId in widgetIds) {
            val rv: RemoteViews?

            val awpInfo: AppWidgetProviderInfo =
                widgetManager!!.getAppWidgetInfo(widgetId) ?: continue

            if (awpInfo.provider != ComponentName(
                    this,
                    BatteryInfoAppWidgetProvider::class.java,
                ) && awpInfo.provider != ComponentName(this, FullAppWidgetProvider::class.java)
            ) continue
            val initLayout = awpInfo.initialLayout

            if (initLayout == R.layout.circle_app_widget) {
                rv = RemoteViews(packageName, R.layout.circle_app_widget)

                if (info == null) rv.setImageViewResource(
                    R.id.circle_widget_image_view,
                    R.drawable.empty,
                )
                else {
                    val bitmap = circleBitmap ?: circleBackground.draw(info.percent, -0x865c01)
                        .also { circleBitmap = it }
                    rv.setImageViewBitmap(R.id.circle_widget_image_view, bitmap)
                }
            } else {
                rv = RemoteViews(packageName, R.layout.full_app_widget)

                if (info == null) {
                    rv.setImageViewResource(R.id.battery_level_view, R.drawable.empty)
                    rv.setTextViewText(R.id.fully_charged, "")
                    rv.setTextViewText(R.id.time_remaining, "")
                    rv.setTextViewText(R.id.until_what, "")
                } else {
                    val bitmap =
                        batteryBitmap ?: batteryLevel.draw(info.percent, DisplayStrings.accentColor)
                            .also { batteryBitmap = it }
                    rv.setImageViewBitmap(R.id.battery_level_view, bitmap)

                    if (info.prediction.whatHappened == BatteryInfo.Prediction.NONE ||
                        info.chargingRestricted
                    ) {
                        rv.setTextViewText(
                            R.id.fully_charged,
                            DisplayStrings.timeRemaining(info, longDurationFormat()),
                        )
                        rv.setTextViewText(R.id.time_remaining, "")
                        rv.setTextViewText(R.id.until_what, "")
                    } else {
                        rv.setTextViewText(R.id.fully_charged, "")
                        rv.setTextViewText(
                            R.id.time_remaining,
                            DisplayStrings.timeRemaining(info, longDurationFormat()),
                        )
                        rv.setTextViewText(R.id.until_what, DisplayStrings.untilWhat(info))
                    }
                }
            }

            if (info == null) rv.setTextViewText(R.id.level, "XX" + DisplayStrings.percentSymbol)
            else rv.setTextViewText(R.id.level, "" + info.percent + DisplayStrings.percentSymbol)

            rv.setOnClickPendingIntent(R.id.widget_layout, currentInfoPendingIntent)
            try {
                widgetManager!!.updateAppWidget(widgetId, rv)
            } catch (_: Exception) {
            }
        }
    }

    private fun syncSpsEditor() {
        spsEditor!!.apply()

        info!!.lastPlugged = info!!.plugged
        if (updatedLasts) {
            info!!.lastStatusCtm = now
            info!!.lastStatusElapsedMillis = observedElapsedMillis
            info!!.lastStatus = info!!.status
            info!!.lastPercent = if (info!!.hasValidLevel) info!!.percent else -1
            updatedLasts = false
        }
    }

    private fun prepareNotification(requestLiveUpdateChip: Boolean): Notification {
        mainNotificationTopLine = lineFor(SettingsContract.KEY_TOP_LINE)
        mainNotificationBottomLine = lineFor(SettingsContract.KEY_BOTTOM_LINE)

        val channelId: String = if (requestLiveUpdateChip) CHAN_ID_LIVE_UPDATE else CHAN_ID_MAIN
        val nb = NotificationCompat.Builder(this, channelId)

        val icon = if (requestLiveUpdateChip) {
            R.drawable.ic_notification_brand
        } else {
            nb.extras.putBoolean(NotificationCompat.EXTRA_PREFER_SMALL_ICON, true)
            iconForLegacyMainNotification()
        }
        nb.setSmallIcon(icon).setOngoing(true).setWhen(0).setShowWhen(false)
            .setContentIntent(currentInfoPendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        nb.setContentTitle(mainNotificationTopLine).setContentText(mainNotificationBottomLine)

        val expandedEnabled = if (requestLiveUpdateChip) {
            isExpandedLiveUpdateDetailsEnabled()
        } else {
            isExpandedNotificationDetailsEnabled()
        }
        if (expandedEnabled) {
            val detailedVitals = vitalStatsDetailed()
            if (detailedVitals.isNotEmpty()) {
                nb.setStyle(NotificationCompat.BigTextStyle().bigText(detailedVitals))
            }
        }

        if (requestLiveUpdateChip) {
            var text = chipContentText()
            if (shouldShowChipChargingIndicator()) {
                text = "⚡$text"
            }

            nb.setRequestPromotedOngoing(true).setShortCriticalText(text)
        }

        val notification = nb.build()
        if (requestLiveUpdateChip) {
            val promotable = NotificationCompat.hasPromotableCharacteristics(notification)
            val promotionAllowed =
                NotificationManagerCompat.from(this).canPostPromotedNotifications()
            Log.d(
                LOG_TAG,
                ("Live Update: promotable=$promotable, promotionAllowed=$promotionAllowed"),
            )
        }

        return notification
    }

    private fun prepareCompanionMainNotification(): Notification {
        val nb = Notification.Builder(this, CHAN_ID_MAIN)

        nb.extras.putBoolean(NotificationCompat.EXTRA_PREFER_SMALL_ICON, true)

        nb.setSmallIcon(iconForLegacyMainNotification()).setOngoing(true).setWhen(0)
            .setShowWhen(false).setContentIntent(currentInfoPendingIntent)
            .setVisibility(Notification.VISIBILITY_PUBLIC).setContentTitle(mainNotificationTopLine)
            .setContentText(mainNotificationBottomLine)

        if (isExpandedNotificationDetailsEnabled()) {
            val detailedVitals = vitalStatsDetailed()
            if (detailedVitals.isNotEmpty()) {
                nb.style = Notification.BigTextStyle().bigText(detailedVitals)
            }
        }

        return nb.build()
    }

    private fun updateCompanionMainNotification(requestLiveUpdate: Boolean) {
        if (!requestLiveUpdate || !shouldKeepMainNotificationWithLiveUpdate()) {
            mNotificationManager!!.cancel(NOTIFICATION_MAIN_COMPANION)
            return
        }

        mNotificationManager!!.notify(
            NOTIFICATION_MAIN_COMPANION,
            prepareCompanionMainNotification(),
        )
    }

    private fun contentPreference(): String {
        val content = settings.getString(
            SettingsContract.KEY_ICON_CONTENT,
            res.getString(R.string.default_icon_content),
        )
        return if (CONTENT_TEMPERATURE == content) CONTENT_TEMPERATURE else CONTENT_PERCENTAGE
    }

    private fun roundedTemperatureValue(): Int {
        val convertF = settings.temperatureUnit(
            res.getString(R.string.default_temperature_unit),
        ).convertToFahrenheit
        var temp = info!!.temperature / 10.0
        if (convertF) temp = temp * 9.0 / 5.0 + 32.0
        return temp.roundToInt()
    }

    private fun iconContentValue(content: String?): Int {
        if (CONTENT_TEMPERATURE == content) {
            return roundedTemperatureValue()
        }
        return info!!.percent
    }

    private fun maxIconContentValue(content: String?): Int {
        return if (CONTENT_TEMPERATURE == content) 150 else 100
    }

    private fun selectedChipContent(): List<String> = chipContentOrder.filter { it in chipContent }.ifEmpty {
        listOf(SettingsContract.CHIP_CONTENT_PERCENTAGE)
    }

    private fun batteryPowerText(compact: Boolean = false): String? {
        val milliAmps = currentMicroAmps?.let { BatteryCurrent.scaleMicroAmps(it) }
        return BatteryCurrent.powerWatts(info?.voltage, milliAmps)?.let {
            BatteryCurrent.formatWatts(it, res.configuration.locales[0], compact)
        }
    }

    private fun chipContentText(): String {
        val selectedContent = selectedChipContent()
        val content = selectedContent[chipContentIndex % selectedContent.size]
        return when (content) {
            SettingsContract.CHIP_CONTENT_TEMPERATURE -> {
                val convertF = settings.temperatureUnit(
                    res.getString(R.string.default_temperature_unit),
                ).convertToFahrenheit
                DisplayStrings.formatTemp(info!!.temperature, convertF, false)
            }

            SettingsContract.CHIP_CONTENT_VOLTAGE -> {
                info!!.voltage?.let { DisplayStrings.formatVoltage(it) } ?: "—"
            }

            SettingsContract.CHIP_CONTENT_CURRENT -> {
                currentMicroAmps?.let { BatteryCurrent.scaleMicroAmps(it) }?.let {
                    BatteryCurrent.formatMilliAmps(it, res.configuration.locales[0]) + "\u00A0mA"
                } ?: "—"
            }

            SettingsContract.CHIP_CONTENT_POWER -> batteryPowerText(compact = true) ?: "—"

            SettingsContract.CHIP_CONTENT_CHARGE -> {
                info!!.remainingChargeUah?.let { remainingChargeUah ->
                    getString(
                        R.string.remaining_charge_value,
                        DisplayStrings.formatChargeCompact(remainingChargeUah),
                    )
                } ?: "—"
            }

            else -> info!!.percent.toString() + "%"
        }
    }

    private fun chipSwitchingIntervalMillis(): Long {
        val seconds = settings.getString(
            SettingsContract.KEY_CHIP_SWITCHING_INTERVAL,
            "5",
        )?.toLongOrNull()?.coerceIn(1L, 3600L) ?: 5L
        return seconds * 1000L
    }

    private fun liveUpdateMode(): String {
        val mode: String = settings.getString(
            SettingsContract.KEY_LIVE_UPDATE_DISPLAY,
            res.getString(R.string.default_live_update_display_mode),
        )!!

        if (LIVE_UPDATE_MODE_ALWAYS == mode || LIVE_UPDATE_MODE_CHARGING == mode || LIVE_UPDATE_MODE_NEVER == mode) {
            return mode
        }

        return LIVE_UPDATE_MODE_CHARGING
    }

    private fun shouldRequestLiveUpdateChip(): Boolean {
        if (!supportsLiveUpdates()) return false
        val manager = mNotificationManager ?: return false
        return shouldRequestLiveUpdate(
            supported = true,
            enabledInSystem = manager.areNotificationsEnabled() && (
                manager.getNotificationChannel(
                    CHAN_ID_LIVE_UPDATE,
                )?.importance
                    ?: NotificationManager.IMPORTANCE_NONE
                ) != NotificationManager.IMPORTANCE_NONE &&
                isLiveUpdateEnabledInSystem(
                    this,
                ),
            mode = liveUpdateMode(),
            chargingOrFull = info!!.chargingOrFull,
        )
    }

    private fun shouldKeepMainNotificationWithLiveUpdate(): Boolean {
        return settings.getBoolean(
            SettingsContract.KEY_LIVE_UPDATE_KEEP_MAIN_NOTIFICATION,
            false,
        )
    }

    private fun shouldShowChipChargingIndicator(): Boolean {
        return info!!.showChargingIndicator(
            settings.getBoolean(SettingsContract.KEY_CHIP_INDICATE_CHARGING, true),
            includeFull = true,
        )
    }

    private fun lineFor(key: String): String {
        val req: String = settings.getString(
            key,
            if (key == SettingsContract.KEY_TOP_LINE) "remaining" else "vitals",
        )!!

        return when (req) {
            "remaining" -> predictionLine()
            "vitals" -> vitalStatsLine()
            "since" -> statusDurationLine()
            else -> predictionLine()
        }
    }

    private fun predictionLine(expanded: Boolean = false): String {
        val predicted = info!!.prediction.lastRTime

        if (info!!.prediction.whatHappened == BatteryInfo.Prediction.NONE || info!!.chargingRestricted) {
            return DisplayStrings.statusWithoutEstimate(info!!)
        }
        return RemainingTimeMessage.format(
            res,
            predicted.days,
            predicted.hours,
            predicted.minutes,
            info!!.prediction.whatHappened == BatteryInfo.Prediction.UNTIL_CHARGED,
            longDurationFormat(),
            settings.getString(
                SettingsContract.KEY_TIME_REMAINING_VERBOSITY,
                res.getString(R.string.default_time_remaining_verbosity),
            )!!,
            expanded,
        )
    }

    private fun isExpandedNotificationDetailsEnabled(): Boolean {
        return settings.getBoolean(SettingsContract.KEY_EXPANDED_NOTIFICATION_DETAILS, true)
    }

    private fun isExpandedLiveUpdateDetailsEnabled(): Boolean {
        return settings.getBoolean(SettingsContract.KEY_EXPANDED_LIVE_UPDATE_DETAILS, false)
    }

    private fun vitalStatEntries(expanded: Boolean = false): List<Pair<String, String>> {
        val convertF = settings.temperatureUnit(
            res.getString(R.string.default_temperature_unit),
        ).convertToFahrenheit

        val entries = mutableListOf<Pair<String, String>>()
        for (vitalSign in vitalSignsOrder) {
            if (!includeVital(
                    vitalSign,
                    vitalSignsContent,
                    expanded,
                    settings.getBoolean(SettingsContract.KEY_SHOW_REMAINING_CHARGE, true),
                )
            ) continue
            val value: String? = when (vitalSign) {
                SettingsContract.VITAL_SIGN_HEALTH -> {
                    DisplayStrings.healths[info!!.health]
                }

                SettingsContract.VITAL_SIGN_TEMPERATURE -> {
                    DisplayStrings.formatTemp(info!!.temperature, convertF)
                }

                SettingsContract.VITAL_SIGN_VOLTAGE -> {
                    info!!.voltage?.let { DisplayStrings.formatVoltage(it) }
                }

                SettingsContract.VITAL_SIGN_CURRENT -> currentMicroAmps?.let {
                    BatteryCurrent.scaleMicroAmps(
                        it,
                    )
                }?.let {
                    BatteryCurrent.formatMilliAmps(it, res.configuration.locales[0]) + "\u00A0mA"
                }

                SettingsContract.VITAL_SIGN_POWER -> batteryPowerText()

                SettingsContract.VITAL_SIGN_CHARGE -> {
                    info!!.remainingChargeUah?.let { remainingChargeUah ->
                        getString(
                            R.string.remaining_charge_value,
                            DisplayStrings.formatChargeCompact(remainingChargeUah),
                        )
                    } ?: getString(R.string.remaining_charge_unavailable)
                }

                SettingsContract.VITAL_SIGN_STATUS_DURATION -> statusDurationText()

                else -> null
            }
            if (value != null) {
                entries += vitalSign to value
            }
        }

        return entries
    }

    private fun vitalStatsLine(): String {
        return VitalSignsDetailsFormatter.collapsedLine(vitalStatEntries())
    }

    private fun vitalStatsDetailed(): String {
        return VitalSignsDetailsFormatter.detailedText(
            res,
            predictionLine(expanded = true),
            statusDurationLine(),
            vitalStatEntries(expanded = true),
            info!!.health,
        )
    }

    private fun statusDurationMillis(): Long {
        val battery = info!!
        if (updatedLasts) return 0L
        val start = battery.lastStatusElapsedMillis
        return if (start != null) (observedElapsedMillis - start).coerceAtLeast(0L)
        else (now - battery.lastStatusCtm).coerceAtLeast(0L)
    }

    private fun statusMinutes(): Int =
        (statusDurationMillis() / (60 * 1000)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun statusDurationText(): String {
        val duration = DurationFormatter.formatShort(res, statusMinutes(), longDurationFormat())
        return if (info!!.statusObservedOnly) "≥$duration" else duration
    }

    private fun statusDurationLine(): String {
        val statusDuration = statusDurationMillis()
        val battery = info!!
        val status = DisplayStrings.statuses[battery.status]
        val atLimit = battery.reachedDeviceLimit != null
        if (atLimit || battery.statusObservedOnly) {
            return if (battery.statusObservedOnly && statusMinutes() == 0) {
                DisplayStrings.statusWithoutEstimate(battery)
            } else {
                val label = if (atLimit) getString(R.string.time_since_status_change) else status
                getString(R.string.pref_expanded_notification_format, label, statusDurationText())
            }
        }
        val statusDurationHours = ((statusDuration + (1000 * 60 * 30)) / (1000 * 60 * 60)).toInt()
        return if (statusDuration < 1000 * 60 * 60) {
            getString(
                R.string.notification_status_since,
                status,
                DisplayStrings.formatTime(this, Date(now - statusDuration)),
            )
        } else {
            DurationFormatter.formatNotificationStatusDuration(
                res,
                status,
                statusDurationHours,
                longDurationFormat(),
            )
        }
    }

    private fun longDurationFormat(): LongDurationFormat = LongDurationFormat.fromPreference(
        settings.getString(SettingsContract.KEY_LONG_DURATION_FORMAT, null),
    )

    @SuppressLint("DiscouragedApi")
    private fun iconForLegacyMainNotification(): Int {
        val content = contentPreference()
        val indicateCharging = settings.getBoolean(SettingsContract.KEY_INDICATE_CHARGING, true)
        val showUnit = settings.getBoolean(SettingsContract.KEY_SHOW_ICON_UNIT, true)
        val clampedValue = max(0, min(maxIconContentValue(content), iconContentValue(content)))

        var prefix = if (info!!.showChargingIndicator(indicateCharging)) "charging" else "plain"
        val defaultResId = R.drawable.plain000

        if (showUnit) {
            prefix += if (CONTENT_TEMPERATURE == content) "_temp" else "_percentage"
        }

        var fallbackResId = res.getIdentifier(prefix + "000", "drawable", packageName)
        if (fallbackResId == 0) fallbackResId = defaultResId

        return iconByName(prefix, clampedValue, fallbackResId)
    }

    @SuppressLint("DiscouragedApi")
    private fun iconByName(prefix: String, percent: Int, fallbackResId: Int): Int {
        val key = prefix + percent
        val cachedResId = iconResCache[key]
        if (cachedResId != null) return cachedResId

        val iconName = String.format(Locale.US, "%s%03d", prefix, percent)
        var resId = res.getIdentifier(iconName, "drawable", packageName)

        if (resId == 0) {
            val zeroName = String.format(Locale.US, "%s000", prefix)
            resId = res.getIdentifier(zeroName, "drawable", packageName)
        }

        if (resId == 0) resId = fallbackResId

        iconResCache[key] = resId
        return resId
    }

    private fun unpluggedLevelReset(): Boolean = info!!.plugged == BatteryInfo.PLUGGED_UNPLUGGED &&
        info!!.hasValidLevel && info!!.percent > spService.getInt(KEY_PREVIOUS_CHARGE, 100) + 20

    private fun statusHasChanged(): Boolean =
        info!!.lastStatus != info!!.status || info!!.lastStatusElapsedMillis == null ||
            info!!.lastPlugged != info!!.plugged || unpluggedLevelReset()

    private fun handleUpdateWithChangedStatus(sameHold: Boolean) {
        val currentVisible = SettingsContract.VITAL_SIGN_CURRENT in vitalSignsContent ||
            SettingsContract.VITAL_SIGN_POWER in vitalSignsContent
        val powerChip = SettingsContract.CHIP_CONTENT_POWER in chipContent
        val refreshPower = powerChip && shouldRequestLiveUpdateChip()
        if (!sameHold && (currentVisible || refreshPower)) {
            mHandler.removeCallbacks(runRenotify)
            mHandler.postDelayed(runRenotify, 1000)
            mHandler.postDelayed(runRenotify, 3000)
            mHandler.postDelayed(runRenotify, 9000)
            mHandler.postDelayed(runRenotify, 27000)
        }

        val missedCharge = info!!.lastStatus == info!!.status && unpluggedLevelReset()
        if (missedCharge) info!!.statusObservedOnly = true
        updatedLasts = info!!.lastStatusElapsedMillis == null || info!!.lastStatus != info!!.status || missedCharge
        if (updatedLasts) {
            spsEditor!!.putLong(BatteryInfo.KEY_LAST_STATUS_CTM, now)
            spsEditor!!.putLong(BatteryInfo.KEY_STATUS_ELAPSED, observedElapsedMillis)
            spsEditor!!.putBoolean(BatteryInfo.KEY_STATUS_OBSERVED_ONLY, info!!.statusObservedOnly)
            spsEditor!!.putInt(BatteryInfo.KEY_LAST_STATUS, info!!.status)
            spsEditor!!.putInt(BatteryInfo.KEY_LAST_PERCENT, if (info!!.hasValidLevel) info!!.percent else -1)
        }
        spsEditor!!.putInt(BatteryInfo.KEY_LAST_PLUGGED, info!!.plugged)
        spsEditor!!.putInt(KEY_PREVIOUS_CHARGE, info!!.percent)
        spsEditor!!.putInt(KEY_PREVIOUS_TEMP, info!!.temperature)
    }

    private fun handleUpdateWithSameStatus() {
        if (info!!.percent % 10 == 0 &&
            (
                spService.getInt(KEY_PREVIOUS_CHARGE, -1) != info!!.percent ||
                    spService.getInt(KEY_PREVIOUS_TEMP, -1) != info!!.temperature
                )
        ) {
            spsEditor!!.putInt(KEY_PREVIOUS_CHARGE, info!!.percent)
            spsEditor!!.putInt(KEY_PREVIOUS_TEMP, info!!.temperature)
        }
    }

    private fun recordServiceHeartbeat() {
        val elapsed = SystemClock.elapsedRealtime()
        val context = applicationContext
        currentWorker.execute { MonitoringHealthStore.record(context, serviceElapsed = elapsed) }
        ratingMonitoring?.heartbeat(elapsed)
    }

    private fun recordHistory(fields: Map<String, Int>, elapsed: Long, source: String?, measured: Long?) {
        val logging = settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)
        val acquired = SystemClock.elapsedRealtime()
        val refreshExactAlarm = settings.getString(
            SettingsContract.KEY_HISTORY_SAMPLING_MODE,
            null,
        ) == SettingsContract.HISTORY_SAMPLING_MODE_EXACT_ALARM
        val reading = batteryHistoryObservation(
            fields,
            now,
            currentMicroAmps,
            info!!.remainingChargeUah,
            info!!.percent,
        )
        val raw = if (logging && reading.currentMicroAmps != null) {
            val origin = SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER_AUTO
            reading.copy(
                currentSource = monitoredCurrent?.source,
                currentMultiplier = settings.historyCurrentMultiplier(),
                currentMultiplierAutomatic = if (settings.contains(
                        origin,
                    )
                ) settings.getBoolean(origin, false) else null,
            )
        } else reading
        // The sampler compares the previous row. Initializing a timer is not a new battery event.
        val newStatus = unpluggedLevelReset() && info!!.lastStatusCtm <= now
        val maxAge = settings.getString(
            SettingsContract.KEY_MAX_LOG_AGE,
            DisplayStrings.defaultMaxLogAge,
        )?.toIntOrNull() ?: -1
        val context = applicationContext
        monitoringPersistence.execute {
            val observation = runCatching {
                chargeMonitor.observe(raw, source, acquired, measured, logging)
            }.getOrElse { failure ->
                Log.e(LOG_TAG, "Could not assess remaining charge", failure)
                raw
            }
            if (!logging) return@execute
            var databaseHealthy = false
            try {
                if (!settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)) return@execute
                val sampler = historySampler ?: BatteryHistorySampler(
                    BatteryHistorySampler.restoreElapsed(
                        spService.getLong("history_sample_elapsed", -1),
                        spService.getInt("history_sample_boot", -1),
                        historyBootCount,
                        SystemClock.elapsedRealtime(),
                    ),
                ).also { historySampler = it }
                val database = logDb ?: LogDatabase(context).also { logDb = it }
                val powerMonitors =
                    if (Build.VERSION.SDK_INT >= 35 && database.shouldCollectPowerMonitors(
                            observation,
                            elapsed,
                            sampler,
                            true,
                            newStatus,
                        )
                    ) {
                        try {
                            runBlocking { readHistoryPowerMonitorBatch(context) }?.let { batch ->
                                sampler.powerMonitorReadings(
                                    batch,
                                    powerMonitorSegmentPrefix(),
                                    database::readLatestPowerMonitorBaselines,
                                )
                            }.orEmpty()
                        } catch (error: Exception) {
                            Log.w(
                                LOG_TAG,
                                "Component readings could not be collected for history",
                                error,
                            )
                            emptyList()
                        }
                    } else emptyList()

                if (!settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)) return@execute
                when (
                    val result = database.logObservation(
                        observation.copy(powerMonitors = powerMonitors),
                        elapsed,
                        sampler,
                        true,
                        newStatus,
                    )
                ) {
                    LogResult.Inserted -> {
                        databaseHealthy = true
                        spService.edit {
                            putLong("history_sample_elapsed", elapsed)
                            putInt("history_sample_boot", historyBootCount)
                        }
                        scheduleHistoryMaintenance(context, elapsed, maxAge)
                    }

                    LogResult.Duplicate -> databaseHealthy = true

                    is LogResult.Failed -> Log.e(
                        LOG_TAG,
                        "Battery status logging failed after database recovery attempt",
                        result.error,
                    )

                    null -> Unit
                }
            } catch (error: Exception) {
                Log.e(LOG_TAG, "Battery history persistence failed", error)
            } finally {
                if (databaseHealthy) {
                    MonitoringHealthStore.record(
                        context,
                        databaseElapsed = SystemClock.elapsedRealtime(),
                    )
                    if (refreshExactAlarm) mHandler.post {
                        if (!destroyed) historySampling.reconcile()
                    }
                }
            }
        }
    }

    private fun powerMonitorSegmentPrefix(): String {
        historyPowerSegmentPrefix?.let { return it }
        val previousPrefix = if (historyBootCount >= 0 && spService.getInt(
                "power_monitor_history_boot",
                -1,
            ) == historyBootCount
        ) spService.getString("power_monitor_history_prefix", null) else null
        val prefix = previousPrefix ?: "${UUID.randomUUID()}:"
        if (previousPrefix == null && historyBootCount >= 0) spService.edit(commit = true) {
            putInt("power_monitor_history_boot", historyBootCount)
            putString("power_monitor_history_prefix", prefix)
        }
        historyPowerSegmentPrefix = prefix
        return prefix
    }

    private fun scheduleHistoryMaintenance(context: Context, elapsed: Long, maxAge: Int) {
        if (maxAge < 0) return
        val lastMaintenance = lastHistoryMaintenance
        if (lastMaintenance != null && elapsed - lastMaintenance in 0..<HISTORY_MAINTENANCE_INTERVAL_MS) return
        lastHistoryMaintenance = elapsed
        historyMaintenance.execute {
            val database = LogDatabase(context)
            try {
                if (settings.getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true)) maintainHistory(
                    maxAge,
                    database::hasLogsOlderThan,
                    { AutoLogExporter.exportBeforeAutomaticLogPruning(context) },
                    { cutoff ->
                        monitoringPersistence.execute {
                            val pruning = LogDatabase(context)
                            try {
                                pruning.prune(cutoff)
                            } finally {
                                pruning.close()
                            }
                        }
                    },
                )
            } catch (error: Exception) {
                Log.e(LOG_TAG, "History maintenance failed; retaining history", error)
            } finally {
                database.close()
            }
        }
    }

    private data class TriggeredAlarm(
        val type: String,
        val message: String,
        val thresholdId: Int? = null,
        val triggerValue: Int? = null,
    )

    private fun handleAlarms(
        targetAlarmResult: TargetAlarmResult,
        update: TargetAlarmUpdate,
        snapshot: AlarmSnapshot,
    ) {
        val battery = checkNotNull(info)
        val projection = projectAlarms(snapshot.rules)
        val types = projection.types.associateBy { it.definition.type }
        fun enabled(type: String) = types[type]?.alarms?.any(LogicalAlarm::enabled) == true

        val chargingTarget = update.chargingTarget
        val dischargingTarget = update.dischargingTarget
        val dismissLowBatteryOnRecovery = settings.getBoolean(
            SettingsContract.KEY_DISMISS_LOW_BATTERY_ON_RECOVERY,
            false,
        )
        val recovery = AlarmRecoveryState(
            battery,
            chargingTarget,
            dischargingTarget,
            dismissLowBatteryOnRecovery,
        )

        val thresholds =
            projection.types.filter { it.definition.bounds != null }.flatMap { it.alarms }
        val crossed =
            thresholdAlarmEvaluator.evaluate(battery.percent, battery.temperature, thresholds)
        val fullyCharged =
            battery.status == BatteryInfo.STATUS_FULLY_CHARGED && battery.status != battery.lastStatus && enabled(
                CHAN_ID_A_CHARGED,
            )
        val previousHealth = spService.getInt(KEY_PREVIOUS_HEALTH, BatteryInfo.HEALTH_GOOD)
        val healthChanged =
            battery.health >= BatteryInfo.HEALTH_GOOD && battery.health != previousHealth
        val healthFailed =
            healthChanged && battery.health > BatteryInfo.HEALTH_GOOD && enabled(CHAN_ID_A_HFAIL)
        if (healthChanged) spsEditor!!.putInt(KEY_PREVIOUS_HEALTH, battery.health)
        if (fullyCharged || healthFailed) {
            if (!spsEditor!!.commit()) Log.w(LOG_TAG, "Could not persist the alarm transition")
        }

        val events = mutableListOf<TriggeredAlarm>()
        if (fullyCharged) events += TriggeredAlarm(
            CHAN_ID_A_CHARGED,
            DisplayStrings.alarmFullyCharged,
        )
        if (targetAlarmResult.chargingLimitReached && enabled(CHAN_ID_A_CHARGING_LIMIT)) {
            events += TriggeredAlarm(
                CHAN_ID_A_CHARGING_LIMIT,
                getString(R.string.alarm_charging_target_reached, chargingTarget),
                triggerValue = chargingTarget,
            )
        }
        if (targetAlarmResult.dischargingLimitReached && enabled(CHAN_ID_A_DISCHARGING_LIMIT)) {
            events += TriggeredAlarm(
                CHAN_ID_A_DISCHARGING_LIMIT,
                getString(R.string.alarm_discharging_target_reached, dischargingTarget),
                triggerValue = dischargingTarget,
            )
        }
        for (alarm in crossed) {
            if (alarm.type == CHAN_ID_A_CRISE && battery.plugged == BatteryInfo.PLUGGED_UNPLUGGED) {
                Log.i(
                    LOG_TAG,
                    "Skipping type=${alarm.type} thresholdId=${alarm.id} because power is disconnected",
                )
                continue
            }
            val threshold = checkNotNull(alarm.threshold)
            val message = when (alarm.type) {
                CHAN_ID_A_CDROP -> DisplayStrings.alarmChargeDrops + threshold + DisplayStrings.percentSymbol

                CHAN_ID_A_CRISE -> DisplayStrings.alarmChargeRises + threshold + DisplayStrings.percentSymbol

                else -> {
                    val prefix = if (alarm.type == CHAN_ID_A_TRISE) DisplayStrings.alarmTempRises
                    else DisplayStrings.alarmTempDrops
                    prefix + DisplayStrings.formatTemp(
                        threshold,
                        settings.temperatureUnit(res.getString(R.string.default_temperature_unit)).convertToFahrenheit,
                        false,
                    )
                }
            }
            events += TriggeredAlarm(alarm.type, message, alarm.id, threshold)
        }
        if (healthFailed) events += TriggeredAlarm(
            CHAN_ID_A_HFAIL,
            DisplayStrings.alarmHealthFailure + DisplayStrings.healths[battery.health],
        )
        val contentIntent = currentInfoPendingIntent
        currentWorker.execute {
            try {
                if (events.isEmpty() && !AlarmNotifications.hasActiveAlarms(this)) return@execute
                NotificationChannels.withCurrentAlarmSnapshot(
                    this,
                    checkNotNull(alarms),
                ) { current ->
                    if (destroyed) {
                        Log.i(LOG_TAG, "Skipping alarm processing because monitoring stopped")
                        return@withCurrentAlarmSnapshot
                    }
                    val currentProjection = projectAlarms(current.rules)
                    AlarmNotifications.reconcileConfiguration(
                        this,
                        current,
                        currentProjection,
                        recovery::shouldDismiss,
                    )
                    for ((type, message, thresholdId, triggerValue) in events) {
                        synchronized(this) {
                            if (destroyed) {
                                Log.i(
                                    LOG_TAG,
                                    "Skipping type=$type thresholdId=$thresholdId because monitoring stopped",
                                )
                                return@withCurrentAlarmSnapshot
                            }
                            AlarmNotifications.post(
                                this,
                                current,
                                type,
                                message,
                                contentIntent,
                                thresholdId,
                                triggerValue,
                                currentProjection,
                            )
                        }
                    }
                }
            } catch (error: Exception) {
                Log.e(LOG_TAG, "Could not process alarm notifications", error)
            }
        }
        // Let the foreground UI yield to the alarm without waiting for another battery reading.
        if (events.isNotEmpty() && ratingMonitoring != null) {
            clientMessengers?.forEach { (client, registration) ->
                sendClientMessage(client, RemoteConnection.CLIENT_ALARM_TRIGGERED, generation = registration.generation)
            }
        }
    }
}
