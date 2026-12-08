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
package codes.swistak.batterymonitor.ui.diagnostics

import android.app.Application
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import codes.swistak.batterymonitor.diagnostics.PowerProfileRawValue
import codes.swistak.batterymonitor.diagnostics.PowerProfileSource
import codes.swistak.batterymonitor.diagnostics.SystemPowerProfileCache
import codes.swistak.batterymonitor.diagnostics.SystemPowerProfileSnapshot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class PowerProfileDiagnosticsInstrumentedTest {
    @Test
    fun rawFirstSharesProfileAcrossTabsAndManualRefreshInvalidatesIt() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val application = instrumentation.targetContext.applicationContext as Application
        val reads = AtomicInteger()
        val cache = SystemPowerProfileCache(reader = {
            assertFalse(Looper.getMainLooper().isCurrentThread)
            val capacity = 4000.0 + reads.incrementAndGet()
            val raw = PowerProfileRawValue(
                "battery.capacity",
                null,
                capacity,
                PowerProfileSource.FRAMEWORK_RESOURCE,
            )
            SystemPowerProfileSnapshot(capacity, emptyList(), listOf(raw))
        })
        lateinit var model: DiagnosticsViewModel
        instrumentation.runOnMainSync {
            model = DiagnosticsViewModel(application, cache)
        }
        try {
            instrumentation.runOnMainSync {
                assertNull(model.state.value.powerProfile)
                model.setTab(DiagnosticsTab.RAW)
                model.setActive(true)
            }
            val initial = runBlocking {
                withTimeout(10_000.milliseconds) { model.state.first { it.powerProfile != null }.powerProfile }
            }
            assertEquals(4001.0, requireNotNull(initial?.nominalCapacityMah), 0.0)
            instrumentation.runOnMainSync {
                model.setTab(DiagnosticsTab.BATTERY)
                assertSame(initial, model.state.value.powerProfile)
                model.setTab(DiagnosticsTab.COMPONENTS)
                assertSame(initial, model.state.value.powerProfile)
                model.setTab(DiagnosticsTab.OVERVIEW)
                model.refresh()
                model.setTab(DiagnosticsTab.RAW)
            }
            val refreshed = runBlocking {
                withTimeout(10_000.milliseconds) {
                    model.state.first { it.powerProfile?.nominalCapacityMah == 4002.0 }.powerProfile
                }
            }
            assertEquals(4002.0, requireNotNull(refreshed?.raw?.single()?.value), 0.0)
            assertEquals(2, reads.get())
        } finally {
            instrumentation.runOnMainSync { model.setActive(false) }
        }
    }
}
