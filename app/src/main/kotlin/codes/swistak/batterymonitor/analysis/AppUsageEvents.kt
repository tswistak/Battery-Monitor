/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.analysis

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context

internal data class AppInterval(
    val start: Long,
    val end: Long,
    val packageName: String,
    val uid: Int?,
    val userId: Int = (uid ?: 0) / PROFILE_UID_RANGE,
)

internal data class AppEvent(
    val time: Long,
    val packageName: String? = null,
    val userId: Int = 0,
    val activity: Int = 0,
    val resumed: Boolean = false,
    val uid: Int? = null,
)

internal fun appIntervals(events: Sequence<AppEvent>, start: Long, end: Long): List<AppInterval> {
    val active = mutableMapOf<Pair<String, Int>, MutableMap<Int, AppEvent>>()
    val result = mutableListOf<AppInterval>()

    fun finish(event: AppEvent, time: Long) {
        val from = maxOf(event.time, start)
        val until = minOf(time, end)
        if (from < until) {
            result += AppInterval(from, until, checkNotNull(event.packageName), event.uid, event.userId)
        }
    }

    for (event in events.takeWhile { it.time < end }) {
        if (event.packageName == null) {
            active.values.forEach { finish(it.values.first(), event.time) }
            active.clear()
            continue
        }
        val key = event.packageName to event.userId
        val activities = active[key]
        if (event.resumed) {
            // Carry the first resume time until the last activity in the package has paused.
            val first = activities?.values?.first() ?: event
            active.getOrPut(key) { mutableMapOf() }[event.activity] = first
        } else if (activities != null) {
            val first = activities.values.first()
            if (event.activity == 0) activities.clear() else activities.remove(event.activity)
            if (activities.isEmpty()) {
                finish(first, event.time)
                active.remove(key)
            }
        }
    }
    active.values.forEach { finish(it.values.first(), end) }
    return result.sortedBy { it.start }
}

@Suppress("DEPRECATION")
internal fun androidAppEvents(context: Context, start: Long, end: Long): List<AppEvent>? {
    val events = context.getSystemService(UsageStatsManager::class.java)?.queryEvents(start, end) ?: return null
    val current = UsageEvents.Event()
    val user = localProfile
    return buildList {
        while (events.getNextEvent(current)) {
            val time = current.timeStamp
            if (time !in start until end) continue
            when (current.eventType) {
                // MOVE_TO_* have the same values as ACTIVITY_RESUMED / PAUSED and also exist on API 26.
                UsageEvents.Event.MOVE_TO_FOREGROUND, UsageEvents.Event.MOVE_TO_BACKGROUND,
                UsageEvents.Event.ACTIVITY_STOPPED,
                -> {
                    val name = current.packageName
                    if (!name.isNullOrBlank()) {
                        val resumed = current.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                        val className: String? = current.className
                        val activity = className.hashCode()
                        add(AppEvent(time, name, user, activity, resumed))
                    }
                }

                UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.KEYGUARD_SHOWN,
                UsageEvents.Event.DEVICE_SHUTDOWN, UsageEvents.Event.DEVICE_STARTUP,
                -> add(AppEvent(time))
            }
        }
    }
}

private val eventLine = Regex("""^time=(\d+)\s+type=(\w+)(?:\s+package=(\S+))?""")
private val instance = Regex("""\binstanceId=(-?\d+)""")

private fun shellEvent(line: String, user: Int, range: LongRange): AppEvent? {
    val (timestamp, type, name) = eventLine.find(line)?.destructured ?: return null
    return timestamp.toLongOrNull()?.takeIf { it in range }?.let { time ->
        when (type) {
            "ACTIVITY_RESUMED", "ACTIVITY_PAUSED", "ACTIVITY_STOPPED",
            "MOVE_TO_FOREGROUND", "MOVE_TO_BACKGROUND",
            -> {
                val id = instance.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val resumed = type == "ACTIVITY_RESUMED" || type == "MOVE_TO_FOREGROUND"
                if (name.isBlank() || name == "null") null else AppEvent(time, name, user, id, resumed)
            }

            "DEVICE_SHUTDOWN", "DEVICE_STARTUP", "SCREEN_NON_INTERACTIVE", "KEYGUARD_SHOWN" -> AppEvent(time)

            else -> null
        }
    }
}

internal fun shellAppEvents(report: String, start: Long, end: Long): List<AppEvent>? {
    val events = linkedSetOf<AppEvent>()
    val range = start until end
    var user: Int? = null
    var unlocked = false
    var valid = false
    for (raw in report.lineSequence()) {
        val line = raw.trim()
        if (line.startsWith("user=")) {
            user = line.substringAfter('=').toIntOrNull()?.takeIf { it >= 0 }
            unlocked = false
        } else if (user != null && line.startsWith("Last 24 hour events (beginTime=")) {
            unlocked = true
            valid = true
        } else if (unlocked && user != null) {
            val event = shellEvent(line, user, range)
            if (event != null) events += event
        }
    }
    return if (valid) events.sortedBy { it.time } else null
}
