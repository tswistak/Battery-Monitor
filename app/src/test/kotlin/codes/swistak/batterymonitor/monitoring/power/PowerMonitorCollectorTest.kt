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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

class PowerMonitorCollectorTest {
    private val rail = PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "CPU")
    private val subsystem = PowerMonitorChannel(PowerMonitorChannel.TYPE_CONSUMER, "CPU")

    @Test
    fun `cumulative samples use their own elapsed timestamps and independent counter segments`() =
        runBlocking {
            var readings = listOf(PowerMonitorCounter(0, 100), null)
            val collector = PowerMonitorCollector(
                fixture(listOf(rail, subsystem)) { readings },
                this,
                elapsedNow = { 10_000 },
                wallNow = { 100_000 })
            val live = PowerMonitorBaseline()
            suspend fun read() = live.preview(requireNotNull(collector.read())).also(live::commit)

            assertEquals(listOf(rail, subsystem), collector.discover(false).channels)
            val first = read().single()
            assertEquals(rail, first.channel)
            assertEquals(0L, first.energyMicroJoules)
            assertEquals(90_100L, first.sourceTimeMillis)
            assertNull(first.averagePowerMilliwatts)
            assertTrue(read().isEmpty())

            readings =
                listOf(PowerMonitorCounter(240_000, 2_100), PowerMonitorCounter(120_000, 1_000))
            val (valid, independentlyAvailable) = read()
            assertEquals(first.segment, valid.segment)
            assertEquals(2_000L, valid.intervalMillis)
            assertEquals(120.0, requireNotNull(valid.averagePowerMilliwatts), 0.0)
            assertEquals(subsystem, independentlyAvailable.channel)
            assertNull(independentlyAvailable.intervalMillis)
            assertEquals(91_000L, independentlyAvailable.sourceTimeMillis)

            readings = listOf(PowerMonitorCounter(240_000, 4_100), null)
            assertEquals(0.0, requireNotNull(read().single().averagePowerMilliwatts), 0.0)
            readings = listOf(PowerMonitorCounter(100, 4_100), null)
            assertTrue(read().isEmpty())
            readings = listOf(PowerMonitorCounter(100, 4_150), null)
            val reset = read().single()
            assertNotEquals(first.segment, reset.segment)
            assertNull(reset.intervalMillis)
            readings = listOf(PowerMonitorCounter(101, 4_149), null)
            val backwards = read().single()
            assertNotEquals(reset.segment, backwards.segment)
            assertNull(backwards.intervalMillis)
        }

    @Test
    fun `late shared response survives cancellation without being delivered to the old caller`() =
        runBlocking {
            withTimeout(5_000.milliseconds) {
                val active = CompletableDeferred<Unit>()
                val callback = CompletableDeferred<List<PowerMonitorCounter?>>()
                var requests = 0
                val collector = PowerMonitorCollector(fixture(listOf(rail)) {
                    requests++
                    active.complete(Unit)
                    callback.await()
                }, this, elapsedNow = { 1_000 }, wallNow = { 100_000 })
                var oldCallerDelivered = false
                val old = async {
                    collector.read()
                    oldCallerDelivered = true
                }
                active.await()
                old.cancelAndJoin()
                val history =
                    async(start = CoroutineStart.UNDISPATCHED) { collector.read(reuseFreshMillis = 1_500) }
                callback.complete(listOf(PowerMonitorCounter(50, 900)))
                assertNotNull(history.await())
                assertFalse(oldCallerDelivered)
                assertEquals(1, requests)
                assertEquals(
                    50L,
                    collector.read(reuseFreshMillis = 1_500)?.samples?.single()?.energyMicroJoules
                )
                assertEquals(1, requests)
            }
        }

    @Test
    fun `successful rediscovery gives ambiguous monitors new identities and keeps unique ones`() =
        runBlocking {
            val collector = PowerMonitorCollector(fixture(listOf(rail, rail, subsystem)) {
                List(3) { PowerMonitorCounter(50, 100) }
            }, this, elapsedNow = { 1_000 }, wallNow = { 100_000 })
            val first = collector.discover(false)
            val cached = collector.discover(false)
            val rediscovered = collector.discover(true)
            assertEquals(first, cached)
            val ambiguous = first.channels.filter { it.type == rail.type }
            assertEquals(2, ambiguous.mapNotNull { it.discriminator }.distinct().size)
            assertTrue(ambiguous.intersect(rediscovered.channels.toSet()).isEmpty())
            assertEquals(subsystem, rediscovered.channels.single { it.type == subsystem.type })
        }

    @Test
    fun `failed reading retains discovered channels and can retry`() = runBlocking {
        var fail = true
        val collector = PowerMonitorCollector(fixture(listOf(rail)) {
            if (fail) throw IllegalStateException("fixture outage")
            listOf(PowerMonitorCounter(1, 1))
        }, this, elapsedNow = { 10 }, wallNow = { 100_000 })
        assertTrue(collector.discover(false).available)
        assertNull(collector.read())
        fail = false
        assertEquals(listOf(rail), collector.discover(true).channels)
        assertEquals(1L, collector.read()?.samples?.single()?.energyMicroJoules)
    }

    @Test
    fun `an empty discovery is successful without requesting measurements`() = runBlocking {
        val collector = PowerMonitorCollector(
            fixture(emptyList()) { error("No monitors to read") },
            this,
            elapsedNow = { 10 },
            wallNow = { 100_000 })
        val discovery = collector.discover(false)
        assertTrue(discovery.available)
        assertTrue(discovery.channels.isEmpty())
        assertTrue(requireNotNull(collector.read()).channels.isEmpty())
    }

    @Test
    fun `raw readings keep platform values that cannot enter history or a delta`() = runBlocking {
        val channels =
            listOf(rail, subsystem, rail.copy(name = "Future"), rail.copy(name = "Absent"))
        val collector = PowerMonitorCollector(fixture(channels) {
            listOf(
                PowerMonitorCounter(0, 0),
                PowerMonitorCounter(-1, 0),
                PowerMonitorCounter(50, 11),
                null
            )
        }, this, elapsedNow = { 10 }, wallNow = { 100_000 })
        val batch = requireNotNull(collector.read())
        assertEquals(channels, batch.channels)
        assertEquals(channels.take(3), batch.rawSamples.map { it.channel })
        assertEquals(listOf(0L, -1L, 50L), batch.rawSamples.map { it.energyMicroJoules })
        assertEquals(listOf(0L, 0L, 11L), batch.rawSamples.map { it.sourceElapsedMillis })
        assertEquals(listOf(batch.rawSamples.first()), batch.samples)
    }

    private fun fixture(
        channels: List<PowerMonitorChannel>, read: suspend () -> List<PowerMonitorCounter?>
    ): PowerMonitorPlatform<PowerMonitorChannel> =
        object : PowerMonitorPlatform<PowerMonitorChannel> {
            override suspend fun discover() = channels
            override fun channel(monitor: PowerMonitorChannel) = monitor
            override suspend fun read(monitors: List<PowerMonitorChannel>) = read()
        }
}
