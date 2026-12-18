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
package codes.swistak.batterymonitor.ui.widgets

import android.annotation.SuppressLint
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.logs.AutoLogExportProvider
import codes.swistak.batterymonitor.logs.HistoryMetric
import codes.swistak.batterymonitor.monitoring.charge.ChargeSettings
import codes.swistak.batterymonitor.settings.monitoringSettings
import codes.swistak.batterymonitor.ui.components.NumericInputResult
import codes.swistak.batterymonitor.ui.components.TooltipIconButton
import codes.swistak.batterymonitor.ui.components.parseLocalizedInt
import codes.swistak.batterymonitor.ui.theme.AppBatteryTheme
import codes.swistak.batterymonitor.ui.theme.BatterySpacing
import codes.swistak.batterymonitor.ui.theme.Brightness
import codes.swistak.batterymonitor.ui.theme.ColorSource
import codes.swistak.batterymonitor.widgets.WidgetConfiguration
import codes.swistak.batterymonitor.widgets.WidgetConfigurationStore
import codes.swistak.batterymonitor.widgets.WidgetFamily
import codes.swistak.batterymonitor.widgets.WidgetMetric
import codes.swistak.batterymonitor.widgets.WidgetPreviewData
import codes.swistak.batterymonitor.widgets.WidgetRenderer
import codes.swistak.batterymonitor.widgets.WidgetSize
import codes.swistak.batterymonitor.widgets.WidgetSizes
import codes.swistak.batterymonitor.widgets.WidgetStatusExtra
import codes.swistak.batterymonitor.widgets.WidgetTapAction
import codes.swistak.batterymonitor.widgets.WidgetUpdateDispatcher
import codes.swistak.batterymonitor.widgets.trendMetricLabel
import codes.swistak.batterymonitor.widgets.trendRangeLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class WidgetConfigurationActivity : ComponentActivity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        widgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        )
        val providerInfo = AppWidgetManager.getInstance(this).getAppWidgetInfo(widgetId)
        val family = providerInfo?.provider?.let { provider ->
            WidgetFamily.entries.firstOrNull {
                provider == ComponentName(
                    packageName,
                    it.providerName,
                )
            }
        }
        if (widgetId <= 0 || providerInfo == null || family == null ||
            (
                savedInstanceState != null && savedInstanceState.getInt(
                    STATE_WIDGET_ID,
                    widgetId,
                ) != widgetId
                )
        ) {
            Toast.makeText(this, R.string.widget_invalid_instance, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val store = WidgetConfigurationStore(this)
        val initial = store.load(widgetId, family)
        enableEdgeToEdge()
        setContent {
            AppBatteryTheme {
                WidgetConfigurationScreen(
                    widgetId,
                    family,
                    providerInfo,
                    initial,
                    onCancel = { finish() },
                    onSave = { configuration, show ->
                        if (familyForWidget(widgetId) != family) {
                            Toast.makeText(
                                this,
                                R.string.widget_invalid_instance,
                                Toast.LENGTH_SHORT,
                            ).show()
                            finish()
                            false
                        } else if (!withContext(Dispatchers.IO) {
                                store.save(widgetId, configuration) &&
                                    AutoLogExportProvider.transition(
                                        this@WidgetConfigurationActivity,
                                        Bundle().apply {
                                            putInt("widget", widgetId)
                                            putBoolean("selected", configuration.selectsCharge(family))
                                            if (show != null) putBoolean("show", show)
                                        },
                                    )
                            }
                        ) {
                            false
                        } else {
                            suspendCancellableCoroutine { continuation ->
                                WidgetUpdateDispatcher.refresh(this, intArrayOf(widgetId)) {
                                    if (continuation.isActive) continuation.resume(Unit)
                                }
                            }
                            setResult(
                                RESULT_OK,
                                Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId),
                            )
                            finish()
                            true
                        }
                    },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_WIDGET_ID, widgetId)
        super.onSaveInstanceState(outState)
    }

    private fun familyForWidget(id: Int): WidgetFamily? {
        if (id <= 0) return null
        val provider =
            AppWidgetManager.getInstance(this).getAppWidgetInfo(id)?.provider ?: return null
        return WidgetFamily.entries.firstOrNull {
            provider == ComponentName(packageName, it.providerName)
        }
    }

    companion object {
        private const val STATE_WIDGET_ID = "configuration_widget_id"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WidgetConfigurationScreen(
    widgetId: Int,
    family: WidgetFamily,
    providerInfo: AppWidgetProviderInfo,
    initial: WidgetConfiguration,
    onCancel: () -> Unit,
    onSave: suspend (WidgetConfiguration, Boolean?) -> Boolean,
) {
    var draftRecord by rememberSaveable(widgetId) { mutableStateOf(initial.encode()) }
    val draft = WidgetConfiguration.decode(draftRecord) ?: initial
    val context = LocalContext.current
    val settings = remember(context) { context.monitoringSettings() }
    var policy by remember(settings) { mutableStateOf(ChargeSettings.read(settings)) }
    DisposableEffect(settings) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            policy = ChargeSettings.read(settings)
        }
        settings.registerOnSharedPreferenceChangeListener(listener)
        onDispose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var showCharge by rememberSaveable(widgetId) { mutableStateOf<Boolean?>(null) }
    val suppressCharge = !(showCharge ?: !policy.suppressWidget(widgetId))
    val update: (WidgetConfiguration) -> Unit = {
        if (it.selectsCharge(family) != draft.selectsCharge(family)) {
            showCharge =
                true.takeIf { _ -> it.selectsCharge(family) && !initial.selectsCharge(family) && policy.unreliable }
        }
        draftRecord = it.encode()
    }
    val trendHours = draft.trendHours.takeIf { family == WidgetFamily.TREND }
    val previewData by key(trendHours, draft.trendMetric) {
        produceState<WidgetPreviewData?>(null, context) {
            value = WidgetUpdateDispatcher.previewData(context, trendHours, draft.trendMetric)
        }
    }
    val deviceConfiguration = LocalConfiguration.current
    val orientation = deviceConfiguration.orientation
    val targetSize by produceState<WidgetSize?>(null, context, widgetId, family, orientation) {
        value = withContext(Dispatchers.IO) {
            val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(widgetId)
            WidgetSizes.preview(family, options, orientation)
        }
    }
    val preview by produceState<Pair<WidgetSize, RemoteViews>?>(
        null,
        context,
        family,
        draft,
        suppressCharge,
        previewData,
        targetSize,
        deviceConfiguration,
    ) {
        val data = previewData ?: return@produceState
        val size = targetSize ?: return@produceState
        value = withContext(Dispatchers.IO) {
            size to WidgetRenderer.preview(
                context,
                family,
                draft,
                data,
                size.widthDp,
                size.heightDp,
                suppressCharge,
            )
        }
    }
    val (previewSize, remoteViews) = preview ?: (WidgetSizes.default(family) to null)
    val locale = deviceConfiguration.locales[0]
    val numberFormat = remember(locale) {
        NumberFormat.getIntegerInstance(locale).apply { isGroupingUsed = false }
    }
    var opacityInput by rememberSaveable(widgetId) {
        mutableStateOf(numberFormat.format(draft.backgroundOpacityPercent))
    }
    val parsedOpacity = parseLocalizedInt(opacityInput, locale, 0, 100, 1)
    val opacity = (parsedOpacity as? NumericInputResult.Valid)?.value
    val opacityLabel = stringResource(R.string.widget_background_opacity)
    var saving by remember { mutableStateOf(false) }
    var saveFailed by rememberSaveable(widgetId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    BackHandler(enabled = saving) { }
    Scaffold(modifier = Modifier.imePadding(), topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.widget_configure_title)) },
            navigationIcon = {
                TooltipIconButton(
                    label = stringResource(R.string.cancel),
                    onClick = onCancel,
                    enabled = !saving,
                ) {
                    Icon(
                        painterResource(R.drawable.ui_close),
                        contentDescription = stringResource(R.string.cancel),
                    )
                }
            },
        )
    }, bottomBar = {
        Surface(tonalElevation = 2.dp) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(20.dp),
            ) {
                if (saveFailed) Text(
                    stringResource(R.string.widget_save_failed),
                    color = MaterialTheme.colorScheme.error,
                )
                Button(
                    onClick = {
                        saving = true
                        saveFailed = false
                        scope.launch {
                            saveFailed =
                                !runCatching {
                                    onSave(draft, showCharge)
                                }.getOrDefault(false)
                            saving = false
                        }
                    },
                    enabled = !saving && opacity != null && draft.isValid(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.charging_diagnostics_save)) }
            }
        }
    }) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            WidgetPreview(providerInfo, Color(0xFFE1E8EF), previewSize, remoteViews)
            if (draft.backgroundOpacityPercent == 0) {
                WidgetPreview(providerInfo, Color(0xFF17232D), previewSize, remoteViews)
                Text(
                    stringResource(R.string.widget_transparent_warning),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                stringResource(R.string.widget_preview_note),
                style = MaterialTheme.typography.bodySmall,
            )
            HorizontalDivider()
            if (family == WidgetFamily.STATUS) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = draft.colorBatteryByLevel,
                            role = Role.Checkbox,
                            onValueChange = { update(draft.copy(colorBatteryByLevel = it)) },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
                ) {
                    Checkbox(checked = draft.colorBatteryByLevel, onCheckedChange = null)
                    Column {
                        Text(stringResource(R.string.settings_color_battery_by_level))
                        Text(
                            stringResource(R.string.settings_color_battery_by_level_summary),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            when (family) {
                WidgetFamily.STATUS -> ChoiceField(
                    stringResource(R.string.widget_status_extra),
                    draft.statusExtra,
                    WidgetStatusExtra.entries.map {
                        it to stringResource(
                            when (it) {
                                WidgetStatusExtra.NONE -> R.string.settings_restore_none
                                WidgetStatusExtra.TEMPERATURE -> R.string.current_temperature
                                WidgetStatusExtra.REMAINING_CHARGE -> R.string.remaining_charge
                            },
                        )
                    },
                ) { update(draft.copy(statusExtra = it)) }

                WidgetFamily.MEASUREMENTS -> MetricSelection(draft, update)

                WidgetFamily.TREND -> {
                    ChoiceField(
                        stringResource(R.string.current_measurements),
                        draft.trendMetric,
                        HistoryMetric.entries.map { it to stringResource(trendMetricLabel(it)) },
                    ) {
                        update(
                            draft.copy(trendMetric = it),
                        )
                    }
                    ChoiceField(
                        stringResource(R.string.history_range),
                        draft.trendHours,
                        listOf(
                            24,
                            72,
                            168,
                        ).map { it to stringResource(trendRangeLabel(it)) },
                    ) {
                        update(
                            draft.copy(
                                trendHours = it,
                            ),
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = draft.showYAxisLabels,
                                role = Role.Checkbox,
                                onValueChange = { update(draft.copy(showYAxisLabels = it)) },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
                    ) {
                        Checkbox(checked = draft.showYAxisLabels, onCheckedChange = null)
                        Text(stringResource(R.string.widget_y_axis_labels))
                    }
                }
            }
            if (draft.selectsCharge(family) && (policy.unreliable || policy.suppressWidget(widgetId))) {
                if (policy.unreliable) Text(stringResource(R.string.charge_warning))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = !suppressCharge, role = Role.Checkbox, onValueChange = { showCharge = it }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = !suppressCharge, onCheckedChange = null)
                    Text(stringResource(R.string.pref_show_remaining_charge))
                }
            }
            if (family != WidgetFamily.TREND || draft.trendMetric == HistoryMetric.TEMPERATURE) {
                ChoiceField(
                    stringResource(R.string.pref_temperature_unit),
                    draft.temperatureUnit,
                    listOf(
                        null to stringResource(R.string.widget_follow_app),
                        WidgetConfiguration.TEMPERATURE_CELSIUS to stringResource(R.string.celsius),
                        WidgetConfiguration.TEMPERATURE_FAHRENHEIT to stringResource(R.string.fahrenheit),
                    ),
                ) { update(draft.copy(temperatureUnit = it)) }
            }
            ChoiceField(
                stringResource(R.string.settings_brightness),
                draft.brightness,
                listOf(
                    null to stringResource(R.string.widget_follow_app),
                    Brightness.System to stringResource(R.string.settings_brightness_system),
                    Brightness.Light to stringResource(R.string.settings_brightness_light),
                    Brightness.Dark to stringResource(R.string.settings_brightness_dark),
                    Brightness.TrueBlack to stringResource(R.string.settings_brightness_true_black),
                ),
            ) { update(draft.copy(brightness = it)) }
            ChoiceField(
                stringResource(R.string.settings_color_palette),
                draft.colorSource,
                listOf(
                    null to stringResource(R.string.widget_follow_app),
                    ColorSource.Dynamic to stringResource(R.string.settings_color_palette_material_you),
                    ColorSource.BatteryBlue to stringResource(R.string.settings_color_palette_battery_blue),
                ),
            ) { update(draft.copy(colorSource = it)) }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) Text(
                stringResource(R.string.settings_color_palette_unavailable),
                style = MaterialTheme.typography.bodySmall,
            )
            Column {
                OutlinedTextField(
                    value = opacityInput,
                    onValueChange = {
                        opacityInput = it
                        (
                            parseLocalizedInt(
                                it,
                                locale,
                                0,
                                100,
                                1,
                            ) as? NumericInputResult.Valid
                            )?.let { value ->
                            update(draft.copy(backgroundOpacityPercent = value.value))
                        }
                    },
                    label = { Text(opacityLabel) },
                    suffix = {
                        Text(
                            NumberFormat.getPercentInstance(locale).format(1)
                                .filterNot(Char::isDigit).trim(),
                        )
                    },
                    isError = opacity == null,
                    supportingText = {
                        if (opacity ==
                            null
                        ) Text(stringResource(R.string.widget_background_opacity_error))
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Slider(
                    value = draft.backgroundOpacityPercent.toFloat(),
                    onValueChange = {
                        val value = it.roundToInt()
                        opacityInput = numberFormat.format(value)
                        update(draft.copy(backgroundOpacityPercent = value))
                    },
                    valueRange = 0f..100f,
                    steps = 99,
                    modifier = Modifier.semantics { contentDescription = opacityLabel },
                )
            }
            val tapOptions = buildList {
                addAll(
                    listOf(
                        WidgetTapAction.CURRENT_STATE to stringResource(R.string.tab_current_info),
                        WidgetTapAction.HISTORY to stringResource(R.string.tab_history),
                    ),
                )
                if (family != WidgetFamily.STATUS) {
                    add(WidgetTapAction.MEASUREMENT to stringResource(R.string.widget_measurement_details))
                }
            }
            ChoiceField(
                stringResource(R.string.widget_tap_action),
                draft.tapAction.takeIf { action -> tapOptions.any { it.first == action } }
                    ?: WidgetTapAction.CURRENT_STATE,
                tapOptions,
            ) { update(draft.copy(tapAction = it)) }
        }
    }
}

