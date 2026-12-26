/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.history

import android.os.Bundle
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.AppInterval
import codes.swistak.batterymonitor.analysis.AppUsage
import codes.swistak.batterymonitor.analysis.ScreenSegment
import codes.swistak.batterymonitor.analysis.ScreenUsage
import codes.swistak.batterymonitor.analysis.appLabel
import codes.swistak.batterymonitor.analysis.localProfile
import codes.swistak.batterymonitor.logs.HistoryRangeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val MAX_HIGHLIGHTED_APPS = 3

internal data class HistoryActivityFilter(val apps: List<Pair<String, Int>> = emptyList()) {
    constructor(packageName: String?, userId: Int?) : this(
        packageName?.let { listOf(it to (userId ?: localProfile)) }.orEmpty(),
    )
}

internal fun Bundle.writeActivity(filter: HistoryActivityFilter?) {
    putStringArray("activity.packages", filter?.apps?.map { it.first }?.toTypedArray())
    putIntArray("activity.users", filter?.apps?.map { it.second }?.toIntArray())
}

internal fun Bundle.readActivity(): HistoryActivityFilter? {
    val packages = getStringArray("activity.packages")
    val users = getIntArray("activity.users")
    if (packages == null || users == null) return null
    return if (packages.size == users.size && packages.size <= MAX_HIGHLIGHTED_APPS) {
        HistoryActivityFilter(packages.zip(users.asList()).distinct())
    } else null
}

// Collapse adjacent samples for drawing, keeping gaps and individual apps for the cursor.
private fun <T> Sequence<T>.bands(start: (T) -> Long, end: (T) -> Long): List<HistoryRangeState> = buildList {
    for (item in this@bands) {
        val last = lastOrNull()
        if (last == null || last.end < start(item)) add(HistoryRangeState(start(item), end(item)))
        else if (last.end < end(item)) set(lastIndex, HistoryRangeState(last.start, end(item)))
    }
}

private fun List<HistoryRangeState>.activeAt(time: Long) = binarySearch {
    when {
        it.end <= time -> -1
        it.start > time -> 1
        else -> 0
    }
} >= 0

internal class HistoryActivity(
    screen: List<ScreenSegment>,
    apps: List<AppInterval>,
    filter: HistoryActivityFilter,
    val failed: Boolean = false,
    label: (String, Int) -> String = { pkg, _ -> pkg },
) {
    data class AppBand(val id: Pair<String, Int>, val name: String, val spans: List<HistoryRangeState>)

    val on = screen.asSequence().filter { it.on }.bands({ it.start }, { it.end })
    val off = screen.asSequence().filterNot { it.on }.bands({ it.start }, { it.end })
    val foreground = apps.asSequence().bands({ it.start }, { it.end })
    val byApp = apps.groupBy { it.packageName to it.userId }.mapValues { (id, intervals) ->
        AppBand(id, label(id.first, id.second), intervals.asSequence().bands({ it.start }, { it.end }))
    }
    val highlights = filter.apps.mapNotNull(byApp::get)
    val highlighted = highlights.singleOrNull()?.spans

    fun screenLabel(time: Long?) = when {
        time == null -> R.string.diag_profile_display
        on.activeAt(time) -> R.string.analysis_on
        off.activeAt(time) -> R.string.analysis_off
        else -> R.string.analysis_history_no_screen
    }

    fun appsAt(time: Long) = byApp.values.mapNotNull { if (it.spans.activeAt(time)) it.id else null }

    fun namesAt(time: Long): String? = appsAt(time).takeIf { it.isNotEmpty() }
        ?.joinToString { byApp.getValue(it).name }
}

