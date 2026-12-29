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
package codes.swistak.batterymonitor.monitoring.power

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

internal enum class PowerMonitorStatus {
    UNSUPPORTED,
    UNCHECKED,
    RUNNING,
    EMPTY,
    FILTERED,
    AVAILABLE,
    TIMEOUT,
    PROVIDER_FAILED,
    PLATFORM_FAILED,
    DENIED,
    READ_FAILED,
    READ_TIMEOUT,
}

internal data class PowerMonitorDiscovery(
    val channels: List<PowerMonitorChannel> = emptyList(),
    val available: Boolean = false,
    val status: PowerMonitorStatus = PowerMonitorStatus.UNCHECKED,
    val typeCounts: Map<Int, Int> = emptyMap(),
    val detectionMillis: Long? = null,
    val lastDataElapsedMillis: Long? = null,
) {
    val readFailed: Boolean
        get() = status == PowerMonitorStatus.READ_FAILED || status == PowerMonitorStatus.READ_TIMEOUT
}

internal data class PowerMonitorReadResult(val discovery: PowerMonitorDiscovery, val batch: PowerMonitorBatch? = null)

internal interface PowerMonitorPlatform<T> {
    suspend fun discover(): List<T>
    fun channel(monitor: T): PowerMonitorChannel
    suspend fun read(monitors: List<T>): List<PowerMonitorCounter?>
}

internal data class PowerMonitorCounter(val energyMicroJoules: Long, val sourceElapsedMillis: Long)

