/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.monitoring.presentation

import android.os.Bundle
import codes.swistak.batterymonitor.monitoring.CurrentSample
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal class MonitoringConnection {
    companion object {
        const val FIELD_PROCESS_ID = "monitoring_process_id"
        const val FIELD_SEQUENCE = "monitoring_sequence"
        const val FIELD_OBSERVED_AT = "monitoring_observed_at"
    }

    private val repository = MonitoringRepository()
    val state: StateFlow<MonitoringUiState> = repository.state
    private val mutableCurrent = MutableStateFlow(MonitoringCurrentState())
    val current: StateFlow<MonitoringCurrentState> = mutableCurrent
    private var currentToken: Long? = null

    fun expectCurrent(token: Long?) {
        currentToken = token
    }

    fun onCurrent(generation: Int, bundle: Bundle): Boolean = publishCurrent(
        generation,
        bundle.getString(FIELD_PROCESS_ID),
        bundle.getLong("current_sequence", -1),
        bundle.getLong("current_token", -1),
        currentSampleFromBundle(bundle),
    )

    internal fun publishCurrent(
        generation: Int,
        processId: String?,
        sequence: Long,
        token: Long,
        sample: CurrentSample,
    ): Boolean {
        if (!accepts(generation) || processId == null || processId != expectedProcessId || sequence < 0 ||
            token != currentToken
        ) return false
        val old = current.value
        if (old.processId == processId && sequence < old.sequence) return false
        mutableCurrent.value = MonitoringCurrentState(true, sample, processId, sequence)
        return true
    }

    private var started = false
    private var connected = false
    private var expectedProcessId: String? = null
    var generation: Int = 0
        private set

    fun start() {
        if (started) return
        started = true
        generation++
        repository.markInactive()
    }

    fun stop() {
        if (!started) return
        started = false
        generation++
        markDisconnected()
    }

    fun onServiceConnected(): Int {
        connected = true
        expectedProcessId = null
        return generation
    }

    fun onServiceDisconnected() {
        generation++
        markDisconnected()
    }

    fun accepts(generation: Int): Boolean = started && connected && generation == this.generation

    fun onHandshake(generation: Int, bundle: Bundle): Boolean {
        return onHandshake(generation, bundle.getString(FIELD_PROCESS_ID))
    }

    internal fun onHandshake(generation: Int, processId: String?): Boolean {
        if (!accepts(generation) || processId == null) return false
        expectedProcessId = processId
        val old = current.value
        mutableCurrent.value = if (old.processId == processId) old.copy(connected = true)
        else MonitoringCurrentState(connected = true, processId = processId)
        return true
    }

    internal fun acceptsSnapshot(generation: Int, processId: String?, sequence: Long): Boolean {
        if (!accepts(generation) || processId != expectedProcessId || sequence < 0L) return false
        val old = state.value
        return old.processId != processId || sequence >= old.sequence
    }

    fun onSnapshot(generation: Int, bundle: Bundle): Boolean {
        if (!accepts(generation)) return false
        if (bundle.getLong(FIELD_OBSERVED_AT) <= 0L) return false
        val processId = bundle.getString(FIELD_PROCESS_ID) ?: return false
        val sequence = bundle.getLong(FIELD_SEQUENCE, -1L)
        return acceptsSnapshot(generation, processId, sequence) && publishSnapshot(
            generation,
            processId,
            sequence,
            MonitoringSnapshot.fromBundle(bundle),
        )
    }

    internal fun publishSnapshot(
        generation: Int,
        processId: String,
        sequence: Long,
        snapshot: MonitoringSnapshot,
    ): Boolean {
        if (!acceptsSnapshot(generation, processId, sequence)) return false
        repository.publish(snapshot, processId, sequence)
        return true
    }

    private fun markDisconnected() {
        connected = false
        expectedProcessId = null
        currentToken = null
        mutableCurrent.value = current.value.copy(connected = false)
        repository.markInactive()
    }
}
