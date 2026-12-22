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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds

class PowerMonitorDiscoveryTest {
    private val rail = PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "CPU")
    private val consumer = PowerMonitorChannel(PowerMonitorChannel.TYPE_CONSUMER, "CPU")

    @Test
    fun `empty and unsupported callbacks stay distinct and counts precede filtering`() = runBlocking {
        var returned = emptyList<PowerMonitorChannel>()
        var clock = 100L
        val collector = collector(
            elapsedNow = { clock },
            discover = {
                clock += 37
                returned
            },
        )
        val empty = collector.discover(false)
        assertEquals(PowerMonitorStatus.EMPTY, empty.status)
        assertEquals(37L, empty.detectionMillis)
        assertTrue(empty.typeCounts.isEmpty())

        returned = listOf(rail.copy(type = 7), rail.copy(type = 7))
        val filtered = collector.discover(true)
        assertEquals(PowerMonitorStatus.FILTERED, filtered.status)
        assertTrue(filtered.channels.isEmpty())
        assertEquals(mapOf(7 to 2), filtered.typeCounts)

        returned = returned + listOf(consumer, rail, rail)
        val available = collector.discover(true)
        assertEquals(PowerMonitorStatus.AVAILABLE, available.status)
        assertEquals(mapOf(7 to 2, consumer.type to 1, rail.type to 2), available.typeCounts)
        assertEquals(3, available.channels.size)
    }

    @Test
    fun `rejection and security denial are retriable failures and preserve prior channels`() = runBlocking {
        var failure: RuntimeException? = null
        val collector = collector(discover = {
            failure?.let { throw it }
            listOf(rail)
        })
        assertTrue(collector.discover(false).available)
        failure = RejectedExecutionException()
        val rejected = collector.discover(true)
        assertEquals(PowerMonitorStatus.PLATFORM_FAILED, rejected.status)
        assertFalse(rejected.available)
        assertEquals(listOf(rail), rejected.channels)
        failure = SecurityException()
        assertEquals(PowerMonitorStatus.DENIED, collector.discover(false).status)
        failure = null
        assertEquals(PowerMonitorStatus.AVAILABLE, collector.discover(false).status)
    }

    @Test
    fun `late callback cannot displace the result of a manual retry`() = runBlocking {
        var attempts = 0
        var late: (() -> Unit)? = null
        val collector = collector(
            timeoutMillis = 100,
            discover = {
                if (++attempts == 1) suspendCancellableCoroutine { continuation ->
                    late = { continuation.resume(listOf(consumer)) }
                } else listOf(rail)
            },
        )
        val retry = try {
            withTimeout(5_000.milliseconds) {
                assertEquals(PowerMonitorStatus.TIMEOUT, collector.discover(false).status)
                collector.discover(true)
            }
        } finally {
            late?.invoke()
        }
        yield()
        assertEquals(listOf(rail), retry.channels)
        assertEquals(retry, collector.discover(false))
        assertEquals(2, attempts)
    }

    @Test
    fun `switching tabs during refresh joins the new discovery instead of returning cached empty`() = runBlocking {
        val callback = CompletableDeferred<List<PowerMonitorChannel>>()
        var requests = 0
        val collector = collector(discover = {
            if (++requests == 1) emptyList() else callback.await()
        })
        assertEquals(PowerMonitorStatus.EMPTY, collector.discover(false).status)
        val refresh = async(start = CoroutineStart.UNDISPATCHED) { collector.discover(true) }
        val nextTab = async(start = CoroutineStart.UNDISPATCHED) { collector.discover(false) }
        refresh.cancelAndJoin()
        callback.complete(listOf(rail))
        assertEquals(listOf(rail), nextTab.await().channels)
        assertEquals(2, requests)
    }

    @Test
    fun `platform cancellation propagates and releases the pending request`() = runBlocking {
        var cancelled = true
        val collector = collector(discover = {
            if (cancelled) throw CancellationException()
            listOf(rail)
        })
        val caller = async { collector.discover(false) }
        caller.join()
        assertTrue(caller.isCancelled)
        cancelled = false
        assertEquals(listOf(rail), collector.discover(true).channels)
    }

    @Test
    fun `history and diagnostics share discovery and sampling after a caller leaves`() = runBlocking {
        withTimeout(5_000.milliseconds) {
            val started = CompletableDeferred<Unit>()
            val channels = CompletableDeferred<List<PowerMonitorChannel>>()
            val sample = CompletableDeferred<PowerMonitorCounter>()
            var discoveries = 0
            var reads = 0
            val collector = collector(
                discover = {
                    discoveries++
                    started.complete(Unit)
                    channels.await()
                },
                read = {
                    reads++
                    listOf(sample.await())
                },
            )
            val leaving = async { collector.discover(false) }
            started.await()
            val history = async(start = CoroutineStart.UNDISPATCHED) { collector.read(reuseFreshMillis = 1_500) }
            val diagnostics = async(start = CoroutineStart.UNDISPATCHED) { collector.readWithStatus() }
            leaving.cancelAndJoin()
            channels.complete(listOf(rail))
            yield()
            sample.complete(PowerMonitorCounter(10, 800))
            val result = diagnostics.await()
            assertEquals(800L, result.discovery.lastDataElapsedMillis)
            assertEquals(requireNotNull(result.batch), history.await())
            assertEquals(1, discoveries)
            assertEquals(1, reads)
        }
    }

    @Test
    fun `unreadable counters keep raw values without advancing the last valid source time`() = runBlocking {
        var counters = listOf(PowerMonitorCounter(10, 670), PowerMonitorCounter(20, 800))
        val collector = collector(discover = { listOf(rail, consumer) }, read = { counters })
        assertEquals(800L, collector.readWithStatus().discovery.lastDataElapsedMillis)
        counters = listOf(PowerMonitorCounter(-1, 900), PowerMonitorCounter(30, 1_001))
        val unreadable = collector.readWithStatus()
        assertEquals(PowerMonitorStatus.READ_FAILED, unreadable.discovery.status)
        assertEquals(800L, unreadable.discovery.lastDataElapsedMillis)
        val batch = requireNotNull(unreadable.batch)
        assertTrue(batch.samples.isEmpty())
        assertEquals(listOf(-1L, 30L), batch.rawSamples.map { it.energyMicroJoules })

        counters = emptyList()
        val incomplete = collector.readWithStatus()
        assertEquals(PowerMonitorStatus.READ_FAILED, incomplete.discovery.status)
        assertEquals(800L, incomplete.discovery.lastDataElapsedMillis)
        assertNull(incomplete.batch)
    }

    @Test
    fun `a stalled read preserves discovery and a subsequent history request can recover`() = runBlocking {
        var stalled = false
        val collector = collector(timeoutMillis = 100, read = {
            if (stalled) suspendCancellableCoroutine { }
            else listOf(PowerMonitorCounter(10, 800))
        })
        assertEquals(PowerMonitorStatus.AVAILABLE, collector.readWithStatus().discovery.status)
        stalled = true
        val timeout = collector.readWithStatus()
        assertEquals(PowerMonitorStatus.READ_TIMEOUT, timeout.discovery.status)
        assertEquals(listOf(rail), timeout.discovery.channels)
        assertEquals(800L, timeout.discovery.lastDataElapsedMillis)
        assertNull(timeout.batch)
        stalled = false
        assertEquals(10L, collector.read()?.samples?.single()?.energyMicroJoules)
    }

    private fun CoroutineScope.collector(
        timeoutMillis: Long = 1_500,
        elapsedNow: () -> Long = { 1_000 },
        discover: suspend () -> List<PowerMonitorChannel> = { listOf(rail) },
        read: suspend () -> List<PowerMonitorCounter?> = { error("Unexpected sample") },
    ): PowerMonitorCollector<PowerMonitorChannel> {
        val platform = object : PowerMonitorPlatform<PowerMonitorChannel> {
            override suspend fun discover() = discover.invoke()
            override fun channel(monitor: PowerMonitorChannel) = monitor
            override suspend fun read(monitors: List<PowerMonitorChannel>) = read.invoke()
        }
        return PowerMonitorCollector(platform, this, elapsedNow, wallNow = { 10_000 }, timeoutMillis = timeoutMillis)
    }
}
