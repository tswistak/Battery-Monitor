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
package codes.swistak.batterymonitor.ui.diagnostics

import android.app.Application
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.advancedstats.AdbBatteryPermission
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.advancedstats.AdvancedStatsUserService
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.common.RootExecutor
import codes.swistak.batterymonitor.diagnostics.SystemPowerProfileCache
import codes.swistak.batterymonitor.diagnostics.SystemPowerProfileSnapshot
import codes.swistak.batterymonitor.diagnostics.powerProfileResourceId
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBaseline
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorDiscovery
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorReader
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorStatus
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import codes.swistak.batterymonitor.privileged.RootBatteryManager
import codes.swistak.batterymonitor.privileged.ShizukuUserServiceConnection
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.SettingsContract
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import kotlin.time.Duration.Companion.milliseconds

private fun AdvancedBatterySnapshot?.expireChargingReadings(): AdvancedBatterySnapshot? {
    if (this == null ||
        oemReadings.none { it.chargingDiagnostic && it.latestAvailability == OemAvailability.SUCCESS }
    ) {
        return this
    }
    return AdvancedBatterySnapshot.fromBundle(toBundle()).apply {
        oemReadings = oemReadings.map {
            if (it.chargingDiagnostic && it.latestAvailability == OemAvailability.SUCCESS) {
                it.copy(latestAvailability = OemAvailability.STALE, measurements = emptyList())
            } else it
        }
    }
}

internal data class DiagnosticsState(
    val basic: AdvancedBatterySnapshot? = null,
    val advanced: AdvancedBatterySnapshot? = null,
    val appRaw: AdvancedBatterySnapshot? = null,
    val adb: AdvancedBatterySnapshot? = null,
    val adbGrants: Set<AdbBatteryPermission> = emptySet(),
    val rawLoading: Boolean = false,
    val rawStatus: Int = 0,
    val status: Int = 0,
    val loading: Boolean = false,
    val stale: Boolean = false,
    val privilegedEnabled: Boolean = false,
    val powerProfile: SystemPowerProfileSnapshot? = null,
    val powerProfileResourcePresent: Boolean = false,
    val componentMonitor: ComponentMonitorState = ComponentMonitorState(),
) {
    val componentDiscoveryPending: Boolean
        get() = componentMonitor.discovery.status == PowerMonitorStatus.UNCHECKED ||
            componentMonitor.discovery.status == PowerMonitorStatus.RUNNING

    val privilegedAccessStatus: Int
        get() = when {
            !privilegedEnabled -> R.string.currently_disabled
            status != 0 -> status
            advanced?.hasStats() == true || adb?.hasStats() == true -> R.string.yes
            adb == null && adbGrants.isNotEmpty() -> R.string.diagnostics_adb
            else -> statusWithoutShellAccess()
        }

    fun allowsPrivilegedCollection(active: Boolean, statsVisible: Boolean): Boolean =
        active && statsVisible && privilegedEnabled

    fun statusWithoutShellAccess(): Int = when {
        adb?.hasStats() == true -> 0
        adbGrants.isNotEmpty() -> R.string.diag_status_no_stats
        else -> R.string.diag_status_no_access
    }

    fun startingRefresh(
        access: PrivilegedAccessSettings,
        grants: Set<AdbBatteryPermission>,
        statsVisible: Boolean,
    ): DiagnosticsState {
        val shell = advanced?.takeIf {
            when (it.accessMethod) {
                AdvancedBatterySnapshot.ACCESS_SHIZUKU -> access.shizuku
                else -> access.root
            }
        }
        return copy(
            loading = true,
            status = when {
                !access.enabled -> R.string.currently_disabled
                statsVisible -> R.string.diag_status_loading
                grants != adbGrants || shell !== advanced -> 0
                else -> settledStatus()
            },
            privilegedEnabled = access.enabled,
            advanced = shell.expireChargingReadings(),
            appRaw = appRaw.expireChargingReadings(),
            stale = shell != null && (stale || statsVisible),
            adbGrants = grants,
            adb = adb.takeIf { grants.isNotEmpty() && grants == adbGrants }.expireChargingReadings(),
        )
    }

    fun withoutPendingLoad(): DiagnosticsState = copy(
        advanced = advanced.expireChargingReadings(),
        appRaw = appRaw.expireChargingReadings(),
        adb = adb.expireChargingReadings(),
        status = settledStatus(),
        loading = false,
        rawLoading = false,
        stale = advanced != null,
    )

    private fun settledStatus(): Int = when (status) {
        R.string.currently_disabled, R.string.diag_status_loading, R.string.diag_status_waiting_permission -> 0
        else -> status
    }
}