@Composable
private fun <T> ChoiceField(title: String, selected: T, options: List<Pair<T, String>>, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(options.first { it.first == selected }.second, modifier = Modifier.weight(1f))
                Icon(painterResource(R.drawable.ui_chev), contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (value, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = {
                        expanded = false
                        onSelect(value)
                    }, modifier = Modifier.semantics { this.selected = value == selected })
                }
            }
        }
    }
}

@Composable
private fun MetricSelection(draft: WidgetConfiguration, onChange: (WidgetConfiguration) -> Unit) {
    Column {
        Text(
            stringResource(R.string.widget_metric_selection),
            style = MaterialTheme.typography.labelLarge,
        )
        Text(
            stringResource(R.string.widget_metric_selection_hint),
            style = MaterialTheme.typography.bodySmall,
        )
        draft.metricOrder.forEachIndexed { index, metric ->
            key(metric) {
                val checked = metric in draft.selectedMetrics
                val canToggle = draft.canToggleMetric(metric)
                val label = metricLabel(metric)
                val moveUp = stringResource(R.string.settings_move_item_up, label)
                val moveDown = stringResource(R.string.settings_move_item_down, label)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = checked,
                                enabled = canToggle,
                                role = Role.Checkbox,
                                onValueChange = { onChange(draft.toggleMetric(metric)) },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
                    ) {
                        Checkbox(checked = checked, enabled = canToggle, onCheckedChange = null)
                        Text(label)
                    }
                    TooltipIconButton(
                        label = moveUp,
                        onClick = { onChange(draft.moveMetric(metric, -1)) },
                        enabled = index > 0,
                    ) {
                        Icon(painterResource(R.drawable.ui_up), contentDescription = moveUp)
                    }
                    TooltipIconButton(
                        label = moveDown,
                        onClick = { onChange(draft.moveMetric(metric, 1)) },
                        enabled = index < draft.metricOrder.lastIndex,
                    ) {
                        Icon(painterResource(R.drawable.ui_down), contentDescription = moveDown)
                    }
                }
            }
        }
    }
}

