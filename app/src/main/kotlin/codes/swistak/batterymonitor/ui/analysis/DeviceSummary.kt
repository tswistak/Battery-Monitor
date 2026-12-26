/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.analysis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.NamedUsage
import codes.swistak.batterymonitor.analysis.ScreenTotals
import codes.swistak.batterymonitor.common.DurationFormatter
import codes.swistak.batterymonitor.settings.LongDurationFormat
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.processSettings
import java.text.NumberFormat

private const val DISPLAY_PRECISION = 0.01
private const val ONE_MINUTE = 60_000L
private const val ONE_DAY = 86_400_000L
private const val CHART_MIN_SPAN = 5
private const val MIDPOINT = 0.5f

@Composable
internal fun number(value: Double): String {
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) { NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 } }
    return if (value > 0 &&
        value < DISPLAY_PRECISION
    ) "<" + formatter.format(DISPLAY_PRECISION) else formatter.format(value)
}

@Composable
internal fun analysisDuration(millis: Long): String {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val locale = LocalConfiguration.current.locales[0]
    if (millis >= ONE_DAY) {
        val format = LongDurationFormat.fromPreference(
            context.processSettings().getString(SettingsContract.KEY_LONG_DURATION_FORMAT, null),
        )
        return DurationFormatter.formatShort(resources, ((millis + ONE_MINUTE / 2) / ONE_MINUTE).toInt(), format)
    }
    val time = if (millis < ONE_MINUTE) millis else (millis + ONE_MINUTE / 2) / ONE_MINUTE * ONE_MINUTE
    return DurationFormatter.formatCompact(locale, time) { resources.getString(it) }
}

@Composable
internal fun analysisRate(rate: Double?): String =
    rate?.let { stringResource(R.string.analysis_rate, number(it)) } ?: "—"

@Composable
internal fun points(amount: Double) = number(amount) + stringResource(R.string.percent_symbol)

@Composable
internal fun DeviceSummary(data: AnalysisData, app: NamedUsage?, history: () -> Unit) {
    val screen = data.screen
    val duration = screen.on.durationMs + screen.off.durationMs
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(
        onClick = history,
        shape = RoundedCornerShape(24.dp),
        color = colors.primaryContainer,
        contentColor = colors.onPrimaryContainer,
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (duration > 0) {
                DrainHeading(data, duration)
                if (screen.segments.isNotEmpty()) UsageChart(data, app)
            } else {
                Text(stringResource(R.string.analysis_missing), style = type.bodyMedium)
            }
            if (screen.pluggedMs > 0) {
                Text(
                    stringResource(R.string.analysis_plugged, analysisDuration(screen.pluggedMs)),
                    style = type.bodySmall,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (screen.partial &&
                        duration > 0
                    ) Text(stringResource(R.string.analysis_partial), style = type.bodySmall)
                }
                Text(stringResource(R.string.analysis_history), style = type.labelLarge)
                Spacer(Modifier.width(6.dp))
                Icon(painterResource(R.drawable.ui_history), null, Modifier.size(18.dp))
            }
        }
    }
    if (duration > 0) OutlinedCard(
        border = BorderStroke(1.dp, colors.outlineVariant),
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surface),
        shape = RoundedCornerShape(20.dp),
    ) {
        ScreenMetric(screen.on, true)
        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
        ScreenMetric(screen.off, false)
    }
}

@Composable
private fun DrainHeading(data: AnalysisData, duration: Long) {
    val type = MaterialTheme.typography
    val screen = data.screen
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.analysis_drop), style = type.labelLarge)
            Text(points(screen.drain), style = type.headlineLarge, fontWeight = FontWeight.SemiBold)
        }
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.weight(1f)) {
            if (screen.startLevel != null && screen.endLevel != null) {
                Text(
                    number(
                        screen.startLevel.toDouble(),
                    ) + "% → " + number(screen.endLevel.toDouble()) + "%",
                    style = type.titleMedium,
                )
            }
            Text(
                stringResource(R.string.analysis_device, analysisDuration(duration)),
                style = type.bodyMedium,
            )
        }
    }
}

@Composable
private fun ScreenMetric(total: ScreenTotals, active: Boolean) {
    val type = MaterialTheme.typography
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(if (active) R.drawable.ui_brightness else R.drawable.ui_moon),
            null,
            Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Column(Modifier.weight(1f)) {
            Text(stringResource(if (active) R.string.analysis_on else R.string.analysis_off), style = type.bodyMedium)
            Text(analysisDuration(total.durationMs), style = type.titleMedium)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(if (total.durationMs == 0L) "—" else points(total.drain), style = type.bodyMedium)
            Text(analysisRate(total.rate), style = type.titleMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun UsageChart(data: AnalysisData, app: NamedUsage?) {
    val segments = data.screen.segments
    val accent = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    val top = remember(segments) { segments.maxOfOrNull { maxOf(it.startLevel, it.endLevel) } ?: 100 }
    val bottom = remember(segments) { segments.minOfOrNull { minOf(it.startLevel, it.endLevel) } ?: 0 }
    val range = data.range
    Canvas(Modifier.fillMaxWidth().height(64.dp).padding(vertical = 6.dp)) {
        val span = (range.end - range.start).toDouble()
        val height = size.height - 12.dp.toPx()
        fun x(time: Long) = ((time - range.start) / span).toFloat().coerceIn(0f, 1f) * size.width
        fun y(level: Int) =
            height * (MIDPOINT + ((top + bottom) / 2f - level) / (top - bottom).coerceAtLeast(CHART_MIN_SPAN))
        fun strip(start: Long, end: Long, highlight: Boolean) {
            drawLine(
                if (highlight) accent else secondary,
                Offset(x(start), size.height),
                Offset(x(end), size.height),
                if (highlight) 6.dp.toPx() else 2.dp.toPx(),
            )
        }
        for (segment in segments) {
            drawLine(
                if (segment.plugged) secondary else accent,
                Offset(x(segment.start), y(segment.startLevel)),
                Offset(x(segment.end), y(segment.endLevel)),
                2.dp.toPx(),
                StrokeCap.Round,
            )
            strip(segment.start, segment.end, app == null && segment.on && !segment.plugged)
        }
        app?.row?.intervals?.forEach { strip(it.start, it.end, true) }
    }
}