internal class DiagnosticsViewModel(application: Application, private val profileCache: SystemPowerProfileCache) :
    AndroidViewModel(application) {
    constructor(application: Application) : this(application, SystemPowerProfileCache(application))

    private var selectedTab = DiagnosticsTab.DEFAULT
    private var profileJob: Job? = null
    private var profileNeedsLoad = true
    private var monitorJob: Job? = null
    private val powerMonitorBaseline = PowerMonitorBaseline()
    private val powerMonitorReader by lazy { PowerMonitorReader.get(application) }

    companion object {
        private const val REQUEST_CODE_SHIZUKU = 7001
        private const val TAG = "Diagnostics"
    }

    private enum class LoadState {
        IDLE,
        READING_ANDROID,
        CHECKING_ROOT,
        WAITING_FOR_SHIZUKU,
        WAITING_FOR_PERMISSION,
        BINDING_USER_SERVICE,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var loadState = LoadState.IDLE

    @Volatile
    private var loadGeneration = 0

    @Volatile
    private var explicitGeneration: Int? = null

    private var activeConnection: ShizukuUserServiceConnection? = null
    private var worker: Thread? = null

    @Volatile
    private var active = false

    @Volatile
    private var rawGeneration = 0

    @Volatile
    private var statsVisible = selectedTab != DiagnosticsTab.OVERVIEW

    private var rawWorker: Thread? = null
    private val mutableState = MutableStateFlow(
        DiagnosticsState(
            powerProfileResourcePresent = powerProfileResourceId(application.resources) != 0,
            componentMonitor = if (Build.VERSION.SDK_INT < 35) {
                ComponentMonitorState(
                    discovery = PowerMonitorDiscovery(status = PowerMonitorStatus.UNSUPPORTED),
                    finePermission = FinePowerPermission.UNDEFINED,
                )
            } else ComponentMonitorState(),
        ),
    )

    val state: StateFlow<DiagnosticsState> = mutableState
    private val preferences = application.getSharedPreferences(SettingsContract.SETTINGS_FILE, 0)
    private var access = PrivilegedAccessSettings()
    private val accessListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in PrivilegedAccessSettings.keys) {
            loadGeneration++
            cancelRaw()
            cancelActiveConnection()
            loadState = LoadState.IDLE
            refreshStats()
        }
    }

    private val timeout = Runnable {
        if (canLoadPrivileged(loadGeneration) && loadState != LoadState.IDLE) finishWithNoAccess(
            "Snapshot timeout",
            status = R.string.diag_timeout,
        )
    }
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        mainHandler.post {
            if (canLoadPrivileged(loadGeneration) && loadState == LoadState.WAITING_FOR_SHIZUKU) continueViaShizuku(
                loadGeneration,
            )
        }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        mainHandler.post {
            if (!active) return@post
            if (loadState == LoadState.BINDING_USER_SERVICE || loadState == LoadState.WAITING_FOR_PERMISSION) {
                finishWithNoAccess("Shizuku binder died")
            } else if (state.value.advanced?.accessMethod == AdvancedBatterySnapshot.ACCESS_SHIZUKU) {
                publish {
                    copy(
                        status = if (statsVisible &&
                            loadState != LoadState.IDLE
                        ) status else statusWithoutShellAccess(),
                        stale = true,
                        advanced = advanced.expireChargingReadings(),
                    )
                }
            }
        }
    }
    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            mainHandler.post {
                if (requestCode == REQUEST_CODE_SHIZUKU && canLoadPrivileged(loadGeneration) &&
                    loadState == LoadState.WAITING_FOR_PERMISSION
                ) {
                    if (grantResult == PackageManager.PERMISSION_GRANTED) bindUserService(
                        loadGeneration,
                    )
                    else finishWithNoAccess("Shizuku permission denied")
                }
            }
        }

    private fun publish(change: DiagnosticsState.() -> DiagnosticsState) {
        mutableState.value = change(state.value)
    }

    private fun showStatus(resource: Int) {
        publish {
            copy(
                status = if (resource == R.string.diag_status_no_access) statusWithoutShellAccess() else resource,
                loading = resource == R.string.diag_status_loading,
                stale = advanced != null,
            )
        }
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        if (value) {
            preferences.registerOnSharedPreferenceChangeListener(accessListener)
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
            loadPowerProfile()
            configurePowerMonitors()
            refreshStats()
        } else {
            monitorJob?.cancel()
            preferences.unregisterOnSharedPreferenceChangeListener(accessListener)
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionListener)
            loadGeneration++
            cancelRaw()
            cancelActiveConnection()
            loadState = LoadState.IDLE
            publish { withoutPendingLoad() }
        }
    }

    fun setTab(tab: DiagnosticsTab) {
        if (selectedTab == tab) return
        val monitorTabChanged = selectedTab.readsPowerMonitors || tab.readsPowerMonitors
        selectedTab = tab
        loadPowerProfile()
        if (monitorTabChanged && active) configurePowerMonitors()
        val wasStatsVisible = statsVisible
        statsVisible = tab != DiagnosticsTab.OVERVIEW
        if (statsVisible) {
            if (active && state.value.appRaw == null && !state.value.rawLoading) refreshRaw()
            if (!wasStatsVisible && active) refreshStats()
        } else {
            cancelRaw()
            if (loadState != LoadState.IDLE) {
                if (loadState != LoadState.READING_ANDROID) {
                    loadGeneration++
                    cancelActiveConnection()
                    loadState = LoadState.IDLE
                }
                publish { withoutPendingLoad().copy(loading = loadState == LoadState.READING_ANDROID) }
            }
        }
    }

    fun refresh(refreshBatteryStats: Boolean = true) {
        profileCache.invalidate()
        profileNeedsLoad = true
        profileJob?.cancel()
        profileJob = null
        if (active) {
            loadPowerProfile()
            configurePowerMonitors(retry = true)
        }
        if (refreshBatteryStats) refreshStats(explicitRefresh = true)
    }

    private fun loadPowerProfile() {
        if (!active || !selectedTab.needsPowerProfile || profileJob?.isActive == true) return
        if (!profileNeedsLoad) return
        profileJob = viewModelScope.launch {
            val profile = profileCache.load()
            profileNeedsLoad = false
            publish { copy(powerProfile = profile) }
        }
    }

    private fun configurePowerMonitors(retry: Boolean = false) {
        if (Build.VERSION.SDK_INT < 35) return
        monitorJob?.cancel()
        val tab = selectedTab
        monitorJob = viewModelScope.launch {
            val permission = when {
                !PowerMonitorReader.finePermissionDefined(getApplication()) -> FinePowerPermission.UNDEFINED
                PowerMonitorReader.finePermissionGranted(getApplication()) -> FinePowerPermission.GRANTED
                else -> FinePowerPermission.NOT_GRANTED
            }
            publish {
                copy(
                    componentMonitor = componentMonitor.copy(
                        discovery = componentMonitor.discovery.copy(
                            status = PowerMonitorStatus.RUNNING,
                            available = false,
                        ),
                        finePermission = permission,
                    ),
                )
            }
            val discovery = powerMonitorReader.discover(retry)
            ensureActive()
            publish { copy(componentMonitor = componentMonitor.withDiscovery(discovery)) }
            if (!discovery.available || discovery.channels.isEmpty() || !tab.readsPowerMonitors) return@launch
            val fine = tab == DiagnosticsTab.COMPONENTS && permission == FinePowerPermission.GRANTED
            while (isActive) {
                val result = powerMonitorReader.readWithStatus()
                ensureActive()
                val batch = result.batch
                val newReadings = batch?.let(powerMonitorBaseline::preview).orEmpty()
                powerMonitorBaseline.commit(newReadings)
                publish {
                    val current = componentMonitor.withDiscovery(result.discovery)
                    val raw = batch?.takeIf { it.rawSamples.isNotEmpty() }
                    copy(
                        componentMonitor = current.copy(
                            readings = current.readings + newReadings.associateBy { it.channel },
                            latestChannels = batch?.samples.orEmpty().mapTo(mutableSetOf()) { it.channel },
                            rawBatch = raw ?: current.rawBatch,
                            rawReadFailed = raw == null && current.failed,
                            checkedAtMillis = batch?.collectedTimeMillis ?: System.currentTimeMillis(),
                        ),
                    )
                }
                if (tab == DiagnosticsTab.RAW || batch?.channels?.isEmpty() == true) return@launch
                delay((if (fine) 1_000L else 20_000L).milliseconds)
            }
        }
    }

    private val DiagnosticsTab.readsPowerMonitors: Boolean
        get() = this == DiagnosticsTab.COMPONENTS || this == DiagnosticsTab.RAW

    private fun canLoadPrivileged(generation: Int): Boolean =
        state.value.allowsPrivilegedCollection(active, statsVisible) && generation == loadGeneration

    private fun cancelRaw() {
        rawGeneration++
        rawWorker?.interrupt()
        rawWorker = null
        if (state.value.rawLoading) publish { copy(rawLoading = false) }
    }

    private fun refreshRaw(explicitRefresh: Boolean = false) {
        if (!active || state.value.rawLoading) return
        val generation = ++rawGeneration
        publish { copy(rawLoading = true, rawStatus = 0, appRaw = appRaw.expireChargingReadings()) }
        val deadline = android.os.SystemClock.elapsedRealtime() + 45_000
        rawWorker = Thread {
            val raw = runCatching {
                AdvancedBatteryStatsCollector.collectAppRaw(getApplication(), explicitRefresh) {
                    generation != rawGeneration || !active || Thread.currentThread().isInterrupted ||
                        android.os.SystemClock.elapsedRealtime() > deadline
                }
            }.getOrNull()
            mainHandler.post {
                if (generation == rawGeneration && active) {
                    val timedOut = android.os.SystemClock.elapsedRealtime() > deadline
                    publish {
                        copy(
                            appRaw = if (timedOut) appRaw else raw?.retainFailedReadingsFrom(appRaw)
                                ?: appRaw,
                            rawLoading = false,
                            rawStatus = if (timedOut) R.string.diag_timeout else if (raw ==
                                null
                            ) R.string.diag_status_no_stats else 0,
                        )
                    }
                }
            }
        }.apply {
            name = "diagnostics-app-raw"
            start()
        }
    }

    fun refreshStats(explicitRefresh: Boolean = false) {
        if (statsVisible) refreshRaw(explicitRefresh)
        if (active && loadState == LoadState.WAITING_FOR_SHIZUKU) {
            loadGeneration++
            loadState = LoadState.IDLE
        }
        if (!active || loadState != LoadState.IDLE) return
        access = PrivilegedAccessSettings.read(preferences)
        val grants = if (access.adb) AdbBatteryPermission.granted(getApplication()) else emptySet()
        PrivilegedAccess.initialize(getApplication())
        PrivilegedAccess.setEnabled(access)
        val generation = ++loadGeneration
        explicitGeneration = generation.takeIf { explicitRefresh }
        loadState = LoadState.READING_ANDROID
        publish { startingRefresh(access, grants, statsVisible) }
        worker = Thread {
            val basic =
                runCatching { AdvancedBatteryStatsCollector.collectBasic(getApplication()) }.getOrNull()
            mainHandler.post {
                if (generation != loadGeneration || !active) return@post
                publish { copy(basic = basic?.retainFailedReadingsFrom(this.basic) ?: this.basic) }
                if (canLoadPrivileged(generation)) loadPrivileged(generation)
                else {
                    loadState = LoadState.IDLE
                    publish { copy(loading = false) }
                }
            }
        }.apply {
            name = "diagnostics-android"
            start()
        }
    }

    private fun loadAdb(generation: Int, grants: Set<AdbBatteryPermission>) {
        if (grants.isNotEmpty()) {
            val snapshot = runCatching {
                AdvancedBatteryStatsCollector.collectAdb(
                    getApplication(),
                    grants,
                    mode = if (explicitGeneration == generation && !access.shellEnabled) {
                        AdvancedBatteryStatsCollector.AdbMode.MANUAL_REFRESH
                    } else {
                        AdvancedBatteryStatsCollector.AdbMode.DIAGNOSTICS
                    },
                )
            }.getOrNull()
            mainHandler.post {
                if (!canLoadPrivileged(generation)) return@post
                mainHandler.removeCallbacks(timeout)
                mainHandler.postDelayed(timeout, 45_000)
                val currentGrants = AdbBatteryPermission.granted(getApplication())
                publish {
                    if (currentGrants == grants) copy(
                        adb = snapshot?.retainFailedReadingsFrom(
                            adb,
                        ),
                    )
                    else copy(adbGrants = currentGrants, adb = null)
                }
            }
        }
    }

    private fun loadPrivileged(generation: Int) {
        if (!canLoadPrivileged(generation)) return
        loadState = LoadState.CHECKING_ROOT
        showStatus(R.string.diag_status_loading)
        mainHandler.postDelayed(timeout, 45_000)
        val revision = PrivilegedAccess.accessRevision
        val grants = state.value.adbGrants
        val rootEnabled = access.root
        val allowed = {
            rootEnabled && canLoadPrivileged(generation) && revision == PrivilegedAccess.accessRevision
        }
        worker = Thread {
            loadAdb(generation, grants)
            val executor = RootExecutor(allowed)
            val snapshot = runCatching {
                if (!allowed() || executor.run("id")?.contains("uid=0") != true) null
                else AdvancedBatteryStatsCollector.collect(
                    executor,
                    AdvancedBatterySnapshot.ACCESS_ROOT,
                    0,
                    null,
                    true,
                    installedApk = getApplication<Application>().applicationInfo.sourceDir,
                    explicitRefresh = explicitGeneration == generation,
                    readBatteryManager = { snapshot ->
                        val installedApk = getApplication<Application>().applicationInfo.sourceDir
                        RootBatteryManager.collect(snapshot, executor, installedApk)
                    },
                ).takeIf { allowed() && executor.isValid }
            }.getOrNull()
            mainHandler.post {
                if (!canLoadPrivileged(generation)) return@post
                if (snapshot != null && executor.isValid && (snapshot.hasStats() || !access.shizuku)) {
                    postSnapshot(snapshot, generation, revision) { executor.isValid }
                } else continueViaShizuku(generation)
            }
        }.apply {
            name = "diagnostics-privileged"
            start()
        }
    }

    private fun continueViaShizuku(generation: Int) {
        if (!canLoadPrivileged(generation)) return
        if (!access.shizuku) {
            finishLoading(generation)
            showStatus(R.string.diag_status_no_access)
            return
        }
        mainHandler.removeCallbacks(timeout)
        mainHandler.postDelayed(timeout, 45_000)

        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            loadState = LoadState.WAITING_FOR_SHIZUKU
            mainHandler.removeCallbacks(timeout)
            showStatus(R.string.diag_status_no_access)
            return
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            finishWithNoAccess("Unsupported Shizuku version")
            return
        }

        when {
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(
                false,
            ) -> {
                bindUserService(generation)
            }

            runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(true) -> {
                finishWithNoAccess("Shizuku permission was previously denied")
            }

            else -> {
                loadState = LoadState.WAITING_FOR_PERMISSION
                showStatus(R.string.diag_status_waiting_permission)
                try {
                    Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
                } catch (error: Throwable) {
                    finishWithNoAccess("Unable to request Shizuku permission", error)
                }
            }
        }
    }

    private fun bindUserService(generation: Int) {
        if (!canLoadPrivileged(generation) || activeConnection != null) return

        val appContext = getApplication<Application>()
        val connection = ShizukuUserServiceConnection(
            appContext,
            AdvancedStatsUserService::class.java,
            processNameSuffix = "advanced_stats",
            tag = "advanced_battery_stats",
            onConnected = { connected, service ->
                collectShizukuSnapshot(connected, service, generation)
            },
            onDisconnected = { disconnected ->
                mainHandler.post {
                    if (generation == loadGeneration && activeConnection === disconnected) {
                        finishWithNoAccess("Shizuku user service disconnected")
                    }
                }
            },
        )
        activeConnection = connection
        loadState = LoadState.BINDING_USER_SERVICE

        try {
            connection.bind()
        } catch (error: Throwable) {
            clearConnection(connection)
            finishWithNoAccess("Unable to bind Shizuku user service", error)
        }
    }

    private fun postSnapshot(
        snapshot: AdvancedBatterySnapshot,
        generation: Int,
        accessRevision: Long? = null,
        valid: () -> Boolean = { true },
    ) {
        mainHandler.post {
            if (!canLoadPrivileged(generation)) return@post
            if (!valid() || (accessRevision != null && accessRevision != PrivilegedAccess.accessRevision)) {
                finishLoading(generation)
                publish { withoutPendingLoad() }
                return@post
            }

            mainHandler.removeCallbacks(timeout)
            activeConnection?.let(::clearConnection)
            loadState = LoadState.IDLE
            if (!active) return@post

            val hasReadings = snapshot.hasStats()
            publish {
                val readings = snapshot.retainFailedReadingsFrom(
                    advanced?.takeIf {
                        it.accessMethod == snapshot.accessMethod && it.remoteUid == snapshot.remoteUid
                    },
                )
                copy(
                    advanced = readings,
                    status = if (hasReadings || adb?.hasStats() == true) 0 else R.string.diag_status_no_stats,
                    stale = !hasReadings && readings.hasStats(),
                    loading = false,
                )
            }
        }
    }

    private fun finishLoading(generation: Int) {
        if (generation == loadGeneration) {
            mainHandler.removeCallbacks(timeout)
            activeConnection?.let(::clearConnection)
            loadState = LoadState.IDLE
        }
    }

    private fun finishWithNoAccess(
        message: String,
        error: Throwable? = null,
        status: Int = R.string.diag_status_no_access,
    ) {
        if (error == null) Log.w(TAG, message) else Log.e(TAG, message, error)
        loadGeneration++
        cancelActiveConnection()
        loadState = LoadState.IDLE
        if (active) showStatus(status)
    }

    private fun clearConnection(connection: ShizukuUserServiceConnection) {
        if (activeConnection !== connection) return
        activeConnection = null
        try {
            connection.unbind(remove = true)
        } catch (error: Throwable) {
            Log.w(TAG, "Unable to unbind Shizuku user service", error)
        }
    }

    private fun cancelActiveConnection() {
        worker?.interrupt()
        worker = null
        mainHandler.removeCallbacks(timeout)
        activeConnection?.let(::clearConnection)
    }

    private fun collectShizukuSnapshot(connection: ShizukuUserServiceConnection, service: IBinder, generation: Int) {
        if (!canLoadPrivileged(generation) || activeConnection !== connection) return
        worker = Thread {
            try {
                if (!canLoadPrivileged(generation)) return@Thread
                val snapshot = AdvancedBatterySnapshot.fromBundle(
                    requireNotNull(
                        AdvancedStatsUserService.requestSnapshot(
                            service,
                            explicitGeneration == generation,
                        ),
                    ),
                )
                snapshot.shizukuVersion = Shizuku.getVersion()
                postSnapshot(snapshot, generation)
            } catch (error: Throwable) {
                mainHandler.post {
                    if (generation == loadGeneration) {
                        finishWithNoAccess("Unable to retrieve Shizuku battery stats", error)
                    }
                }
            } finally {
                mainHandler.post { clearConnection(connection) }
            }
        }.apply {
            name = "diagnostics-shizuku"
            start()
        }
    }

    override fun onCleared() {
        setActive(false)
        mainHandler.removeCallbacksAndMessages(null)
    }
}