@Composable
private fun metricLabel(metric: WidgetMetric): String = stringResource(
    when (metric) {
        WidgetMetric.TEMPERATURE -> R.string.current_temperature
        WidgetMetric.VOLTAGE -> R.string.current_voltage
        WidgetMetric.CURRENT -> R.string.pref_cat_battery_current_main
        WidgetMetric.REMAINING_CHARGE -> R.string.remaining_charge
    },
)

@Composable
private fun WidgetPreview(
    providerInfo: AppWidgetProviderInfo,
    wallpaper: Color,
    size: WidgetSize,
    remoteViews: RemoteViews?,
) {
    val description = stringResource(R.string.widget_preview)
    Box(
        Modifier
            .fillMaxWidth()
            .background(wallpaper, MaterialTheme.shapes.medium)
            .padding(12.dp)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { viewContext ->
                object : AppWidgetHostView(viewContext) {
                    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = true

                    @SuppressLint("ClickableViewAccessibility")
                    override fun onTouchEvent(event: MotionEvent): Boolean = true
                }.apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    setAppWidget(AppWidgetManager.INVALID_APPWIDGET_ID, providerInfo)
                    setPadding(0, 0, 0, 0)
                }
            },
            update = { host -> remoteViews?.let(host::updateAppWidget) },
            modifier = Modifier.layout { measurable, constraints ->
                val width = size.widthDp.dp.roundToPx()
                val height = size.heightDp.dp.roundToPx()
                val widget = measurable.measure(Constraints.fixed(width, height))
                val scale = minOf(1f, constraints.maxWidth.toFloat() / width)
                layout((width * scale).roundToInt(), (height * scale).roundToInt()) {
                    widget.placeWithLayer(0, 0) {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = scale
                        scaleY = scale
                    }
                }
            },
        )
    }
}
