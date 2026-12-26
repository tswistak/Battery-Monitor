/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.current

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.PowerManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.common.DisplayStrings
import codes.swistak.batterymonitor.common.DurationFormatter
import codes.swistak.batterymonitor.common.NotificationSettingsNavigator
import codes.swistak.batterymonitor.common.operatingStatusLabel
import codes.swistak.batterymonitor.diagnostics.BackgroundSettingsNavigator
import codes.swistak.batterymonitor.logs.HistoryChartModel
import codes.swistak.batterymonitor.logs.HistoryMetric
import codes.swistak.batterymonitor.logs.LogsRepository
import codes.swistak.batterymonitor.monitoring.BatteryCurrent
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.monitoring.MonitoringDesiredState
import codes.swistak.batterymonitor.monitoring.PrivilegedBatteryReader
import codes.swistak.batterymonitor.monitoring.charge.ChargeDisplay
import codes.swistak.batterymonitor.monitoring.charge.ChargeSession
import codes.swistak.batterymonitor.monitoring.charge.ChargeSettings
import codes.swistak.batterymonitor.monitoring.charge.WidgetDecision
import codes.swistak.batterymonitor.monitoring.oldestMeasurementTime
import codes.swistak.batterymonitor.monitoring.presentation.CurrentDemand
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringCurrentState
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringUiState
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import codes.swistak.batterymonitor.settings.LongDurationFormat
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.temperatureUnit
import codes.swistak.batterymonitor.ui.components.ActionLabel
import codes.swistak.batterymonitor.ui.components.BatteryCellHero
import codes.swistak.batterymonitor.ui.components.CapabilityNotice
import codes.swistak.batterymonitor.ui.components.MeasurementChart
import codes.swistak.batterymonitor.ui.components.MetricDisplay
import codes.swistak.batterymonitor.ui.components.MetricGrid
import codes.swistak.batterymonitor.ui.components.TooltipIconButton
import codes.swistak.batterymonitor.ui.components.applicationDialogsAllowed
import codes.swistak.batterymonitor.ui.components.chargeEvidence
import codes.swistak.batterymonitor.ui.components.historyValue
import codes.swistak.batterymonitor.ui.history.HistoryChangeEffect
import codes.swistak.batterymonitor.ui.navigation.SectionOwner
import codes.swistak.batterymonitor.ui.settings.settingIcon
import codes.swistak.batterymonitor.ui.theme.BatterySpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Date
import kotlin.time.Duration.Companion.milliseconds

internal data class CurrentPreferences(
    val showRemainingCharge: Boolean,
    val preferAverageCurrent: Boolean,
    val currentRefreshMillis: Long,
    val currentMultiplier: Int,
    val fahrenheit: Boolean,
    val longDurationFormat: LongDurationFormat,
    val predictionMethod: String,
    val loggingEnabled: Boolean,
    val privilegedAccess: PrivilegedAccessSettings = PrivilegedAccessSettings(),
    val chargeEvidence: ChargeSession? = null,
    val colorBatteryByLevel: Boolean = SettingsContract.DEFAULT_COLOR_BATTERY_BY_LEVEL,
    val analysisSummary: String = SettingsContract.ANALYSIS_SESSION,
)

private fun SharedPreferences.currentPreferences(defaultTemperatureUnit: String) = CurrentPreferences(
    chargeEvidence = ChargeSettings.read(this).let { state ->
        state.evidence?.takeIf {
            ChargeSettings.visibility(this).let { values -> ChargeDisplay.entries.any(values::enabled) } ||
                WidgetDecision.FORCED in state.widgets.values
        }
    },
    showRemainingCharge = getBoolean(SettingsContract.KEY_SHOW_REMAINING_CHARGE, true),
    analysisSummary = getString(SettingsContract.KEY_ANALYSIS_SUMMARY, null) ?: SettingsContract.ANALYSIS_SESSION,
    colorBatteryByLevel = getBoolean(
        SettingsContract.KEY_COLOR_BATTERY_BY_LEVEL,
        SettingsContract.DEFAULT_COLOR_BATTERY_BY_LEVEL,
    ),
    preferAverageCurrent = getBoolean(
        SettingsContract.KEY_PREFER_AVERAGE_BATTERY_CURRENT,
        false,
    ),
    currentRefreshMillis = (
        getString(
            SettingsContract.KEY_BATTERY_CURRENT_REFRESH_INTERVAL,
            "2",
        )?.toLongOrNull()?.coerceIn(1, 3600) ?: 2
        ) * 1000,
    currentMultiplier = getString(
        SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER,
        "1",
    )?.toIntOrNull() ?: 1,
    privilegedAccess = PrivilegedAccessSettings.read(this),
    fahrenheit = temperatureUnit(defaultTemperatureUnit).convertToFahrenheit,
    longDurationFormat = LongDurationFormat.fromPreference(
        getString(SettingsContract.KEY_LONG_DURATION_FORMAT, null),
    ),
    predictionMethod = getString(SettingsContract.KEY_PREDICTION_TYPE, "-3") ?: "-3",
    loggingEnabled = getBoolean(SettingsContract.KEY_ENABLE_LOGGING, true),
)