@Composable
internal fun rememberHistoryActivity(range: HistoryRangeState, filter: HistoryActivityFilter?): HistoryActivity? {
    if (filter == null) return null
    val context = LocalContext.current.applicationContext
    var activation by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { activation++ }
    val activity by key(range, filter) {
        produceState<HistoryActivity?>(null, activation) {
            if (activation == 0) return@produceState
            value = withContext(Dispatchers.IO) {
                runCatching { AppUsage.collect(context, System.currentTimeMillis()) }
                val screen = runCatching { ScreenUsage.report(context, range.start, range.end).segments }
                val apps = runCatching { AppUsage.intervals(context, range.start, range.end) }
                HistoryActivity(
                    screen.getOrNull().orEmpty(),
                    apps.getOrNull().orEmpty(),
                    filter,
                    failed = screen.isFailure || apps.isFailure,
                ) { pkg, user -> appLabel(context, pkg, user) }
            }
        }
    }
    return activity
}

@Composable
internal fun HistoryActivityStrip(activity: HistoryActivity, range: HistoryRangeState, time: Long?) {
    val colors = MaterialTheme.colorScheme
    Column {
        Canvas(Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(top = 4.dp).height(12.dp)) {
            val scale = size.width.toDouble() / (range.end - range.start)
            fun x(at: Long) = ((at - range.start) * scale).toFloat().coerceIn(0f, size.width)
            val height = 5.dp.toPx()
            fun band(intervals: List<HistoryRangeState>, color: androidx.compose.ui.graphics.Color, top: Float) {
                for ((start, end) in intervals) {
                    drawRect(color, Offset(x(start), top), Size(x(end) - x(start), height))
                }
            }
            band(activity.off, colors.outlineVariant, 0f)
            band(activity.on, colors.primary, 0f)
            if (activity.highlighted != null) band(activity.foreground, colors.outlineVariant, size.height - height)
            band(activity.highlighted ?: activity.foreground, colors.tertiary, size.height - height)
            if (time != null) drawLine(colors.onSurface, Offset(x(time), 0f), Offset(x(time), size.height), 1.dp.toPx())
        }
        HistoryActivityCaption(activity, time)
    }
}

internal fun ColorScheme.appBandColor(index: Int) = when (index) {
    -1 -> onSurfaceVariant
    0 -> tertiary
    1 -> onSurface
    else -> secondary
}

@Composable
private fun activityCaptionText(activity: HistoryActivity, time: Long?): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val screen = activity.screenLabel(time)
    val screenLabel = stringResource(screen)
    val displayed = if (time == null) activity.highlights else activity.appsAt(time).map(activity.byApp::getValue)
    val fallback = stringResource(
        if (time == null) R.string.analysis_history_apps else R.string.analysis_history_no_app,
    )
    val single = activity.highlights.singleOrNull()
    val highlighted = single?.takeUnless { it in displayed }?.let {
        stringResource(R.string.analysis_history_highlight, it.name)
    }
    return buildAnnotatedString {
        val color = if (time == null || screen == R.string.analysis_on) colors.primary else colors.onSurfaceVariant
        withStyle(SpanStyle(color)) { append(screenLabel) }
        if (displayed.isEmpty()) {
            val tint = if (time == null) colors.tertiary else colors.onSurfaceVariant
            withStyle(SpanStyle(tint)) { append(" · $fallback") }
        }
        displayed.forEach { band ->
            val index = activity.highlights.indexOf(band)
            val tint = if (activity.highlights.isEmpty()) colors.tertiary else colors.appBandColor(index)
            append(" · ")
            withStyle(SpanStyle(tint)) {
                if (index >= 0 && single == null) append("${index + 1}. ")
                append(band.name)
            }
        }
        if (highlighted != null) append(" · $highlighted")
    }
}

@Composable
internal fun HistoryActivityCaption(activity: HistoryActivity, time: Long?, compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val caption = when {
        activity.failed -> AnnotatedString(stringResource(R.string.analysis_history_unavailable))

        activity.on.isEmpty() && activity.off.isEmpty() && activity.foreground.isEmpty() ->
            AnnotatedString(stringResource(R.string.analysis_history_no_data))

        else -> activityCaptionText(activity, time)
    }
    Text(
        caption,
        if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.labelSmall,
        color = colors.onSurfaceVariant,
        maxLines = if (compact) 1 else Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis,
    )
}