internal class PowerMonitorCollector<T>(
    private val platform: PowerMonitorPlatform<T>,
    private val scope: CoroutineScope,
    private val elapsedNow: () -> Long,
    private val wallNow: () -> Long,
    private val timeoutMillis: Long = 1_500,
) {
    private data class Registration<T>(val monitor: T, val channel: PowerMonitorChannel, val identity: String?)

    private data class State<T>(
        val discovery: PowerMonitorDiscovery = PowerMonitorDiscovery(),
        val monitors: List<Registration<T>> = emptyList(),
        val seen: Set<PowerMonitorChannel> = emptySet(),
        val batch: PowerMonitorBatch? = null,
    )

    private data class Request<T>(val discovers: Boolean, val reads: Boolean, val result: Deferred<State<T>>)

    private val mutex = Mutex()
    private var state = State<T>()
    private var inFlight: Request<T>? = null

    suspend fun discover(retry: Boolean): PowerMonitorDiscovery = request(read = false, retry = retry).discovery

    internal suspend fun cached(): PowerMonitorReadResult = mutex.withLock {
        PowerMonitorReadResult(state.discovery, state.batch)
    }

    suspend fun read(reuseFreshMillis: Long = 0): PowerMonitorBatch? = readWithStatus(reuseFreshMillis).batch

    suspend fun readWithStatus(reuseFreshMillis: Long = 0): PowerMonitorReadResult {
        val result = request(read = true, reuseFreshMillis = reuseFreshMillis)
        return PowerMonitorReadResult(result.discovery, result.batch)
    }

    private suspend fun request(read: Boolean, retry: Boolean = false, reuseFreshMillis: Long = 0): State<T> {
        val started = elapsedNow()
        val pending = mutex.withLock {
            val current = state
            val existing = inFlight?.takeUnless { it.result.isCancelled }
            if (existing != null) return@withLock existing
            if (!read && !retry && current.discovery.available) return current
            val recent = current.batch?.let { elapsedNow() - it.collectedElapsedMillis }
            if (read && current.discovery.available && recent != null && recent in 0..<reuseFreshMillis) {
                return current
            }
            val needsDiscovery = retry || !current.discovery.available
            val result = scope.async {
                val next = collect(current, needsDiscovery, read)
                mutex.withLock {
                    state = next
                    inFlight = null
                }
                next
            }
            Request(needsDiscovery, read, result).also { inFlight = it }
        }
        val result = pending.result.await()
        val needsRead = read && !pending.reads && result.discovery.available
        val needsRetry = retry && !pending.discovers
        if (!needsRead && !needsRetry) return result
        val remaining = timeoutMillis - (elapsedNow() - started)
        return withTimeoutOrNull(remaining.milliseconds) {
            request(read, retry, reuseFreshMillis)
        } ?: result.failed(if (needsRead) PowerMonitorStatus.READ_TIMEOUT else PowerMonitorStatus.TIMEOUT)
    }

    private fun State<T>.failed(status: PowerMonitorStatus, detectionMillis: Long? = null): State<T> = copy(
        discovery = discovery.copy(
            status = status,
            available = status == PowerMonitorStatus.READ_FAILED || status == PowerMonitorStatus.READ_TIMEOUT,
            detectionMillis = detectionMillis ?: discovery.detectionMillis,
        ),
        batch = null,
    )

    private suspend fun collect(current: State<T>, discover: Boolean, read: Boolean): State<T> {
        val started = elapsedNow()
        var next = current
        if (discover) {
            next = attempt(next, started, discovery = true) { register(current, started) }
        }
        return if (read && next.discovery.available) {
            attempt(next, started, discovery = false) { sample(next) }
        } else next
    }

    private suspend fun attempt(
        current: State<T>,
        started: Long,
        discovery: Boolean,
        action: suspend () -> State<T>,
    ): State<T> {
        fun failure(status: PowerMonitorStatus) =
            current.failed(status, if (discovery) elapsedNow() - started else null)

        val failed = if (discovery) PowerMonitorStatus.PLATFORM_FAILED else PowerMonitorStatus.READ_FAILED
        val timeout = if (discovery) PowerMonitorStatus.TIMEOUT else PowerMonitorStatus.READ_TIMEOUT
        val remaining = timeoutMillis - (elapsedNow() - started)
        if (remaining <= 0) return failure(timeout)
        val work = scope.async {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                failure(if (discovery) PowerMonitorStatus.DENIED else failed)
            } catch (_: RuntimeException) {
                failure(failed)
            } catch (_: LinkageError) {
                failure(failed)
            }
        }
        return try {
            withTimeoutOrNull(remaining.milliseconds) { work.await() } ?: failure(timeout)
        } finally {
            work.cancel()
        }
    }

    private suspend fun register(current: State<T>, started: Long): State<T> {
        val grouped = platform.discover().groupBy(platform::channel)
        val counts = grouped.entries.groupingBy { it.key.type }.fold(0) { count, entry -> count + entry.value.size }
        val monitors = grouped.filterKeys {
            it.type == PowerMonitorChannel.TYPE_CONSUMER || it.type == PowerMonitorChannel.TYPE_MEASUREMENT
        }
        val previous = current.monitors.associateBy { it.channel }
        val registrations = monitors.flatMap { (channel, group) ->
            if (group.size == 1) {
                val existing = previous[channel]
                val identity = when {
                    existing != null -> existing.identity
                    channel in current.seen -> UUID.randomUUID().toString()
                    else -> null
                }
                listOf(Registration(group.single(), channel, identity))
            } else group.map { monitor ->
                Registration(
                    monitor,
                    channel.copy(discriminator = UUID.randomUUID().toString()),
                    null,
                )
            }
        }
        val status = when {
            grouped.isEmpty() -> PowerMonitorStatus.EMPTY
            registrations.isEmpty() -> PowerMonitorStatus.FILTERED
            else -> PowerMonitorStatus.AVAILABLE
        }
        return State(
            PowerMonitorDiscovery(
                channels = registrations.map { it.channel },
                available = true,
                status = status,
                typeCounts = counts,
                detectionMillis = elapsedNow() - started,
                lastDataElapsedMillis = current.discovery.lastDataElapsedMillis,
            ),
            registrations,
            current.seen + monitors.keys,
        )
    }

    private suspend fun sample(current: State<T>): State<T> {
        val values = if (current.monitors.isEmpty()) emptyList()
        else platform.read(current.monitors.map { it.monitor })
        check(values.size == current.monitors.size)
        val rawSamples = current.monitors.zip(values).mapNotNull { (registration, counter) ->
            counter?.let {
                PowerMonitorSample(
                    registration.channel,
                    it.energyMicroJoules,
                    it.sourceElapsedMillis,
                    registration.identity,
                )
            }
        }
        val batch = PowerMonitorBatch.fromRaw(rawSamples, elapsedNow(), wallNow(), current.discovery.channels)
        val latest = batch.samples.maxOfOrNull { it.sourceElapsedMillis }
        val status = when {
            current.monitors.isEmpty() -> current.discovery.status
            latest == null -> PowerMonitorStatus.READ_FAILED
            else -> PowerMonitorStatus.AVAILABLE
        }
        return current.copy(
            batch = batch,
            discovery = current.discovery.copy(
                status = status,
                lastDataElapsedMillis = latest ?: current.discovery.lastDataElapsedMillis,
            ),
        )
    }
}
