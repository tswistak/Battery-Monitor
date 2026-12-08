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

internal data class PowerMonitorDiscovery(
    val channels: List<PowerMonitorChannel> = emptyList(),
    val available: Boolean = false,
)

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

    suspend fun discover(retry: Boolean): PowerMonitorDiscovery = withTimeoutOrNull(timeoutMillis.milliseconds) {
        request(read = false, retry = retry).discovery
    } ?: mutex.withLock { state.discovery.copy(available = false) }

    suspend fun read(reuseFreshMillis: Long = 0): PowerMonitorBatch? = withTimeoutOrNull(timeoutMillis.milliseconds) {
        request(
            read = true,
            reuseFreshMillis = reuseFreshMillis,
        ).batch
    }

    private suspend fun request(read: Boolean, retry: Boolean = false, reuseFreshMillis: Long = 0): State<T> {
        val pending = mutex.withLock {
            val current = state
            if (!read && !retry && current.discovery.available) return current
            val existing = inFlight
            if (existing != null) return@withLock existing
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
        // A caller can time out or leave the screen without cancelling the shared platform request.
        val result = pending.result.await()
        return when {
            read && !pending.reads && result.discovery.available -> request(
                read = true,
                reuseFreshMillis = reuseFreshMillis,
            )

            retry && !pending.discovers -> request(read = read, retry = true)

            else -> result
        }
    }

    private suspend fun collect(current: State<T>, discover: Boolean, read: Boolean): State<T> {
        var next = current
        try {
            if (discover) {
                val monitors = platform.discover().groupBy(platform::channel).filterKeys {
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
                next = State(
                    PowerMonitorDiscovery(registrations.map { it.channel }, available = true),
                    registrations,
                    current.seen + monitors.keys,
                )
            }
            if (read) {
                val values = if (next.monitors.isEmpty()) emptyList()
                else platform.read(next.monitors.map { it.monitor })
                check(values.size == next.monitors.size)
                val elapsed = elapsedNow()
                val wall = wallNow()
                val rawSamples = next.monitors.zip(values).mapNotNull { (registration, counter) ->
                    counter?.let {
                        PowerMonitorSample(
                            registration.channel,
                            it.energyMicroJoules,
                            it.sourceElapsedMillis,
                            registration.identity,
                        )
                    }
                }
                next = next.copy(
                    batch = PowerMonitorBatch.fromRaw(
                        rawSamples,
                        elapsed,
                        wall,
                        next.discovery.channels,
                    ),
                )
            }
            return next
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            return next.copy(discovery = next.discovery.copy(available = false), batch = null)
        } catch (_: LinkageError) {
            return next.copy(discovery = next.discovery.copy(available = false), batch = null)
        }
    }
}
