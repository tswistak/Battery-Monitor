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

import android.app.Application
import android.os.Bundle
import codes.swistak.batterymonitor.diagnostics.DiagnosticsReport
import codes.swistak.batterymonitor.ui.diagnostics.ComponentMonitorState
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsFormat
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsProjectionCache
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsTab
import codes.swistak.batterymonitor.ui.diagnostics.FinePowerPermission
import codes.swistak.batterymonitor.ui.diagnostics.diagnosticReport
import codes.swistak.batterymonitor.ui.diagnostics.monitorReport
import codes.swistak.batterymonitor.ui.diagnostics.withDiscovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PowerMonitorReaderTest {
    @Test
    fun olderSystemsSkipTransportEvenIfShellPowerStatsExists() = runBlocking {
        for (api in listOf(26, 33, 34)) {
            val reader = PowerMonitorReader(api) { _, _ -> error("No provider or shell access expected") }
            assertEquals(PowerMonitorStatus.UNSUPPORTED, reader.discover(retry = true).status)
            assertNull(reader.read())
        }
    }

    @Test
    fun missingOrBrokenProviderCannotImpersonateAnEmptyFrameworkCallback() = runBlocking {
        val missing = PowerMonitorReader(35) { _, _ -> null }
        val invalid = PowerMonitorReader(35) { _, _ -> Bundle() }
        val failed = PowerMonitorReader(35) { _, _ -> throw SecurityException("private identifier") }
        for (reader in listOf(missing, failed, invalid)) {
            val state = ComponentMonitorState().withDiscovery(reader.discover())
            assertEquals(PowerMonitorStatus.PROVIDER_FAILED, state.discovery.status)
            assertFalse(state.monitorReport(100).contains("private identifier"))
            assertFalse(state.monitorReport(100).contains("returned_count"))
            assertNull(reader.read())
        }
    }

    @Test
    fun providerCancellationReachesCaller() {
        val reader = PowerMonitorReader(35) { _, _ -> throw CancellationException() }
        assertThrows(CancellationException::class.java) { runBlocking { reader.discover() } }
    }

    @Test
    fun stalledTransportBoundsAllReadersAndDropsExpiredRequestsUntilBinderReturns() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val stalled = PowerMonitorReader(35) { _, _ ->
            calls.incrementAndGet()
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
            PowerMonitorReadResult(PowerMonitorDiscovery(status = PowerMonitorStatus.EMPTY)).toBundle()
        }
        val other = PowerMonitorReader(35) { method, retry ->
            calls.incrementAndGet()
            assertEquals(POWER_MONITOR_DISCOVER, method)
            assertTrue(retry)
            PowerMonitorReadResult(PowerMonitorDiscovery(status = PowerMonitorStatus.AVAILABLE)).toBundle()
        }
        withTimeout(8.seconds) {
            try {
                val read = async { stalled.readWithStatus() }
                entered.await()
                val leaving = async(start = CoroutineStart.UNDISPATCHED) { other.discover() }
                leaving.cancelAndJoin()
                val discovery = async { other.discover(retry = true) }
                assertEquals(PowerMonitorStatus.TIMEOUT, discovery.await().status)
                assertEquals(PowerMonitorStatus.READ_TIMEOUT, read.await().discovery.status)
                assertEquals(1, calls.get())
            } finally {
                release.countDown()
            }
            assertEquals(PowerMonitorStatus.AVAILABLE, other.discover(retry = true).status)
            assertEquals(2, calls.get())
        }
    }

    @Test
    fun timeoutKeepsPreviousChannelCountsDistinctInBothExports() {
        val previous = PowerMonitorDiscovery(available = true, typeCounts = mapOf(1 to 2))
        val state = ComponentMonitorState().withDiscovery(previous)
            .withDiscovery(PowerMonitorDiscovery(status = PowerMonitorStatus.READ_TIMEOUT))
        val captured = DiagnosticsReport.capture(
            RuntimeEnvironment.getApplication(),
            null,
            DiagnosticsReport.ShizukuStatus.NOT_RUNNING,
        ).withPowerMonitorReport(state.monitorReport(100))
        for (includeRaw in listOf(false, true)) {
            val report = DiagnosticsReport.create(captured, includeOemRaw = includeRaw)
            assertTrue("PowerMonitor/status: READ_TIMEOUT" in report)
            assertTrue("PowerMonitor/previous/returned_count: 2" in report)
            assertFalse("PowerMonitor/returned_count:" in report)
        }
    }

    @Test
    fun discoveryWithoutFineGrantOrOtherSourcesSurvivesTransportAndBothReportModes() = runBlocking {
        val empty = PowerMonitorDiscovery(available = true, status = PowerMonitorStatus.EMPTY, detectionMillis = 21)
        val reader = PowerMonitorReader(35) { method, retry ->
            assertEquals(POWER_MONITOR_DISCOVER, method)
            assertTrue(retry)
            PowerMonitorReadResult(empty).toBundle()
        }
        val state = ComponentMonitorState(finePermission = FinePowerPermission.NOT_GRANTED)
            .withDiscovery(reader.discover(retry = true))
        assertEquals(empty, state.discovery)
        val groups = DiagnosticsProjectionCache().groups(
            emptyList(),
            DiagnosticsFormat(1, false, Locale.US),
            DiagnosticsTab.RAW,
            componentMonitor = state,
        )
        val raw = diagnosticReport(groups, Int::toString, includeRaw = true)
        for (report in listOf(state.monitorReport(100), raw)) {
            assertTrue("PowerMonitor/status: EMPTY" in report)
            assertTrue("PowerMonitor/detection_ms: 21" in report)
            assertTrue("PowerMonitor/returned_count: 0" in report)
            assertTrue("PowerMonitor/supported_count: 0" in report)
            assertTrue("PowerMonitor/fine_permission: NOT_GRANTED" in report)
            assertFalse("HAL" in report)
        }
    }

    @Test
    fun invalidRawBatchAndLastValidDataAgeSurviveProviderRoundTripAndOutage() = runBlocking {
        val rail = PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "CPU", "duplicate")
        val discovery = PowerMonitorDiscovery(
            channels = listOf(rail),
            available = true,
            status = PowerMonitorStatus.READ_FAILED,
            typeCounts = mapOf(rail.type to 1, 7 to 2),
            detectionMillis = 0,
            lastDataElapsedMillis = 750,
        )
        val batch = PowerMonitorBatch.fromRaw(listOf(PowerMonitorSample(rail, -1, 800)), 900, 2_000, listOf(rail))
        val data = PowerMonitorReadResult(discovery, batch)
        val reader = PowerMonitorReader(35) { method, _ ->
            assertEquals(POWER_MONITOR_READ, method)
            data.toBundle()
        }
        assertEquals(data, reader.readWithStatus())
        assertEquals(batch, reader.read())
        val state = ComponentMonitorState(rawBatch = batch).withDiscovery(discovery)
        val report = state.monitorReport(1_000)
        assertTrue("returned_count: 3" in report)
        assertTrue("supported_count: 1" in report)
        assertTrue("unsupported_type_7_count: 2" in report)
        assertTrue("rail_count: 1" in report)
        assertTrue("consumer_count: 0" in report)
        assertTrue("last_data_age_ms: 250" in report)
        val failed = state.withDiscovery(PowerMonitorDiscovery(status = PowerMonitorStatus.PROVIDER_FAILED))
        assertEquals(batch, failed.rawBatch)
        assertTrue(failed.rawReadFailed && failed.failed)
        assertTrue("previous/returned_count: 3" in failed.monitorReport(1_500))
        assertTrue("last_data_age_ms: 750" in failed.monitorReport(1_500))
    }
}
