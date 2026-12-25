/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import codes.swistak.batterymonitor.monitoring.notifications.AlarmNotifications
import codes.swistak.batterymonitor.ui.navigation.SectionOwner
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration.Companion.milliseconds

private const val PRESENTATION_DELAY_MILLIS = 500L

internal class RatingRequest(val source: SectionOwner) {
    var showing by mutableStateOf(false)
    var counted = false
}

internal class RatingViewModel(application: Application, private val io: CoroutineDispatcher) :
    AndroidViewModel(application) {
    constructor(application: Application) : this(application, Dispatchers.IO)

    val fromPlay = isGooglePlayInstall(application)
    private val store by lazy { RatingStore(application) }

    private var state = if (fromPlay) runCatching { store.read() }.getOrNull() else null
    private var entered: SectionOwner? = null
    var request by mutableStateOf<RatingRequest?>(null)
        private set

    private fun update(change: (RatingState) -> RatingState) {
        val current = state ?: return
        runCatching {
            val next = change(current)
            if (next != current) store.write(next)
            state = next
        }.onFailure {
            state = null
            resetVisit()
        }
    }

    fun foreground(now: Long = System.currentTimeMillis()) = update {
        val day = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
        it.foreground(now, day)
    }

    fun resetVisit() {
        entered = null
        request = null
    }

    fun onPause() {
        if (request?.counted != true || state?.suppressed == true) resetVisit()
    }

    fun userNavigation(from: SectionOwner, to: SectionOwner, ready: Boolean) {
        if (from == to) return
        val returning = entered == from && to == SectionOwner.CURRENT
        resetVisit()
        if (!ready || state?.canPrompt() != true) return
        if (to == SectionOwner.HISTORY || to == SectionOwner.ALARMS) entered = to
        if (returning) request = RatingRequest(from)
    }

    suspend fun present(visit: RatingRequest, lastUpdate: Long, ready: () -> Boolean) {
        try {
            delay(PRESENTATION_DELAY_MILLIS.milliseconds)
            val duration = withContext(io) {
                val context = getApplication<Application>()
                val alarm = runCatching { AlarmNotifications.hasActiveAlarms(context) }.getOrDefault(true)
                if (alarm) null else monitoredMillis(context)
            } ?: return
            if (request === visit && ready()) {
                visit.showing = state?.eligible(System.currentTimeMillis(), lastUpdate, duration) == true
            }
        } finally {
            if (!visit.showing) close(visit)
        }
    }

    fun presented(visit: RatingRequest, now: Long = System.currentTimeMillis()) {
        if (request !== visit || !visit.showing || visit.counted) return
        visit.counted = true
        update { it.copy(appearances = it.appearances + 1, lastAppearance = now) }
    }

    fun close(visit: RatingRequest) {
        if (request === visit) request = null
    }

    fun decline() = update { it.copy(suppressed = true) }

    fun openListing(launch: () -> Boolean): Boolean {
        if (!fromPlay || !launch()) return false
        decline()
        return true
    }
}