internal data class CurrentReading(
    val milliAmps: Double?,
    val observedAtMillis: Long?,
    val source: String? = null,
    val acquiredAt: BatteryMeasurementTime? = null,
)

@Composable
internal fun CurrentStateRoute(
    viewModel: CurrentStateViewModel,
    monitoring: StateFlow<MonitoringUiState>,
    serviceCurrent: StateFlow<MonitoringCurrentState>,
    onCurrentDemand: (CurrentDemand?) -> Unit,
    onRefreshServiceCurrent: () -> Unit,
    settings: SharedPreferences,
    onSection: (SectionOwner) -> Unit,
    onBatteryUsage: () -> Unit,
    modifier: Modifier = Modifier,
    onMonitor: () -> Unit = { onSection(SectionOwner.DIAGNOSTICS) },
    requestedMeasurement: CurrentMeasurement? = null,
    onMeasurementHandled: () -> Unit = {},
    onAnalysis: (Long, Long) -> Unit = { _, _ -> onSection(SectionOwner.ANALYSIS) },
    rating: @Composable (allowed: Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val defaultTemperatureUnit = stringResource(R.string.default_temperature_unit)
    val state by monitoring.collectAsStateWithLifecycle()
    var settingsVersion by remember { mutableIntStateOf(0) }
    var notificationsEnabled by remember {
        mutableStateOf(
            NotificationManagerCompat.from(context).areNotificationsEnabled(),
        )
    }
    var powerUnrestricted by remember {
        mutableStateOf(
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(
                context.packageName,
            ),
        )
    }
    DisposableEffect(settings) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> settingsVersion++ }
        settings.registerOnSharedPreferenceChangeListener(listener)
        onDispose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        powerUnrestricted =
            (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(
                context.packageName,
            )
    }
    val preferences = remember(settingsVersion, defaultTemperatureUnit) {
        settings.currentPreferences(defaultTemperatureUnit)
    }
    var refreshCurrent by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val appContext = context.applicationContext
    val monitoringEnabled by produceState(true, appContext, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            callbackFlow {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        trySend(Unit)
                    }
                }
                ContextCompat.registerReceiver(
                    appContext,
                    receiver,
                    IntentFilter(MonitoringDesiredState.ACTION_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                trySend(Unit)
                awaitClose { appContext.unregisterReceiver(receiver) }
            }.conflate().collect {
                value = withContext(Dispatchers.IO) { MonitoringDesiredState.read(appContext) }
            }
        }
    }
    val latestPreferences by rememberUpdatedState(preferences)
    val latestRefreshCurrent by rememberUpdatedState(refreshCurrent)
    val rawCurrent by produceState(
        initialValue = viewModel.reading,
        lifecycleOwner,
        serviceCurrent,
    ) {
        viewModel.currentOwner.withLock {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow {
                    val current = latestPreferences
                    Triple(
                        CurrentDemand(current.currentRefreshMillis, current.preferAverageCurrent),
                        current.privilegedAccess,
                        latestRefreshCurrent,
                    )
                }.onEach { settings ->
                    PrivilegedAccess.initialize(context)
                    PrivilegedAccess.setEnabled(settings.second)
                }.combine(
                    serviceCurrent.map { it.connected }
                        .distinctUntilChanged(),
                ) { settings, connected ->
                    settings to connected
                }.collectLatest { (settings, connected) ->
                    val demand = settings.first
                    var usedPrivileged = false
                    try {
                        if (connected) {
                            onCurrentDemand(demand)
                            serviceCurrent.collect { current ->
                                value = current.sample.selected(demand.preferAverage)
                                    .also { viewModel.reading = it }
                            }
                        } else {
                            BatteryCurrent.setContext(context)
                            while (true) {
                                value = withContext(Dispatchers.IO) {
                                    BatteryCurrent.readVisibleCurrent(demand.preferAverage, readPrivileged = {
                                        usedPrivileged = true
                                        PrivilegedBatteryReader.shared.read()
                                    })
                                }.also { viewModel.reading = it }
                                delay(demand.refreshMillis.milliseconds)
                            }
                        }
                    } finally {
                        onCurrentDemand(null)
                        if (usedPrivileged) withContext(NonCancellable + Dispatchers.IO) {
                            PrivilegedBatteryReader.shared.whenIdle().get()
                        }
                    }
                }
            }
        }
    }
    val currentReading = rawCurrent?.let {
        CurrentReading(
            BatteryCurrent.scaleMicroAmps(it.microAmps, preferences.currentMultiplier),
            it.acquiredAt?.wallMillis,
            it.source,
            it.acquiredAt,
        )
    }
    var showFullRange by rememberSaveable { mutableStateOf(false) }
    var rangeCharging by rememberSaveable {
        mutableStateOf(state.snapshot?.predictionSelectionContext()?.first)
    }
    var rangeTarget by rememberSaveable {
        mutableStateOf(state.snapshot?.predictionSelectionContext()?.second)
    }
    val selectionContext = state.snapshot?.predictionSelectionContext()
    val samePredictionContext = selectionContext?.let {
        it.first == rangeCharging && it.second == rangeTarget
    } ?: true
    LaunchedEffect(selectionContext) {
        selectionContext?.let {
            if (!samePredictionContext) showFullRange = false
            rangeCharging = it.first
            rangeTarget = it.second
        }
    }
    val model = currentStateModel(
        state,
        showFullRange && samePredictionContext,
        monitoringEnabled = monitoringEnabled,
        notificationsEnabled = notificationsEnabled,
    )
    val logs = remember(context.applicationContext) { LogsRepository(context.applicationContext) }
    var trendRequest by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    HistoryChangeEffect(
        onActivated = { trendRequest = (trendRequest?.first ?: 0) + 1 to true },
        onChanged = { trendRequest = (trendRequest?.first ?: 0) + 1 to false },
    )
    val trend by produceState(
        viewModel.trend,
        preferences.loggingEnabled,
        trendRequest,
    ) {
        if (!preferences.loggingEnabled) {
            value = null
            viewModel.trend = null
            viewModel.trendRevision = null
            return@produceState
        }
        val request = trendRequest ?: return@produceState
        try {
            value = viewModel.refreshTrend(logs, request.second)
        } catch (exception: kotlinx.coroutines.CancellationException) {
            throw exception
        } catch (_: Exception) {
            // Keep the last usable trend; the next activation or mutation retries the read.
        }
    }
    CurrentStateScreen(
        model = model,
        preferences = preferences,
        currentReading = currentReading,
        onToggleTarget = { showFullRange = !showFullRange },
        onSection = onSection,
        onBatteryUsage = onBatteryUsage,
        onMonitor = onMonitor,
        onRefreshCurrent = {
            if (serviceCurrent.value.connected) onRefreshServiceCurrent() else refreshCurrent++
        },
        requestedMeasurement = requestedMeasurement,
        onMeasurementHandled = onMeasurementHandled,
        onAnalysis = onAnalysis,
        rating = rating,
        powerOptimized = !powerUnrestricted,
        trend = trend,
        onNotificationSettings = { NotificationSettingsNavigator.openNotifications(context) },
        onPowerSettings = {
            if (!BackgroundSettingsNavigator.openBatteryOptimization(context)) {
                android.widget.Toast.makeText(
                    context,
                    R.string.diag_value_not_available,
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        },
        modifier = modifier,
    )
}

private data class MetricDetail(
    val measurement: CurrentMeasurement,
    val display: MetricDisplay,
    val unit: String?,
    val source: String,
    val observedAtMillis: Long?,
    val missingReason: String? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CurrentStateScreen(
    model: CurrentStateModel,
    preferences: CurrentPreferences,
    currentReading: CurrentReading?,
    onToggleTarget: () -> Unit,
    onSection: (SectionOwner) -> Unit,
    onBatteryUsage: () -> Unit,
    modifier: Modifier = Modifier,
    onMonitor: () -> Unit = { onSection(SectionOwner.DIAGNOSTICS) },
    onRefreshCurrent: () -> Unit = {},
    powerOptimized: Boolean = false,
    onNotificationSettings: () -> Unit = {},
    onPowerSettings: () -> Unit = {},
    trend: HistoryChartModel? = null,
    requestedMeasurement: CurrentMeasurement? = null,
    onMeasurementHandled: () -> Unit = {},
    onAnalysis: (Long, Long) -> Unit = { _, _ -> onSection(SectionOwner.ANALYSIS) },
    rating: @Composable (allowed: Boolean) -> Unit = {},
) {
    val configuration = LocalConfiguration.current
    val resources = LocalResources.current
    val snapshot = model.snapshot
    val prediction = model.prediction
    val stale =
        model.condition == CurrentCondition.STALE || model.condition == CurrentCondition.DISABLED
    val operatingStatus = snapshot?.let { operatingStatusLabel(it.status) }
    val status = when (model.condition) {
        CurrentCondition.WAITING -> stringResource(R.string.current_waiting)

        CurrentCondition.DISABLED -> stringResource(R.string.current_monitor_disabled)

        CurrentCondition.STALE -> stringResource(R.string.current_stale)

        CurrentCondition.PAUSED -> stringResource(R.string.current_paused)

        CurrentCondition.TARGET_REACHED -> stringResource(
            R.string.current_target_reached,
            snapshot?.configuredPrediction?.targetPercent ?: 100,
        )

        CurrentCondition.BELOW_TARGET -> stringResource(
            R.string.current_below_target,
            snapshot?.configuredPrediction?.targetPercent ?: 0,
        )

        CurrentCondition.LOW -> stringResource(operatingStatus ?: R.string.current_low)

        CurrentCondition.INSUFFICIENT -> stringResource(operatingStatus ?: R.string.current_waiting)

        CurrentCondition.FULL, CurrentCondition.CHARGING, CurrentCondition
            .DISCHARGING, CurrentCondition.UNKNOWN,
        -> stringResource(
            operatingStatus ?: R.string.status_unknown,
        )
    }
    val plug = snapshot?.takeIf { it.plugged != BatteryInfo.PLUGGED_UNPLUGGED }
        ?.let { DisplayStrings.pluggeds.getOrNull(it.plugged) }?.trim(' ', '(', ')')
    val plugSource = snapshot?.fieldSources?.get("plugged")
    val operatingSource = if (snapshot?.status == BatteryInfo.STATUS_UNPLUGGED) plugSource
    else snapshot?.fieldSources?.get("status")
    val heroStatus =
        if (operatingSource != null && !stale && model.condition != CurrentCondition.TARGET_REACHED &&
            model.condition != CurrentCondition.BELOW_TARGET
        ) "$status ($operatingSource)" else status
    val heroPlug = if (plug != null && plugSource != null) "$plug ($plugSource)" else plug
    val remainingCharge =
        if (preferences.showRemainingCharge && snapshot?.remainingChargeMicroampHours != null) {
            stringResource(
                R.string.current_remaining_charge,
                DisplayStrings.formatChargeCompact(snapshot.remainingChargeMicroampHours),
            )
        } else ""
    val fullyCharged =
        snapshot?.status == BatteryInfo.STATUS_FULLY_CHARGED && snapshot.levelPercent == 100
    val estimate = when {
        snapshot == null || stale -> "—"

        fullyCharged -> stringResource(R.string.status_fully_charged)

        prediction?.targetReached == true && prediction.direction == BatteryInfo.Prediction.UNTIL_DRAINED &&
            snapshot.levelPercent != null &&
            snapshot.levelPercent < prediction.targetPercent -> stringResource(
            R.string.current_below_target,
            prediction.targetPercent,
        )

        prediction?.targetReached == true -> stringResource(
            R.string.current_target_reached,
            prediction.targetPercent,
        )

        snapshot.status == BatteryInfo.STATUS_NOT_CHARGING || snapshot
            .status == BatteryInfo.STATUS_FULLY_CHARGED -> stringResource(
            R.string.current_paused,
        )

        prediction?.direction == BatteryInfo.Prediction.NONE || prediction == null -> stringResource(
            R.string.current_no_prediction,
        )

        else -> "≈" + DurationFormatter.formatShort(
            resources,
            prediction.days * 1440 + prediction.hours * 60 + prediction.minutes,
            preferences.longDurationFormat,
        )
    }
    val target = model.targetPercent?.let { percent ->
        when {
            prediction?.targetReached == true && !stale && !fullyCharged -> ""

            prediction != null && prediction.direction != BatteryInfo.Prediction.NONE && !stale -> stringResource(
                R.string.activity_until_target,
                percent,
            )

            else -> stringResource(R.string.current_prediction_target, percent)
        }
    }.orEmpty()
    val method = when (preferences.predictionMethod) {
        "-1" -> stringResource(R.string.predictor_since_status_change)
        "-2" -> stringResource(R.string.predictor_long_term_ave)
        "-3" -> stringResource(R.string.predictor_conservative)
        else -> stringResource(R.string.predictor_sensitive)
    }
    val snapshotTime = snapshot?.observedAtMillis?.takeIf { it > 0 }
    fun measurementTime(key: String): Long? = snapshot?.fieldMeasurementTimes?.get(key)?.wallMillis
    val powerTime = oldestMeasurementTime(
        snapshot?.fieldMeasurementTimes?.get("voltage"),
        currentReading?.acquiredAt,
    )
    val sourceUnavailable = stringResource(R.string.diag_value_not_available)
    fun source(measurement: CurrentMeasurement): String =
        currentMeasurementSource(measurement, snapshot, currentReading?.source) ?: sourceUnavailable

    val unavailable = stringResource(R.string.current_unavailable)
    val power = BatteryCurrent.powerWatts(snapshot?.voltageMillivolts, currentReading?.milliAmps)
    val dashboardDetails = listOf(
        MetricDetail(
            CurrentMeasurement.TEMPERATURE,
            MetricDisplay(
                stringResource(R.string.current_temperature),
                snapshot?.temperatureTenthsCelsius?.let {
                    DisplayStrings.formatTemp(it, preferences.fahrenheit)
                } ?: unavailable,
            ),
            if (preferences.fahrenheit) "°F" else "°C",
            source(CurrentMeasurement.TEMPERATURE),
            measurementTime("temperature"),
        ),
        MetricDetail(
            CurrentMeasurement.VOLTAGE,
            MetricDisplay(
                stringResource(R.string.current_voltage),
                snapshot?.voltageMillivolts?.let {
                    DisplayStrings.formatVoltage(it)
                } ?: unavailable,
            ),
            "V",
            source(CurrentMeasurement.VOLTAGE),
            measurementTime("voltage"),
            if (snapshot?.voltageMillivolts == null) unavailable else null,
        ),
        MetricDetail(
            CurrentMeasurement.CURRENT,
            MetricDisplay(
                stringResource(R.string.pref_cat_battery_current_main),
                when {
                    currentReading?.milliAmps == null -> unavailable

                    else -> (if (currentReading.milliAmps > 0) "+" else "") + BatteryCurrent.formatMilliAmps(
                        currentReading.milliAmps,
                        configuration.locales[0],
                    ) + "\u00A0mA"
                },
            ),
            "mA",
            source(CurrentMeasurement.CURRENT),
            currentReading?.observedAtMillis,
            when {
                currentReading?.milliAmps == null -> stringResource(R.string.current_current_unavailable)
                else -> null
            },
        ),
        MetricDetail(
            CurrentMeasurement.POWER,
            MetricDisplay(
                stringResource(R.string.battery_power),
                power?.let {
                    historyValue(it, HistoryMetric.POWER, false, configuration.locales[0])
                } ?: unavailable,
            ),
            "W",
            source(CurrentMeasurement.POWER),
            powerTime?.wallMillis,
            stringResource(R.string.battery_power_explanation),
        ),
        MetricDetail(
            CurrentMeasurement.ANDROID_HEALTH,
            MetricDisplay(
                stringResource(R.string.current_android_health),
                snapshot?.let {
                    DisplayStrings.healths.getOrNull(it.health)
                } ?: unavailable,
            ),
            null,
            source(CurrentMeasurement.ANDROID_HEALTH),
            measurementTime("health"),
            stringResource(R.string.current_health_explanation),
        ),
    )
    val metrics =
        dashboardDetails.filter { it.measurement != CurrentMeasurement.POWER || power != null }
    val detailMetrics = dashboardDetails + MetricDetail(
        CurrentMeasurement.LEVEL,
        MetricDisplay(
            stringResource(R.string.history_battery_level),
            snapshot?.levelPercent?.takeIf { it in 0..100 }?.let {
                NumberFormat.getPercentInstance(configuration.locales[0]).format(it / 100.0)
            } ?: unavailable,
        ),
        "%",
        source(CurrentMeasurement.LEVEL),
        measurementTime("level"),
    ) + MetricDetail(
        CurrentMeasurement.REMAINING_CHARGE,
        MetricDisplay(
            stringResource(R.string.remaining_charge),
            snapshot?.remainingChargeMicroampHours?.let {
                stringResource(
                    R.string.remaining_charge_value,
                    DisplayStrings.formatChargeCompact(it),
                )
            } ?: unavailable,
        ),
        "mAh",
        source(CurrentMeasurement.REMAINING_CHARGE),
        measurementTime("charge_counter"),
        if (snapshot?.remainingChargeMicroampHours ==
            null
        ) stringResource(R.string.remaining_charge_unavailable) else null,
    )
    val dialogsAllowed = applicationDialogsAllowed()
    var detailSheet by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(requestedMeasurement) {
        requestedMeasurement?.let {
            detailSheet = it.route
            onMeasurementHandled()
        }
    }
    BoxWithConstraints(modifier) {
        val expanded = maxWidth >= 800.dp * LocalDensity.current.fontScale
        val singleColumn = maxWidth < 360.dp || LocalDensity.current.fontScale >= 1.6f
        val gap = if (expanded) 19.dp else BatterySpacing.normal
        val hero: @Composable () -> Unit = {
            BatteryCellHero(
                title = stringResource(R.string.nav_battery_group),
                level = snapshot?.levelPercent,
                colorByLevel = preferences.colorBatteryByLevel && !stale,
                onLevelClick = { detailSheet = CurrentMeasurement.LEVEL.route },
                onChargeWarning = if (preferences.chargeEvidence != null) {
                    { detailSheet = CurrentMeasurement.REMAINING_CHARGE.route }
                } else null,
                status = heroStatus,
                detail = heroPlug.orEmpty(),
                remainingCharge = remainingCharge,
                spokenSummary = listOfNotNull(
                    snapshot?.levelPercent?.let { "$it%" } ?: unavailable,
                    heroStatus,
                    heroPlug,
                    remainingCharge,
                    snapshot?.predictionSelectionContext()?.second?.let {
                        stringResource(
                            R.string.current_prediction_target,
                            it,
                        )
                    },
                ).joinToString(", "),
                modifier = Modifier.fillMaxWidth(),
                targetPercent = snapshot?.predictionSelectionContext()?.second,
                charging = snapshot?.status == BatteryInfo.STATUS_CHARGING,
                expanded = expanded,
            )
        }
        val lowNotice: @Composable () -> Unit = {
            CapabilityNotice(
                stringResource(R.string.current_low),
                stringResource(R.string.current_low_body),
            )
        }
        val predictionCard: @Composable () -> Unit = {
            OutlinedCard(
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.padding(
                        horizontal = if (expanded) 24.dp else 17.dp,
                        vertical = if (expanded) 22.dp else 13.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.time_remaining),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TooltipIconButton(label = stringResource(R.string.time_remaining), onClick = {
                            detailSheet = "prediction"
                        }) {
                            Icon(
                                painterResource(R.drawable.ui_info),
                                stringResource(R.string.time_remaining),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        buildAnnotatedString {
                            append(estimate)
                            if (target.isNotBlank()) withStyle(MaterialTheme.typography.bodyLarge.toSpanStyle()) {
                                append(" $target")
                            }
                        },
                        style = if (expanded) MaterialTheme.typography.headlineMedium.copy(
                            fontSize = 33.sp,
                            lineHeight = 44.sp,
                        ) else MaterialTheme.typography.headlineMedium,
                    )
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            method,
                            Modifier.alignByBaseline(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (model.hasAlternative && model.alternativeTargetPercent != null) TextButton(
                            onClick = onToggleTarget,
                            modifier = Modifier.alignByBaseline(),
                        ) {
                            Text(
                                stringResource(
                                    R.string.current_show_to_target,
                                    model.alternativeTargetPercent,
                                ),
                            )
                        }
                    }
                }
            }
        }
        val sinceChange: @Composable () -> Unit = {
            if (snapshot?.levelPercent != null && snapshot.lastStatusTimeMillis > 0 && snapshot.lastPercent >= 0) {
                val duration =
                    ((System.currentTimeMillis() - snapshot.lastStatusTimeMillis) / 60000).coerceIn(
                        0,
                        Int.MAX_VALUE.toLong(),
                    ).toInt()
                Text(
                    stringResource(
                        when (snapshot.lastStatus) {
                            BatteryInfo.STATUS_UNPLUGGED, BatteryInfo
                                .STATUS_DISCHARGING,
                            -> R.string.current_since_unplugged

                            BatteryInfo.STATUS_CHARGING -> R.string.current_since_connected

                            else -> R.string.current_since_change
                        },
                        snapshot.lastPercent,
                        snapshot.levelPercent,
                        DurationFormatter.formatShort(
                            resources,
                            duration,
                            preferences.longDurationFormat,
                        ),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        val measurementGrid: @Composable () -> Unit = {
            MetricGrid(
                metrics.mapIndexed { index, metric ->
                    metric.display.copy(
                        icon = listOfNotNull(
                            R.drawable.ui_temp,
                            R.drawable.ui_voltage,
                            R.drawable.ui_current,
                            R.drawable.ui_bolt.takeIf { power != null },
                            R.drawable.ui_heart,
                        )[index],
                    )
                },
                columns = if (singleColumn) 1 else 2,
                onMetricClick = { detailSheet = metrics[it].measurement.route },
                modifier = Modifier.fillMaxWidth(),
                expanded = expanded,
            )
        }
        val analysisSummary: @Composable () -> Unit = {
            AnalysisSummary(
                sinceReset = preferences.analysisSummary == SettingsContract.ANALYSIS_SINCE_RESET,
                statusTime = snapshot?.lastStatusTimeMillis,
                expanded = expanded,
                onAnalysis = onAnalysis,
            )
        }
        val trendHistory: @Composable () -> Unit = {
            if (preferences.loggingEnabled && trend != null && trend.count > 0) {
                OutlinedCard(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(
                        Modifier.padding(
                            horizontal = if (expanded) 22.dp else 15.dp,
                            vertical = if (expanded) 16.dp else 9.dp,
                        ),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.history_level_24h),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = { onSection(SectionOwner.HISTORY) }) {
                                ActionLabel(
                                    stringResource(R.string.nav_history),
                                    R.drawable.ui_history,
                                )
                            }
                        }
                        MeasurementChart(
                            trend,
                            HistoryMetric.LEVEL,
                            preferences.fahrenheit,
                            selectedId = null,
                            onSelect = {},
                            compact = true,
                            fixedPercentageScale = true,
                            compactChartHeight = if (expanded) 119.dp else 56.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else TextButton(onClick = { onSection(SectionOwner.HISTORY) }) {
                ActionLabel(
                    if (preferences.loggingEnabled) stringResource(R.string.nav_history)
                    else stringResource(R.string.current_history_off),
                    R.drawable.ui_history,
                )
            }
        }
        val alarmsAction: @Composable () -> Unit = {
            TextButton(onClick = { onSection(SectionOwner.ALARMS) }) {
                ActionLabel(stringResource(R.string.nav_alarms), R.drawable.ui_bell)
            }
        }
        val systemUsage: @Composable () -> Unit = {
            OutlinedButton(
                onClick = onBatteryUsage,
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                ActionLabel(
                    stringResource(R.string.current_system_usage),
                    R.drawable.ui_external,
                )
            }
        }
        val overview: @Composable (Modifier) -> Unit = { columnModifier ->
            Column(columnModifier, verticalArrangement = Arrangement.spacedBy(gap)) {
                hero()
                if (model.condition == CurrentCondition.LOW) lowNotice()
                predictionCard()
                sinceChange()
                if (expanded) Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(20.dp),
                ) {
                    Text(
                        stringResource(R.string.current_prediction_explanation),
                        Modifier.padding(horizontal = 20.dp, vertical = 17.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        val measurements: @Composable (Modifier) -> Unit = { columnModifier ->
            Column(columnModifier, verticalArrangement = Arrangement.spacedBy(gap)) {
                measurementGrid()
                trendHistory()
                if (preferences.analysisSummary != SettingsContract.ANALYSIS_HIDDEN) analysisSummary()
                if (expanded) OutlinedCard(
                    onClick = { onSection(SectionOwner.DIAGNOSTICS) },
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ui_current),
                            null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.nav_diagnostics),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                stringResource(R.string.diagnostics_summary),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(painterResource(R.drawable.ui_back), null, Modifier.rotate(180f))
                    }
                }
                alarmsAction()
                systemUsage()
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = if (expanded) BatterySpacing.xl else BatterySpacing.content,
                vertical = BatterySpacing.content,
            ),
            verticalArrangement = Arrangement.spacedBy(BatterySpacing.normal),
        ) {
            item(key = "monitor_status") {
                Text(
                    when (model.condition) {
                        CurrentCondition.STALE -> stringResource(
                            R.string.current_last_reading,
                            formatTimestamp(snapshotTime),
                        )

                        CurrentCondition.DISABLED -> stringResource(R.string.current_monitor_disabled)

                        CurrentCondition.WAITING -> stringResource(R.string.current_waiting)

                        else -> stringResource(
                            R.string.current_monitor_data,
                            formatTimestamp(snapshotTime),
                        )
                    },
                    modifier = Modifier
                        .clickable(onClick = onMonitor)
                        .heightIn(min = 48.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (stale) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (model.notificationsDisabled || powerOptimized) item(key = "monitor_capabilities") {
                CapabilityNotice(
                    title = stringResource(
                        when {
                            model.notificationsDisabled && powerOptimized -> R.string.current_monitor_attention
                            model.notificationsDisabled -> R.string.current_notifications_off
                            else -> R.string.current_power_optimized
                        },
                    ),
                    message = listOfNotNull(
                        stringResource(R.string.current_notifications_off_body).takeIf { model.notificationsDisabled },
                        stringResource(R.string.current_power_optimized_body).takeIf { powerOptimized },
                    ).joinToString(
                        "\n",
                    ),
                )
                if (model.notificationsDisabled) TextButton(onClick = onNotificationSettings) {
                    ActionLabel(
                        stringResource(R.string.diagnostics_notifications),
                        R.drawable.ui_bell,
                    )
                }
                if (powerOptimized) TextButton(onClick = onPowerSettings) {
                    ActionLabel(
                        stringResource(R.string.diagnostics_battery_optimization),
                        R.drawable.ui_battery,
                    )
                }
            }
            if (model.condition == CurrentCondition.STALE || model.condition == CurrentCondition.DISABLED) item(
                key = "monitor_action",
            ) {
                CapabilityNotice(status, stringResource(R.string.current_monitor_action))
                TextButton(onClick = onMonitor) {
                    ActionLabel(
                        stringResource(R.string.diag_monitor_operation),
                        settingIcon("background_monitoring"),
                    )
                }
            }
            if (expanded) {
                item(key = "expanded_content") {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        overview(Modifier.weight(1.02f))
                        measurements(Modifier.weight(1f))
                    }
                }
            } else {
                item(key = "hero") { hero() }
                if (model.condition == CurrentCondition.LOW) {
                    item(key = "low_notice") { lowNotice() }
                }
                item(key = "prediction") { predictionCard() }
                if (snapshot != null && snapshot.lastStatusTimeMillis > 0 && snapshot.lastPercent >= 0) {
                    item(key = "since_change") { sinceChange() }
                }
                item(key = "measurements_heading") {
                    Text(
                        stringResource(R.string.current_measurements),
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
                item(key = "measurement_grid") { measurementGrid() }
                item(key = "trend_history") { trendHistory() }
                if (preferences.analysisSummary != SettingsContract.ANALYSIS_HIDDEN) {
                    item(key = "analysis_summary") { analysisSummary() }
                }
                item(key = "alarms") { alarmsAction() }
                item(key = "system_usage") { systemUsage() }
            }
        }
    }
    rating(
        dialogsAllowed && detailSheet == null && requestedMeasurement == null &&
            model.condition != CurrentCondition.LOW && model.condition != CurrentCondition.DISABLED,
    )
    if (dialogsAllowed) detailSheet?.let { route ->
        val metric = detailMetrics.firstOrNull { it.measurement.route == route } ?: return@let
        ModalBottomSheet(onDismissRequest = { detailSheet = null }) {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(BatterySpacing.content),
                verticalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
            ) {
                Text(metric.display.label, style = MaterialTheme.typography.titleLarge)
                Text(metric.display.value, style = MaterialTheme.typography.headlineMedium)
                metric.unit?.let { Text(stringResource(R.string.current_detail_unit, it)) }
                Text(stringResource(R.string.current_detail_source, metric.source))
                Text(
                    stringResource(
                        R.string.current_detail_time,
                        formatTimestamp(metric.observedAtMillis),
                    ),
                )
                metric.missingReason?.let { Text(it) }
                if (metric.measurement ==
                    CurrentMeasurement.REMAINING_CHARGE
                ) preferences.chargeEvidence?.let {
                    Text(stringResource(R.string.charge_warning), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.charge_expected))
                    Text(chargeEvidence(resources, it))
                    Text(stringResource(R.string.pref_show_remaining_charge_help))
                }
                if (stale) Text(stringResource(R.string.current_stale))
                if (metric.measurement == CurrentMeasurement.LEVEL && remainingCharge.isNotBlank()) {
                    TextButton(onClick = {
                        detailSheet = CurrentMeasurement.REMAINING_CHARGE.route
                    }) {
                        ActionLabel(
                            stringResource(R.string.remaining_charge),
                            R.drawable.ui_battery,
                        )
                    }
                }
                if (metric.measurement == CurrentMeasurement.CURRENT) TextButton(onClick = onRefreshCurrent) {
                    ActionLabel(
                        stringResource(R.string.diag_action_refresh),
                        R.drawable.ui_refresh,
                    )
                }
                TextButton(onClick = {
                    detailSheet = null
                    onSection(SectionOwner.DIAGNOSTICS)
                }) {
                    ActionLabel(stringResource(R.string.nav_diagnostics), R.drawable.ui_current)
                }
            }
        }
    }
    if (dialogsAllowed && detailSheet == "prediction") ModalBottomSheet(onDismissRequest = {
        detailSheet = null
    }) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(BatterySpacing.content),
            verticalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
        ) {
            Text(
                stringResource(R.string.time_remaining),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(stringResource(R.string.current_prediction_method, method))
            Text(stringResource(R.string.current_prediction_target, prediction?.targetPercent ?: 0))
            Text(
                stringResource(
                    R.string.current_prediction_snapshot_time,
                    formatTimestamp(snapshotTime),
                ),
            )
            Text(stringResource(R.string.current_prediction_diagnostics))
            Text(stringResource(R.string.current_prediction_explanation))
        }
    }
}

@Composable
private fun formatTimestamp(value: Long?): String {
    val context = LocalContext.current
    return if (value == null || value <= 0) stringResource(R.string.status_unknown)
    else android.text.format.DateFormat.getDateFormat(context)
        .format(Date(value)) + " " + DisplayStrings.formatTime(context, Date(value))
}
