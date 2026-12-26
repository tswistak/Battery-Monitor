/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.history

import android.os.SystemClock
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.ScreenAnchors
import codes.swistak.batterymonitor.analysis.ScreenUsage
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.ui.components.applicationDialogsAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.time.format.FormatStyle
import java.util.Locale

internal fun historyDatePickerMillis(date: LocalDate): Long =
    date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

internal fun historyDatePickerDate(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()

internal data class HistoryRangeDraft(
    val range: HistoryRangeState?,
    val invalidMonth: Boolean = false,
    val invalidYear: Boolean = false,
)

internal fun historyDraftRange(
    mode: String,
    first: String,
    last: String,
    month: String,
    year: String,
    zone: ZoneId,
    firstMinute: Int? = null,
    lastMinute: Int? = null,
): HistoryRangeDraft {
    if (mode != "month" && mode != "year") return HistoryRangeDraft(
        range = runCatching {
            val start = LocalDate.parse(first)
            val end = LocalDate.parse(last)
            if (firstMinute == null && lastMinute == null) HistoryRangeState.days(start, end, zone)
            else {
                fun minute(date: LocalDate, value: Int) = date.atTime(minuteOfDay(value))
                    .let { local -> local.atZone(zone).also { require(it.toLocalDateTime() == local) } }
                HistoryRangeState(
                    minute(start, requireNotNull(firstMinute)).toInstant().toEpochMilli(),
                    minute(end, requireNotNull(lastMinute)).withLaterOffsetAtOverlap()
                        .plusMinutes(1).toInstant().toEpochMilli(),
                )
            }
        }.getOrNull(),
    )

    val selectedMonth = if (mode == "month") month.toIntOrNull()?.takeIf { it in 1..12 } else 1
    val selectedYear = year.toIntOrNull()?.takeIf { it in 1970..9999 }
    if (selectedMonth == null || selectedYear == null) return HistoryRangeDraft(
        range = null,
        invalidMonth = selectedMonth == null,
        invalidYear = selectedYear == null,
    )
    return HistoryRangeDraft(
        range = runCatching {
            val firstMonth = YearMonth.of(selectedYear, selectedMonth)
            val lastMonth = if (mode == "month") firstMonth else YearMonth.of(selectedYear, 12)
            HistoryRangeState.days(firstMonth.atDay(1), lastMonth.atEndOfMonth(), zone)
        }.getOrNull(),
    )
}

internal fun historyCalendarRangeTitle(range: HistoryRangeState, label: String, locale: Locale, zone: ZoneId): String {
    val pattern = if (label == "month") DateFormat.getBestDateTimePattern(locale, "MMy") else "uuuu"
    val start = Instant.ofEpochMilli(range.start).atZone(zone).toLocalDate()
    return DateTimeFormatter.ofPattern(pattern, locale).withDecimalStyle(DecimalStyle.of(locale))
        .format(start)
}

internal val analysisPresets = mapOf(
    "session" to R.string.analysis_history_session,
    "full" to R.string.analysis_history_full,
    "idle" to R.string.analysis_history_idle,
    "measurement" to R.string.analysis_history_measurement,
    "reset" to R.string.analysis_since_reset,
)

private const val MINUTES_PER_HOUR = 60
private const val LAST_MINUTE = 24 * MINUTES_PER_HOUR - 1
private const val HOURS_PER_WEEK = 7 * 24
private val hourRanges = setOf("1h", "6h", "24h", "72h", "7d")
internal val rollingHistoryRanges = hourRanges + analysisPresets.keys + setOf("today", "boot")

private fun minuteOfDay(minutes: Int) = LocalTime.of(minutes / MINUTES_PER_HOUR, minutes % MINUTES_PER_HOUR)

private fun ScreenAnchors.startFor(label: String) = when (label) {
    "session" -> sessionStart
    "full" -> full
    "idle" -> idleStart
    "measurement" -> measurement
    "reset" -> reset
    else -> null
}

internal fun analysisRange(label: String, anchors: ScreenAnchors?, now: Long, zone: ZoneId): HistoryRangeState? {
    if (label in hourRanges) {
        val hours = if (label == "7d") HOURS_PER_WEEK else label.dropLast(1).toInt()
        return HistoryRangeState.lastHours(hours, now)
    }
    val start = when (label) {
        "boot" -> (now - SystemClock.elapsedRealtime()).coerceAtLeast(0)

        "today" -> Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .atStartOfDay(zone).toInstant().toEpochMilli()

        else -> anchors?.startFor(label)
    }
    val end = when (label) {
        "session" -> anchors?.sessionEnd
        "idle" -> anchors?.idleEnd
        else -> null
    } ?: (now + 1)
    return if (start != null && start in 0..<end) HistoryRangeState(start, end) else null
}

@Composable
internal fun HistoryRangeControl(
    range: HistoryRangeState,
    rangeLabel: String,
    onRange: (HistoryRangeState, String) -> Unit,
    zone: ZoneId,
    compact: Boolean = false,
    analysis: Boolean = false,
) = HistoryRangeControl(
    HistoryUiState(range = range, rangeLabel = rangeLabel),
    onRange,
    zone,
    compact,
    analysis,
)

@Composable
private fun HistoryTimeDialog(start: Boolean, minutes: Int, onDone: (Int?) -> Unit) {
    val initial = minuteOfDay(minutes)
    val time = rememberTimePickerState(initial.hour, initial.minute, DateFormat.is24HourFormat(LocalContext.current))
    val title = if (start) R.string.analysis_history_start else R.string.analysis_history_end
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text(stringResource(title)) },
        text = { TimeInput(time, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = { onDone(time.hour * MINUTES_PER_HOUR + time.minute) }) {
                Text(stringResource(R.string.okay))
            }
        },
        dismissButton = {
            TextButton(onClick = { onDone(null) }) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
internal fun HistoryRangeControl(
    state: HistoryUiState,
    onRange: (HistoryRangeState, String) -> Unit,
    zone: ZoneId,
    compact: Boolean = false,
    analysis: Boolean = false,
) {
    val locale = LocalConfiguration.current.locales[0]
    val windowHeight = LocalWindowInfo.current.containerDpSize.height
    val dialogsAllowed = applicationDialogsAllowed()
    val format = remember(locale, zone) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale).withZone(zone)
    }
    val dateFormat = remember(locale) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    }
    var selection by rememberSaveable { mutableStateOf(state.rangeLabel) }
    var mode by rememberSaveable { mutableStateOf<String?>(null) }
    var first by rememberSaveable {
        mutableStateOf(
            Instant.ofEpochMilli(state.range.start).atZone(zone).toLocalDate().toString(),
        )
    }
    var last by rememberSaveable {
        mutableStateOf(
            Instant.ofEpochMilli(state.range.end - 1).atZone(zone).toLocalDate().toString(),
        )
    }
    var month by rememberSaveable { mutableStateOf(LocalDate.now(zone).monthValue.toString()) }
    var year by rememberSaveable { mutableStateOf(LocalDate.now(zone).year.toString()) }
    var firstMinute by rememberSaveable { mutableStateOf<Int?>(null) }
    var lastMinute by rememberSaveable { mutableStateOf<Int?>(null) }
    val context = LocalContext.current
    val title = when (state.rangeLabel) {
        in analysisPresets -> stringResource(analysisPresets.getValue(state.rangeLabel))

        "today" -> stringResource(R.string.analysis_history_today)

        "boot" -> stringResource(R.string.analysis_history_boot)

        "1h" -> stringResource(R.string.history_chart_1h)

        "6h" -> stringResource(R.string.history_chart_6h)

        "24h" -> stringResource(R.string.history_last_24h)

        "72h" -> stringResource(R.string.history_last_3d)

        "7d" -> stringResource(R.string.history_last_7d)

        "all" -> stringResource(R.string.history_all_history)

        "custom" -> stringResource(R.string.history_custom_range)

        "month", "year" -> remember(state.range, state.rangeLabel, locale, zone) {
            historyCalendarRangeTitle(state.range, state.rangeLabel, locale, zone)
        }

        else -> stringResource(R.string.history_range)
    }
    Surface(
        onClick = {
            selection = state.rangeLabel
            val start = Instant.ofEpochMilli(state.range.start).atZone(zone).toLocalDate()
            first = start.toString()
            last = Instant.ofEpochMilli(state.range.end - 1).atZone(zone).toLocalDate().toString()
            month = start.monthValue.toString()
            year = start.year.toString()
            val timed = state.rangeLabel == "custom" &&
                state.range != historyDraftRange("custom", first, last, "", "", zone).range
            fun minute(at: Long) =
                Instant.ofEpochMilli(at).atZone(zone).toLocalTime().toSecondOfDay() / MINUTES_PER_HOUR
            firstMinute = if (timed) minute(state.range.start) else null
            lastMinute = if (timed) minute(state.range.end - 1) else null
            mode = "choose"
        },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .padding(
                    horizontal = if (compact) 8.dp else 15.dp,
                    vertical = if (compact) 4.dp else 12.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painterResource(R.drawable.ui_calendar),
                null,
                Modifier.size(20.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    maxLines = when {
                        !compact -> Int.MAX_VALUE
                        state.rangeLabel == "custom" -> 2
                        else -> 1
                    },
                    overflow = TextOverflow.Ellipsis,
                )
                if (!compact && state.rangeLabel !in setOf("24h", "72h", "7d")) Text(
                    "${format.format(Instant.ofEpochMilli(state.range.start))} – ${
                        format.format(
                            Instant.ofEpochMilli(state.range.end - 1),
                        )
                    }",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!compact) Text(
                stringResource(R.string.history_change_range),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                painterResource(R.drawable.ui_chev),
                null,
                Modifier.size(20.dp),
            )
        }
    }
    if (mode == "choose" && dialogsAllowed) {
        var handled by remember { mutableStateOf(false) }
        val now = remember { System.currentTimeMillis() }
        val anchors by produceState<ScreenAnchors?>(null) {
            value = withContext(Dispatchers.IO) {
                runCatching { ScreenUsage.anchors(context.applicationContext, now) }.getOrNull()
            }
        }
        fun available(key: String) = key !in analysisPresets || analysisRange(key, anchors, now, zone) != null
        AlertDialog(onDismissRequest = {
            if (!handled && mode == "choose") {
                handled = true
                mode = null
            }
        }, title = { Text(stringResource(R.string.history_range)) }, text = {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .selectableGroup(),
            ) {
                val options = buildList {
                    if (analysis) addAll(analysisPresets.toList())
                    if (compact || analysis) {
                        add("1h" to R.string.history_chart_1h)
                        add("6h" to R.string.history_chart_6h)
                    }
                    add("24h" to R.string.history_last_24h)
                    add("72h" to R.string.history_last_3d)
                    add("7d" to R.string.history_last_7d)
                    add("today" to R.string.analysis_history_today)
                    add("custom" to R.string.history_custom_range)
                    add("boot" to R.string.analysis_history_boot)
                    if (!analysis) addAll(analysisPresets.toList())
                    add("month" to R.string.history_month)
                    add("year" to R.string.history_year)
                    if (!analysis) add("all" to R.string.history_all_history)
                }
                options.forEach { (value, label) ->
                    val enabled = available(value)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(selection == value, enabled = enabled, role = Role.RadioButton) {
                                selection = value
                            }
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selection == value, onClick = null, enabled = enabled)
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(label))
                            if (!enabled) Text(
                                stringResource(R.string.analysis_history_no_anchor),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }, confirmButton = {
            TextButton(enabled = available(selection), onClick = {
                if (!handled && mode == "choose") {
                    handled = true
                    when (selection) {
                        "custom", "month", "year" -> mode = selection

                        else -> {
                            val range =
                                analysisRange(selection, anchors, System.currentTimeMillis(), zone) ?: state.range
                            mode = null
                            onRange(range, selection)
                        }
                    }
                }
            }) { Text(stringResource(R.string.okay)) }
        }, dismissButton = {
            TextButton(onClick = {
                if (!handled && mode == "choose") {
                    handled = true
                    mode = null
                }
            }) { Text(stringResource(R.string.cancel)) }
        })
    }
    if (mode == "startDate" || mode == "endDate") {
        val pickerMode = mode
        var handled by remember(pickerMode) { mutableStateOf(false) }
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = historyDatePickerMillis(
                LocalDate.parse(if (pickerMode == "startDate") first else last).coerceIn(
                    LocalDate.of(1900, 1, 1),
                    LocalDate.of(9999, 12, 31),
                ),
            ),
            yearRange = 1900..9999,
            initialDisplayMode = if (windowHeight < 480.dp) {
                DisplayMode.Input
            } else {
                DisplayMode.Picker
            },
        )
        if (dialogsAllowed) DatePickerDialog(onDismissRequest = {
            if (!handled && mode == pickerMode) {
                handled = true
                mode = "custom"
            }
        }, modifier = Modifier.imePadding(), confirmButton = {
            TextButton(
                onClick = {
                    if (!handled && mode == pickerMode) pickerState.selectedDateMillis?.let {
                        handled = true
                        val selected = historyDatePickerDate(it).toString()
                        if (pickerMode == "startDate") first = selected else last = selected
                        mode = "custom"
                    }
                },
                enabled = pickerState.selectedDateMillis != null,
            ) { Text(stringResource(R.string.okay)) }
        }, dismissButton = {
            TextButton(onClick = {
                if (!handled && mode == pickerMode) {
                    handled = true
                    mode = "custom"
                }
            }) {
                Text(stringResource(R.string.cancel))
            }
        }) {
            DatePicker(pickerState, modifier = Modifier.verticalScroll(rememberScrollState()))
        }
    }
    if (mode in setOf("startTime", "endTime") && dialogsAllowed) {
        val isStart = mode == "startTime"
        val minutes = (if (isStart) firstMinute else lastMinute) ?: 0
        HistoryTimeDialog(isStart, minutes) { chosen ->
            if (chosen != null) {
                if (isStart) firstMinute = chosen else lastMinute = chosen
            }
            mode = "custom"
        }
    }
    if (mode in setOf("custom", "month", "year")) {
        val editorMode = mode!!
        var handled by remember(editorMode) { mutableStateOf(false) }

        fun selectedRange() = historyDraftRange(editorMode, first, last, month, year, zone, firstMinute, lastMinute)
        val draft = selectedRange()
        val range = draft.range
        val confirm: () -> Unit = {
            if (!handled && mode == editorMode) {
                selectedRange().range?.let { valid ->
                    handled = true
                    mode = null
                    onRange(valid, editorMode)
                }
            }
        }
        if (dialogsAllowed) AlertDialog(
            onDismissRequest = {
                if (!handled && mode == editorMode) {
                    handled = true
                    mode = null
                }
            },
            modifier = Modifier.imePadding(),
            title = { Text(stringResource(R.string.history_range)) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (editorMode == "custom") {
                        OutlinedButton(onClick = {
                            if (!handled && mode == editorMode) {
                                handled = true
                                mode = "startDate"
                            }
                        }) {
                            Text(
                                stringResource(
                                    R.string.history_from,
                                    dateFormat.format(LocalDate.parse(first)),
                                ),
                            )
                        }
                        OutlinedButton(onClick = {
                            if (!handled && mode == editorMode) {
                                handled = true
                                mode = "endDate"
                            }
                        }) {
                            Text(
                                stringResource(
                                    R.string.history_through,
                                    dateFormat.format(LocalDate.parse(last)),
                                ),
                            )
                        }
                        if (firstMinute != null && lastMinute != null) {
                            val timeFormat = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
                            fun formatted(minute: Int) = timeFormat.format(minuteOfDay(minute))
                            TextButton(onClick = { mode = "startTime" }) {
                                Text(stringResource(R.string.history_from, formatted(firstMinute!!)))
                            }
                            TextButton(onClick = { mode = "endTime" }) {
                                Text(stringResource(R.string.history_through, formatted(lastMinute!!)))
                            }
                            TextButton(onClick = {
                                firstMinute = null
                                lastMinute = null
                            }) { Text(stringResource(R.string.analysis_history_whole_days)) }
                        } else {
                            TextButton(onClick = {
                                firstMinute = 0
                                lastMinute = LAST_MINUTE
                            }) { Text(stringResource(R.string.analysis_history_set_times)) }
                            Text(
                                stringResource(R.string.history_calendar_days),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (range == null) Text(
                            stringResource(R.string.history_invalid_range),
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        val monthEditor = editorMode == "month"
                        CalendarNumberField(
                            value = year,
                            onValueChange = { year = it },
                            label = stringResource(R.string.history_year),
                            errorText = if (draft.invalidYear) {
                                stringResource(R.string.history_invalid_year)
                            } else null,
                            imeAction = if (monthEditor) ImeAction.Next else ImeAction.Done,
                            onDone = confirm,
                        )
                        if (monthEditor) CalendarNumberField(
                            value = month,
                            onValueChange = { month = it },
                            label = stringResource(R.string.history_month),
                            errorText = if (draft.invalidMonth) {
                                stringResource(R.string.history_invalid_month)
                            } else null,
                            imeAction = ImeAction.Done,
                            onDone = confirm,
                        )
                        if (range == null && !draft.invalidYear && !draft.invalidMonth) Text(
                            stringResource(R.string.history_calendar_period_unavailable),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = confirm, enabled = range != null) {
                    Text(stringResource(R.string.okay))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (!handled && mode == editorMode) {
                        handled = true
                        mode = null
                    }
                }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun CalendarNumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    errorText: String?,
    imeAction: ImeAction,
    onDone: () -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = if (errorText != null) Modifier.semantics { error(errorText) } else Modifier,
        label = { Text(label) },
        supportingText = if (errorText != null) ({ Text(errorText) }) else null,
        isError = errorText != null,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        singleLine = true,
    )
}
