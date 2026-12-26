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
package codes.swistak.batterymonitor.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentFactory
import androidx.fragment.app.commitNow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.alarms.AlarmEditActivity
import codes.swistak.batterymonitor.common.DisplayStrings
import codes.swistak.batterymonitor.common.NotificationSettingsNavigator
import codes.swistak.batterymonitor.common.showToast
import codes.swistak.batterymonitor.diagnostics.BackgroundSettingsNavigator
import codes.swistak.batterymonitor.diagnostics.DiagnosticsFragment
import codes.swistak.batterymonitor.logs.HistoryMetric
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.monitoring.BatteryInfoService
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringAvailability
import codes.swistak.batterymonitor.rating.RatingViewModel
import codes.swistak.batterymonitor.rating.openPlayListing
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.SettingsFragment
import codes.swistak.batterymonitor.settings.temperatureUnit
import codes.swistak.batterymonitor.ui.alarms.AlarmsScreen
import codes.swistak.batterymonitor.ui.alarms.AlarmsViewModel
import codes.swistak.batterymonitor.ui.alarms.ThresholdDialog
import codes.swistak.batterymonitor.ui.analysis.AnalysisRoute
import codes.swistak.batterymonitor.ui.components.TooltipIconButton
import codes.swistak.batterymonitor.ui.current.CurrentMeasurement
import codes.swistak.batterymonitor.ui.current.CurrentStateRoute
import codes.swistak.batterymonitor.ui.current.CurrentStateViewModel
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsRoute
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsViewModel
import codes.swistak.batterymonitor.ui.diagnostics.MonitorAction
import codes.swistak.batterymonitor.ui.help.ANALYSIS_HELP_TOPIC
import codes.swistak.batterymonitor.ui.help.HelpScreen
import codes.swistak.batterymonitor.ui.help.LicenseScreen
import codes.swistak.batterymonitor.ui.help.diagnosticDetailHelpTopic
import codes.swistak.batterymonitor.ui.history.FullscreenChartActivity
import codes.swistak.batterymonitor.ui.history.HistoryActionsMenu
import codes.swistak.batterymonitor.ui.history.HistoryRoute
import codes.swistak.batterymonitor.ui.history.HistoryViewModel
import codes.swistak.batterymonitor.ui.navigation.SectionNavigator
import codes.swistak.batterymonitor.ui.navigation.SectionOwner
import codes.swistak.batterymonitor.ui.navigation.SectionRegistry
import codes.swistak.batterymonitor.ui.navigation.SideNavigationShell
import codes.swistak.batterymonitor.ui.rating.RatingSheet
import codes.swistak.batterymonitor.ui.settings.SettingsCategory

class BatteryInfoActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_DETAIL = "codes.swistak.batterymonitor.EXTRA_DETAIL"

        const val EXTRA_SECTION = "codes.swistak.batterymonitor.EXTRA_SECTION"
        const val EXTRA_HISTORY_HOURS = "codes.swistak.batterymonitor.EXTRA_HISTORY_HOURS"
        const val EXTRA_HISTORY_METRIC = "codes.swistak.batterymonitor.EXTRA_HISTORY_METRIC"
    }

    private lateinit var navigator: SectionNavigator
    private var selected by mutableStateOf(SectionOwner.CURRENT)
    private var containerReady = false
    private var shownDetail: String? = null
    private var detail by mutableStateOf<String?>(null)
    private var currentMeasurement by mutableStateOf<CurrentMeasurement?>(null)
    private var externalNavigationRequest by mutableIntStateOf(0)

    private lateinit var diagnostics: DiagnosticsViewModel
    private lateinit var current: CurrentStateViewModel
    private var monitorActions by mutableStateOf<Map<String, MonitorAction>>(emptyMap())

    private var shown: SectionOwner? = null
    private lateinit var history: HistoryViewModel

    private lateinit var alarms: AlarmsViewModel
    private var pendingAlarmNavigation by mutableStateOf<AlarmEditorNavigation?>(null)
    private val navigationBackCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            when (selected) {
                SectionOwner.HELP if detail != null -> handleNavigationBack(this)

                SectionOwner.ALARMS if alarms.state.value.draft != null -> leaveAlarmEditor(
                    AlarmEditorNavigation(AlarmEditorDestination.DISMISS),
                )

                else -> leaveAlarmEditor(AlarmEditorNavigation(AlarmEditorDestination.BACK))
            }
        }
    }

    private lateinit var startup: StartupDialogViewModel

    private lateinit var rating: RatingViewModel

    private var activeDiagnosticsFragment by mutableStateOf<DiagnosticsFragment?>(null)
    private val notificationPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        startup.systemReturned()
        PersistentFragment.getInstance(supportFragmentManager).refreshMonitoringAfterPermission()
        continueStartup()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.bi_compose_theme)
        // FragmentManager restores the released onboarding class before cleanup can run.
        supportFragmentManager.fragmentFactory = object : FragmentFactory() {
            override fun instantiate(classLoader: ClassLoader, className: String): Fragment =
                if (className == $$"codes.swistak.batterymonitor.app.PersistentFragment$OnboardingDialogFragment") {
                    Fragment()
                } else super.instantiate(classLoader, className)
        }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        startup = ViewModelProvider(this)[StartupDialogViewModel::class.java]
        rating = ViewModelProvider(this)[RatingViewModel::class.java]
        startup.advance(startupEnvironment())
        val persistent = PersistentFragment.getInstance(supportFragmentManager)
        DisplayStrings.setResources(resources)
        val currentSettings = getSharedPreferences(SettingsContract.SETTINGS_FILE, MODE_PRIVATE)
        diagnostics = ViewModelProvider(this)[DiagnosticsViewModel::class.java]
        current = ViewModelProvider(this)[CurrentStateViewModel::class.java]
        history = ViewModelProvider(this)[HistoryViewModel::class.java]
        alarms = ViewModelProvider(this)[AlarmsViewModel::class.java]
        pendingAlarmNavigation = AlarmEditorNavigation.restore(
            savedInstanceState?.getBundle("pending_alarm_navigation"),
        ).takeIf { alarms.state.value.draft != null }
        history.restore(savedInstanceState?.getBundle("history_state"))
        currentMeasurement =
            CurrentMeasurement.fromRoute(savedInstanceState?.getString("current_measurement"))
        supportFragmentManager.findFragmentByTag("onboarding")?.let { fragment ->
            supportFragmentManager.commitNow { remove(fragment) }
        }

        navigator = SectionNavigator.restore(savedInstanceState)
        selected = navigator.selected
        detail = navigator.detail
        if (savedInstanceState == null && (
                intent.hasExtra(EXTRA_SECTION) || intent.hasExtra(
                    BatteryInfoService.EXTRA_CURRENT_INFO,
                ) || intent.hasExtra(BatteryInfoService.EXTRA_EDIT_ALARMS)
                )
        ) routeIntent(intent)

        setContentView(
            ComposeView(this).apply {
                setContent {
                    LaunchedEffect(startup.systemAction) {
                        if (startup.systemAction == null) return@LaunchedEffect
                        // Dispose the application dialog before Android shows its permission UI.
                        lifecycle.withResumed {
                            dispatchStartupSystemAction()
                        }
                    }
                    val sections = rememberSaveableStateHolder()
                    val analyze: (Long, Long) -> Unit = { start, end ->
                        sections.removeState("analysis")
                        openAnalysis(start, end)
                    }
                    var historyAction by rememberSaveable { mutableStateOf<String?>(null) }
                    val historyState by history.state.collectAsStateWithLifecycle()
                    val alarmState by alarms.state.collectAsStateWithLifecycle()
                    val monitoringState by persistent.monitoring.state.collectAsStateWithLifecycle()
                    var alarmSettingsVersion by remember { mutableIntStateOf(0) }
                    DisposableEffect(currentSettings) {
                        val listener =
                            android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                                alarmSettingsVersion++
                            }
                        currentSettings.registerOnSharedPreferenceChangeListener(listener)
                        onDispose { currentSettings.unregisterOnSharedPreferenceChangeListener(listener) }
                    }
                    val temperatureUnit = remember(alarmSettingsVersion) {
                        currentSettings.temperatureUnit(getString(R.string.default_temperature_unit))
                    }
                    val chargingTarget by alarms.chargingTarget.collectAsStateWithLifecycle()
                    val dischargingTarget = currentSettings.getInt(
                        SettingsContract.KEY_DISCHARGING_TARGET,
                        SettingsContract.DEFAULT_DISCHARGING_TARGET,
                    ).coerceIn(0, 99)
                    LaunchedEffect(selected) {
                        alarms.setTargetActive(
                            selected == SectionOwner.ALARMS && lifecycle.currentState.isAtLeast(
                                Lifecycle.State.RESUMED,
                            ),
                        )
                        if (selected == SectionOwner.ALARMS) alarms.refresh()
                    }
                    val alarmLocale = LocalConfiguration.current.locales[0]
                    SideNavigationShell(
                        selected = selected,
                        externalNavigationRequest = externalNavigationRequest,
                        detailTitle = detail?.let {
                            getString(
                                when {
                                    selected == SectionOwner.ALARMS -> R.string.alarm_settings_subtitle

                                    selected == SectionOwner.ANALYSIS -> R.string.nav_analysis

                                    selected == SectionOwner.HISTORY -> R.string.nav_history

                                    selected == SectionOwner.SETTINGS -> SettingsCategory.fromRoute(
                                        it.substringAfter(
                                            "settings:",
                                        ).substringBefore(':'),
                                    )?.title ?: R.string.settings_activity_subtitle

                                    selected == SectionOwner.HELP -> if (it == "help:licenses" || it.startsWith(
                                            "help:licenses:",
                                        )
                                    ) R.string.help_licenses_title else R.string.menu_help

                                    it.substringBefore(':') == "charging-tools" -> R.string.charging_diagnostics_title

                                    else -> R.string.diag_monitor_operation
                                },
                            )
                        },
                        onUp = ::navigateUp,
                        onSelect = { owner ->
                            if (owner != this@BatteryInfoActivity.selected || this@BatteryInfoActivity.detail != null) {
                                selectSection(owner)
                            }
                        },
                        onSettings = if (selected == SectionOwner.CURRENT) {
                            { selectSection(SectionOwner.SETTINGS) }
                        } else null,
                        actions = {
                            if (selected in setOf(
                                    SectionOwner.ANALYSIS,
                                    SectionOwner.DIAGNOSTICS,
                                    SectionOwner.ALARMS,
                                    SectionOwner.SETTINGS,
                                )
                            ) TooltipIconButton(label = getString(R.string.menu_help), onClick = {
                                val topic = when (selected) {
                                    SectionOwner.ANALYSIS -> ANALYSIS_HELP_TOPIC

                                    SectionOwner.ALARMS -> SettingsContract.KEY_ALARMS_SETTINGS

                                    SectionOwner.DIAGNOSTICS -> diagnosticDetailHelpTopic(detail)

                                    else -> when (
                                        SettingsCategory.fromRoute(
                                            detail?.substringAfter(
                                                "settings:",
                                            )?.substringBefore(':'),
                                        )
                                    ) {
                                        SettingsCategory.General -> SettingsContract.KEY_OTHER_SETTINGS
                                        SettingsCategory.Current -> SettingsContract.KEY_CURRENT_STATE_SETTINGS
                                        SettingsCategory.Time -> SettingsContract.KEY_TIME_ESTIMATES_SETTINGS
                                        SettingsCategory.Notification -> SettingsContract.KEY_NOTIFICATION_SETTINGS
                                        SettingsCategory.Advanced -> SettingsContract.KEY_ADVANCED_SETTINGS
                                        SettingsCategory.Backup -> SettingsContract.KEY_BACKUP_RESTORE_SETTINGS
                                        else -> "settings"
                                    }
                                }
                                openHelp(topic)
                            }) {
                                androidx.compose.material3.Icon(
                                    androidx.compose.ui.res.painterResource(R.drawable.ui_info),
                                    getString(R.string.menu_help),
                                )
                            }
                            if (selected == SectionOwner.HISTORY) HistoryActionsMenu(!historyState.busy) {
                                historyAction = it
                            }
                        },
                    ) { modifier, drawerClosed ->
                        Box(modifier) {
                            AndroidView(
                                factory = {
                                    // AndroidView supplies sizing; XML inflation also reattaches restored fragments.
                                    @SuppressLint("InflateParams")
                                    val container =
                                        layoutInflater.inflate(R.layout.compose_section_container, null)
                                    container.apply {
                                        post {
                                            containerReady = true
                                            showSection(selected)
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (selected == SectionOwner.HELP) {
                                sections.SaveableStateProvider(detail ?: "help:root") {
                                    val topic = detail?.removePrefix("help:")
                                    if (topic == "licenses" || topic?.startsWith("licenses:") == true) {
                                        LicenseScreen(
                                            componentId = topic.substringAfter(':', "")
                                                .ifEmpty { null },
                                            onOpenComponent = { openHelp("licenses:$it") },
                                        )
                                    } else {
                                        HelpScreen(
                                            topic,
                                            onRate = if (rating.fromPlay) ::rateFromAbout else null,
                                            onPrivilegedAccessSettings = ::openPrivilegedAccessSettings,
                                        ) {
                                            openHelp("licenses")
                                        }
                                    }
                                }
                            }
                            if (selected == SectionOwner.CURRENT) sections.SaveableStateProvider("current") {
                                CurrentStateRoute(
                                    viewModel = current,
                                    monitoring = persistent.monitoring.state,
                                    serviceCurrent = persistent.monitoring.current,
                                    onCurrentDemand = persistent::setCurrentDemand,
                                    onRefreshServiceCurrent = persistent::refreshCurrent,
                                    settings = currentSettings,
                                    onSection = ::selectSection,
                                    onBatteryUsage = ::openBatteryUsage,
                                    onAnalysis = analyze,
                                    onMonitor = { openDiagnosticDetail("monitor") },
                                    requestedMeasurement = currentMeasurement,
                                    onMeasurementHandled = { currentMeasurement = null },
                                    rating = { allowed ->
                                        HomeRating(
                                            drawerClosed,
                                            allowed && pendingAlarmNavigation == null && alarmState.draft == null,
                                            monitoringState.availability == MonitoringAvailability.LIVE,
                                        )
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            if (selected == SectionOwner.DIAGNOSTICS && detail == null) {
                                sections.SaveableStateProvider("diagnostics") {
                                    DiagnosticsRoute(
                                        diagnostics,
                                        { openDiagnosticDetail("monitor") },
                                        { openDiagnosticDetail("charging-tools") },
                                        persistent.monitoring.state,
                                        monitorActions,
                                        onPrivilegedAccessSettings = ::openPrivilegedAccessSettings,
                                        onRefreshAppOperation = { complete ->
                                            activeDiagnosticsFragment?.refreshAppOperation(complete)
                                        },
                                        appOperationRefreshing =
                                        activeDiagnosticsFragment?.appOperationRefreshing == true,
                                        monitoringStopped = activeDiagnosticsFragment?.monitorActions?.get(
                                            "monitor_start",
                                        )?.isVisible == true,
                                    )
                                }
                            }
                            if (selected ==
                                SectionOwner.ANALYSIS
                            ) sections.SaveableStateProvider(
                                if (detail == "statistics") "analysis:settings" else "analysis",
                            ) {
                                val bounds = detail?.substringAfter(':')?.split(':')
                                val start = bounds?.getOrNull(0)?.toLongOrNull() ?: 0L
                                val end = bounds?.getOrNull(1)?.toLongOrNull() ?: 0L
                                AnalysisRoute(
                                    initialRange = if (start in 0..<end) HistoryRangeState(start, end) else null,
                                    initialLabel = if (detail?.startsWith("summary:") == true) "reset" else null,
                                    onHistory = { range, app, user ->
                                        history.openAnalysisRange(range, app, user)
                                        if (detail?.startsWith("analysis:") == true) {
                                            performNavigateUp()
                                        } else {
                                            openDetail(SectionOwner.HISTORY, "history:analysis")
                                        }
                                    },
                                )
                            }
                            if (selected ==
                                SectionOwner.HISTORY
                            ) sections.SaveableStateProvider("history") {
                                HistoryRoute(
                                    history,
                                    requestedAction = historyAction,
                                    onActionHandled = { historyAction = null },
                                    onAnalyze = { analyze(it.start, it.end) },
                                    onOpenFullscreen = { metric, range, label ->
                                        history.retainExactRange()
                                        startActivity(
                                            FullscreenChartActivity.intent(
                                                this@BatteryInfoActivity,
                                                metric,
                                                range,
                                                label,
                                                historyState.activity,
                                            ),
                                        )
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            if (selected == SectionOwner.ALARMS) {
                                sections.SaveableStateProvider("alarms:list") {
                                    AlarmsScreen(
                                        state = alarmState,
                                        convertFahrenheit = temperatureUnit.convertToFahrenheit,
                                        chargingTarget = chargingTarget,
                                        dischargingTarget = dischargingTarget,
                                        monitoringAvailable =
                                        monitoringState.availability == MonitoringAvailability.LIVE,
                                        dismissLowBatteryOnRecovery = currentSettings.getBoolean(
                                            SettingsContract.KEY_DISMISS_LOW_BATTERY_ON_RECOVERY,
                                            false,
                                        ),
                                        onDismissLowBatteryOnRecovery = {
                                            alarms.setDismissLowBatteryOnRecovery(
                                                it,
                                                persistent::reloadSettings,
                                            )
                                        },
                                        onEdit = {
                                            alarms.beginDraft(
                                                it,
                                                temperatureUnit.convertToFahrenheit,
                                                alarmLocale,
                                            )
                                        },
                                        onAdd = {
                                            alarms.beginThreshold(
                                                it,
                                                temperatureUnit.convertToFahrenheit,
                                                alarmLocale,
                                            )
                                        },
                                        onEnabled = { type, rule, enabled ->
                                            alarms.setEnabled(
                                                type,
                                                rule,
                                                enabled,
                                                persistent::reloadSettings,
                                            )
                                        },
                                        onChannelSettings = { type, alarmId ->
                                            alarms.openAlarmChannel(type, alarmId) { channelId ->
                                                NotificationSettingsNavigator.openNotificationChannel(
                                                    this@BatteryInfoActivity,
                                                    channelId,
                                                )
                                            }
                                        },
                                        onSaveSettings = { type, alarm, expected, sound, action, onSaved ->
                                            alarms.saveAlarmSettings(
                                                type,
                                                alarm,
                                                expected,
                                                sound,
                                                action,
                                            ) {
                                                onSaved()
                                                persistent.reloadSettings()
                                            }
                                        },
                                        onRemoveCustomSettings = { alarm, expected ->
                                            alarms.removeCustomSettings(
                                                alarm,
                                                expected,
                                                persistent::reloadSettings,
                                            )
                                        },
                                        onNotificationSettings = {
                                            if (!NotificationSettingsNavigator.openNotifications(
                                                    this@BatteryInfoActivity,
                                                )
                                            ) {
                                                alarms.reportSettingsFailure()
                                            }
                                        },
                                        onTargetSettings = { key ->
                                            openSettingsCategory(SettingsCategory.Time.route, key)
                                        },
                                        onRetry = alarms::refresh,
                                        onDisableInvalid = {
                                            alarms.disableInvalid(
                                                it,
                                                persistent::reloadSettings,
                                            )
                                        },
                                        onDeleteInvalid = {
                                            alarms.deleteInvalid(
                                                it,
                                                persistent::reloadSettings,
                                            )
                                        },
                                        onNoticeHandled = alarms::clearNotice,
                                        onRevealHandled = alarms::clearReveal,
                                    )
                                }
                                if (pendingAlarmNavigation == null) ThresholdDialog(
                                    state = alarmState,
                                    onInput = alarms::changeDraftInput,
                                    onSave = { alarms.saveDraft(persistent::reloadSettings) },
                                    onDelete = { alarms.deleteDraft(persistent::reloadSettings) },
                                    onDismiss = {
                                        leaveAlarmEditor(AlarmEditorNavigation(AlarmEditorDestination.DISMISS))
                                    },
                                    onCancel = {
                                        if (!alarms.state.value.busy) {
                                            pendingAlarmNavigation = null
                                            alarms.discardDraft()
                                        }
                                    },
                                    onEditExisting = alarms::editExistingThreshold,
                                    onRetry = alarms::refresh,
                                )
                            }
                            if (pendingAlarmNavigation != null && !startup.blocksContentDialogs) AlertDialog(
                                modifier = Modifier.imePadding(),
                                properties = DialogProperties(decorFitsSystemWindows = false),
                                onDismissRequest = { pendingAlarmNavigation = null },
                                text = {
                                    Text(
                                        getString(R.string.alarms_discard_confirmation),
                                        Modifier.verticalScroll(rememberScrollState()),
                                    )
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val navigation = pendingAlarmNavigation
                                        pendingAlarmNavigation = null
                                        alarms.discardDraft()
                                        navigation?.let(::performAlarmNavigation)
                                    }) { Text(getString(R.string.alarms_discard)) }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingAlarmNavigation = null }) {
                                        Text(
                                            getString(R.string.cancel),
                                        )
                                    }
                                },
                            )
                            if (selected == SectionOwner.DIAGNOSTICS && detail == null) {
                                activeDiagnosticsFragment?.let { fragment ->
                                    androidx.compose.runtime.key(fragment) { fragment.Dialogs() }
                                }
                            }
                            if (startup.blocksContentDialogs) {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            onClick = {},
                                        ),
                                )
                            }
                            StartupDialogs(startup, onSettings = { current ->
                                openSettingsCategory(
                                    (if (current) SettingsCategory.Current else SettingsCategory.Notification).route,
                                    if (current) SettingsContract.KEY_SHOW_REMAINING_CHARGE else null,
                                )
                            }, onContinue = ::continueStartup)
                        }
                    }
                }
            },
        )

        onBackPressedDispatcher.addCallback(this, navigationBackCallback)
    }

    private fun handleNavigationBack(callback: OnBackPressedCallback) {
        if (navigator.back()) {
            selected = navigator.selected
            detail = navigator.detail
            showSection(selected)
        } else {
            callback.isEnabled = false
            onBackPressedDispatcher.onBackPressed()
            callback.isEnabled = true
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        rating.resetVisit()
        setIntent(intent)
        routeIntent(intent)
    }

    override fun onPostResume() {
        super.onPostResume()
        rating.foreground()
        if (containerReady) showSection(selected)
        if (::alarms.isInitialized) {
            alarms.setTargetActive(selected == SectionOwner.ALARMS)
            if (selected == SectionOwner.ALARMS) alarms.refresh()
        }
        dispatchStartupSystemAction()
        continueStartup()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The modal sheet takes window focus itself once presentation begins.
        if (!hasFocus && ::rating.isInitialized && rating.request?.showing == false) rating.resetVisit()
        if (::startup.isInitialized) {
            startup.onWindowFocusChanged(hasFocus, startupEnvironment())
        }
    }

    override fun onPause() {
        rating.onPause()
        if (::alarms.isInitialized) alarms.setTargetActive(false)
        if (::startup.isInitialized) startup.onLeavingActivity()
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations && selected == SectionOwner.CURRENT) rating.resetVisit()
        super.onStop()
    }

    private fun continueStartup() {
        window.decorView.post {
            if (!isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                window.decorView.hasWindowFocus()
            ) startup.advance(
                startupEnvironment(),
            )
        }
    }

    private fun dispatchStartupSystemAction() {
        window.decorView.post {
            if (!isDestroyed && !isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                startup.takeSystemAction()?.let(::launchStartupSystemAction)
            }
        }
    }

    private fun startupEnvironment() = StartupEnvironment(
        notificationPermissionRequired = Build.VERSION.SDK_INT >= 33,
        notificationsGranted = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED,
        batteryOptimized = !(getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(
            packageName,
        ),
    )

    private fun launchStartupSystemAction(action: StartupSystemAction) {
        if (isFinishing) return
        val launched = when (action) {
            StartupSystemAction.NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    val permissions = if (Build.VERSION.SDK_INT >= 36) arrayOf(
                        Manifest.permission.POST_NOTIFICATIONS,
                        "android.permission.POST_PROMOTED_NOTIFICATIONS",
                    ) else arrayOf(Manifest.permission.POST_NOTIFICATIONS)
                    notificationPermissionRequest.launch(permissions)
                    true
                } else false
            }

            StartupSystemAction.LIVE_UPDATE_SETTINGS -> NotificationSettingsNavigator.openLiveUpdates(
                this,
            )

            StartupSystemAction.BATTERY_SETTINGS -> BackgroundSettingsNavigator.openBatteryOptimization(
                this,
            )
        }
        if (!launched) {
            startup.systemReturned()
            if (action != StartupSystemAction.NOTIFICATIONS) showToast(R.string.diag_value_not_available)
            continueStartup()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle("pending_alarm_navigation", pendingAlarmNavigation?.save())
        outState.putBundle("history_state", history.save())
        outState.putString("current_measurement", currentMeasurement?.route)
        navigator.save(outState)
        super.onSaveInstanceState(outState)
    }

    internal fun selectSection(owner: SectionOwner) {
        leaveAlarmEditor(AlarmEditorNavigation(AlarmEditorDestination.SECTION, section = owner))
    }

    internal fun openAnalysis(start: Long = 0, end: Long = 0) {
        // Keep only one contextual hop between the two views of the same period.
        if (detail == "history:analysis") navigator.select(SectionOwner.HISTORY)
        val route = when (selected) {
            SectionOwner.HISTORY -> "analysis:$start:$end"
            SectionOwner.SETTINGS -> "statistics"
            else -> if (end > start) "summary:$start:$end" else null
        }
        openDetail(SectionOwner.ANALYSIS, route)
    }

    private fun performSelectSection(owner: SectionOwner) {
        navigator.select(owner)
        detail = navigator.detail
        selected = navigator.selected
        showSection(selected)
    }

    private fun openPrivilegedAccessSettings() =
        openSettingsCategory(SettingsCategory.Advanced.route, SettingsContract.KEY_USE_ADB_PERMISSIONS)

    fun openSettingsCategory(category: String?, highlight: String? = null) =
        openDetail(SectionOwner.SETTINGS, category?.let { "settings:$it" }, highlight)

    internal fun openHelp(topic: String) = openDetail(SectionOwner.HELP, "help:$topic")

    internal fun openDiagnosticDetail(route: String, highlight: String? = null) =
        openDetail(SectionOwner.DIAGNOSTICS, route, highlight)

    private fun openDetail(owner: SectionOwner, route: String?, highlight: String? = null) {
        rating.resetVisit()
        if (route == null) return performSelectSection(owner)
        navigator.openDetail(owner, if (highlight == null) route else "$route:$highlight")
        selected = navigator.selected
        detail = navigator.detail
        showSection(selected)
    }

    private fun navigateUp() {
        if (selected == SectionOwner.HELP && detail != null) performNavigateUp()
        else leaveAlarmEditor(AlarmEditorNavigation(AlarmEditorDestination.UP))
    }

    private fun leaveAlarmEditor(navigation: AlarmEditorNavigation) {
        if (alarms.state.value.draft != null) {
            if (alarms.state.value.busy) return
            if (alarms.hasUnsavedChanges) {
                pendingAlarmNavigation = navigation
                return
            }
            alarms.discardDraft()
        }
        performAlarmNavigation(navigation)
    }

    private fun openAlarmEditor(id: Int?) {
        leaveAlarmEditor(AlarmEditorNavigation(AlarmEditorDestination.EDIT_ALARM, alarmId = id))
    }

    private fun performAlarmNavigation(navigation: AlarmEditorNavigation) {
        val previous = selected
        when (navigation.destination) {
            AlarmEditorDestination.DISMISS -> Unit

            AlarmEditorDestination.SECTION -> performSelectSection(requireNotNull(navigation.section))

            AlarmEditorDestination.UP -> performNavigateUp()

            AlarmEditorDestination.BACK -> handleNavigationBack(navigationBackCallback)

            AlarmEditorDestination.EDIT_ALARM -> {
                performSelectSection(SectionOwner.ALARMS)
                alarms.openLegacyAlarm(navigation.alarmId ?: -1)
            }

            AlarmEditorDestination.INTENT -> performRouteIntent(
                Intent().putExtras(requireNotNull(navigation.intentExtras)),
            )
        }
        // Only completed user selections and back actions can qualify. Intent routing,
        // restoration and fragment reattachment do not pass through this gate.
        val userAction = navigation.destination == AlarmEditorDestination.SECTION ||
            navigation.destination == AlarmEditorDestination.BACK
        if (rating.fromPlay && previous != selected && userAction) {
            rating.userNavigation(previous, selected, readyForRating(previous))
        }
    }

    internal fun onAlarmTriggered() = rating.resetVisit()

    private fun rateFromAbout() {
        if (!rating.openListing { openPlayListing(this) }) {
            showToast(R.string.rating_open_failed, android.widget.Toast.LENGTH_SHORT)
        }
    }

    @Composable
    private fun HomeRating(drawerClosed: Boolean, allowed: Boolean, monitoringLive: Boolean) {
        val visit = rating.request ?: return
        when {
            !allowed -> LaunchedEffect(visit) { rating.close(visit) }

            visit.showing -> RatingSheet(
                onPresent = { rating.presented(visit) },
                onDismiss = { rating.close(visit) },
                onDecline = rating::decline,
                onRate = { rating.openListing { openPlayListing(this) } },
            )

            !monitoringLive -> LaunchedEffect(visit) { rating.close(visit) }

            drawerClosed -> LaunchedEffect(visit) {
                rating.present(visit, startup.lastUpdateTime) {
                    selected == SectionOwner.CURRENT && hasWindowFocus() && readyForRating(visit.source)
                }
            }
        }
    }

    private fun readyForRating(previous: SectionOwner): Boolean {
        val active = !isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        return !(!active || startup.blocksContentDialogs || pendingAlarmNavigation != null) && when (previous) {
            SectionOwner.HISTORY -> history.state.value.run { !busy && !error && importError == null }
            SectionOwner.ALARMS -> alarmEditorClosed()
            else -> true
        }
    }

    private fun alarmEditorClosed() = alarms.state.value.run {
        draft == null && !busy && !draftConflict && readError == null && error == null && notice == null
    }

    private fun performNavigateUp() {
        navigator.back()
        selected = navigator.selected
        detail = navigator.detail
        showSection(selected)
    }

    private fun routeIntent(intent: Intent) {
        leaveAlarmEditor(AlarmEditorNavigation.route(intent))
    }

    private fun performRouteIntent(intent: Intent) {
        externalNavigationRequest++
        val owner = when {
            intent.hasExtra(BatteryInfoService.EXTRA_EDIT_ALARMS) -> SectionOwner.ALARMS

            intent.hasExtra(EXTRA_SECTION) -> SectionRegistry.owner(
                intent.getStringExtra(
                    EXTRA_SECTION,
                ),
            )

            else -> SectionOwner.CURRENT
        }
        val requestedDetail = intent.getStringExtra(EXTRA_DETAIL)
        currentMeasurement = requestedDetail?.takeIf {
            owner == SectionOwner.CURRENT && it.startsWith("measurement:")
        }?.removePrefix("measurement:")?.let(CurrentMeasurement::fromRoute)
        if (owner == SectionOwner.HISTORY && intent.hasExtra(EXTRA_HISTORY_HOURS)) {
            val metricName = intent.getStringExtra(EXTRA_HISTORY_METRIC)
            val metric =
                HistoryMetric.entries.firstOrNull { it.name == metricName } ?: HistoryMetric.LEVEL
            history.openWidgetRange(intent.getIntExtra(EXTRA_HISTORY_HOURS, -1), metric)
        }
        if (owner == SectionOwner.HELP && requestedDetail?.startsWith("help:") == true) {
            openHelp(requestedDetail.removePrefix("help:"))
            return
        }
        if (owner == SectionOwner.SETTINGS && requestedDetail?.startsWith("settings:") == true) {
            val route = requestedDetail.removePrefix("settings:")
            openSettingsCategory(route.substringBefore(':'), route.substringAfter(':', "").ifEmpty { null })
            return
        }
        performSelectSection(owner)
        if (owner == SectionOwner.DIAGNOSTICS) intent.getStringExtra(EXTRA_DETAIL)
            ?.takeIf { it.substringBefore(':') in setOf("monitor", "charging-tools") }?.let {
                openDiagnosticDetail(it.substringBefore(':'), it.substringAfter(':', "").ifEmpty { null })
            }
        if (owner == SectionOwner.ALARMS && intent.getStringExtra(EXTRA_DETAIL) == "alarm-edit") {
            openAlarmEditor(intent.getIntExtra(AlarmEditActivity.EXTRA_ALARM_ID, -1).takeIf { it >= 0 })
        }
    }

    private fun showSection(owner: SectionOwner) {
        if (!containerReady || supportFragmentManager.isStateSaved || (shown == owner && shownDetail == detail)) return
        val manager = supportFragmentManager
        val actionsOnly = owner == SectionOwner.DIAGNOSTICS && detail == null
        val targetTag = when (owner) {
            SectionOwner.DIAGNOSTICS ->
                "section:diagnostics:${
                    detail?.substringBefore(
                        ':',
                    ) ?: "actions"
                }"

            else -> "section:${owner.route}"
        }
        val target = if (owner in setOf(
                SectionOwner.CURRENT,
                SectionOwner.HISTORY,
                SectionOwner.ANALYSIS,
                SectionOwner.ALARMS,
                SectionOwner.HELP,
            )
        ) null
        else manager.findFragmentByTag(targetTag)
            ?: if (owner == SectionOwner.DIAGNOSTICS) DiagnosticsFragment().apply {
                arguments = Bundle().apply {
                    putBoolean("charging", detail?.substringBefore(':') == "charging-tools")
                    putBoolean("actionsOnly", actionsOnly)
                }
            } else newFragment(owner)
        manager.commitNow {
            setReorderingAllowed(true)
            for (fragment in manager.fragments) {
                if (fragment.tag?.startsWith("section:") == true && fragment !== target) {
                    hide(fragment)
                    setMaxLifecycle(fragment, Lifecycle.State.CREATED)
                }
            }
            if (target != null) {
                if (target.isAdded) {
                    show(target)
                    setMaxLifecycle(target, Lifecycle.State.RESUMED)
                } else if (actionsOnly) add(target, targetTag)
                else add(R.id.section_container, target, targetTag)
            }
        }
        if (target is DiagnosticsFragment) target.highlightAction(detail?.substringAfter(':', "")?.ifEmpty { null })
        activeDiagnosticsFragment = target as? DiagnosticsFragment
        if (actionsOnly) {
            val actions = (target as DiagnosticsFragment).monitorActions
            monitorActions =
                DiagnosticsFragment.OVERVIEW_KEYS.associateWith { actions.getValue(it) }
        }
        if (target is SettingsFragment) {
            val route = detail?.removePrefix("settings:")
            target.showCategory(route?.substringBefore(':'), route?.substringAfter(':', "")?.ifEmpty { null })
        }
        shown = owner
        shownDetail = detail
    }

    private fun newFragment(owner: SectionOwner): Fragment = when (owner) {
        SectionOwner.CURRENT -> error("Current State is rendered by Compose")
        SectionOwner.HISTORY -> error("History is rendered by Compose")
        SectionOwner.ANALYSIS -> error("Analysis is rendered by Compose")
        SectionOwner.ALARMS -> error("Alarms is rendered by Compose")
        SectionOwner.DIAGNOSTICS -> error("Diagnostics is rendered by Compose")
        SectionOwner.SETTINGS -> SettingsFragment()
        SectionOwner.HELP -> error("Help is rendered by Compose")
    }

    private fun openBatteryUsage() {
        try {
            startActivity(Intent(Intent.ACTION_POWER_USAGE_SUMMARY))
        } catch (_: Exception) {
            android.widget.Toast.makeText(
                this,
                R.string.current_usage_unavailable,
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }
}
