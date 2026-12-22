/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program. If not, see <https://www.gnu.org/licenses/>.
*/
package codes.swistak.batterymonitor.ui.diagnostics

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.Predictor
import codes.swistak.batterymonitor.monitoring.PredictorStoredState
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorDiscovery
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorSample
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorStatus
import codes.swistak.batterymonitor.monitoring.presentation.MonitoringSnapshot
import codes.swistak.batterymonitor.testsupport.ComposeTestActivity
import codes.swistak.batterymonitor.testsupport.awaitCondition
import codes.swistak.batterymonitor.testsupport.composeNodes
import codes.swistak.batterymonitor.ui.theme.AppBatteryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import codes.swistak.batterymonitor.testsupport.runOnMain as main

class DiagnosticsScrollInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var activity: ComposeTestActivity

    @Test
    fun batteryStartsAtTopWhenReadingsArriveAndKeepsManualScrollOnReturn() {
        var state by mutableStateOf(DiagnosticsState(loading = true))
        var tab by mutableStateOf(DiagnosticsTab.BATTERY)
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            scenario.onActivity { testActivity ->
                activity = testActivity
                activity.setContent {
                    AppBatteryTheme {
                        Box(Modifier.height(400.dp)) {
                            DiagnosticsScreen(state, {}, {}, {}, {}, tab = tab)
                        }
                    }
                }
            }
            await { hasList() }
            assertTop()
            val basic = snapshot("Android", "basic").apply { chargeCounterUah = 1_000_000L }
            main { state = DiagnosticsState(basic = basic) }
            val counters = "${DiagnosticsTab.BATTERY.savedId}:0:${R.string.diag_section_counters}"
            await { indexOf(counters) >= 0 && !atBottom() }
            assertTop()

            main { list().config[SemanticsActions.ScrollToIndex].action!!.invoke(2) }
            await { scroll() > 0f }
            val before = scroll()
            main { tab = DiagnosticsTab.OVERVIEW }
            await { indexOf("operation") >= 0 }
            main { tab = DiagnosticsTab.BATTERY }
            await { indexOf(counters) >= 0 && scroll() > 0f }
            assertEquals(before, scroll(), 0.01f)
        }
    }

    @Test
    fun staged_raw_groups_keep_entry_at_top_but_preserve_a_readers_position() {
        val context = instrumentation.targetContext
        val scenario = ActivityScenario.launch(ComposeTestActivity::class.java)
        var tab by mutableStateOf(DiagnosticsTab.OVERVIEW)
        var visible by mutableStateOf(true)
        var stopped by mutableStateOf(false)
        var savedPredictor by mutableStateOf(SavedPredictorDiagnostics())
        var state by mutableStateOf(DiagnosticsState(rawLoading = true))
        val monitor = MonitoringSnapshot.fromBundle(BatteryInfo().toBundle()).copy(
            predictorData = PredictorStoredState(mapOf(Predictor.KEY_AVERAGE[0] to 864000f), 2),
        )
        scenario.use { scenario ->
            scenario.onActivity { activity = it }
            main {
                activity.setContent {
                    AppBatteryTheme {
                        val savedScreens = rememberSaveableStateHolder()
                        if (visible) savedScreens.SaveableStateProvider("diagnostics") {
                            // Keep the other tab scrollable even in a tall tablet window.
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(400.dp),
                            ) {
                                DiagnosticsScreen(
                                    state,
                                    {},
                                    {},
                                    {},
                                    {},
                                    { tab = it },
                                    monitor = monitor,
                                    tab = tab,
                                    savedPredictor = savedPredictor,
                                    monitoringStopped = stopped,
                                )
                            }
                        }
                    }
                }
            }
            instrumentation.waitForIdleSync()
            main { tab = DiagnosticsTab.RAW }
            await { indexOf("raw:${R.string.device_data_predictor}:header") >= 0 }
            assertTop()
            main { state = state.copy(basic = snapshot("Android", "basic")) }
            await { indexOf("raw:${R.string.diag_section_service}:basic_0") >= 0 }
            assertTop()
            main { state = state.copy(appRaw = snapshot("App UID", "app")) }
            await { indexOf("raw:${R.string.diag_section_service}:app_0") >= 0 }
            assertTop()
            main { state = state.copy(advanced = snapshot("root", "root"), rawLoading = false) }
            await { indexOf("raw:${R.string.diag_section_service}:root_0") >= 0 }
            assertTop()
            val metadataHeader = indexOf("raw:${R.string.diag_section_metadata}:header")
            val metadataCurrent =
                indexOf("raw:${R.string.diag_section_metadata}:BATTERY_PROPERTY_CURRENT_NOW")
            assertEquals(metadataHeader + 1, metadataCurrent)
            for ((offset, prefix) in listOf("basic", "app", "root").withIndex()) {
                assertEquals(
                    metadataCurrent + offset + 1,
                    indexOf("raw:${R.string.diag_section_metadata}:$prefix/metadata"),
                )
            }

            main { assertTrue(list().config[SemanticsActions.ScrollToIndex].action!!.invoke(30)) }
            await { scroll() >= 30f }
            val before = scroll()
            main { state = state.copy(basic = snapshot("Android", "basic", "updated")) }
            instrumentation.waitForIdleSync()
            await { texts().any { it.contains("updated") } }
            assertEquals(before, scroll(), 0.01f)
            main { visible = false }
            await { !hasList() }
            main { visible = true }
            await { indexOf("raw:${R.string.diag_section_service}:basic_0") >= 0 }
            assertEquals(before, scroll(), 0.01f)
            await { indexOf("raw:${R.string.device_data_predictor}:header") >= 0 }
            main {
                assertTrue(list().config[SemanticsActions.ScrollBy].action!!.invoke(0f, 100_000f))
            }
            await { atBottom() && scroll() > before }
            val bottomBefore = scroll()
            assertTrue(bottomBefore > before)
            main { visible = false }
            await { !hasList() }
            main { visible = true }
            await { indexOf("raw:${R.string.device_data_predictor}:header") >= 0 }
            assertEquals(bottomBefore, scroll(), 0.01f)
            main {
                visible = false
                stopped = true
                savedPredictor = SavedPredictorDiagnostics(loading = true)
            }
            await { !hasList() }
            main { visible = true }
            await { texts().contains(context.getString(R.string.diag_raw)) }
            main {
                assertFalse(nodes().any { it.config.contains(SemanticsActions.ScrollToIndex) })
            }
            main {
                savedPredictor = SavedPredictorDiagnostics(
                    data = monitor.predictorData,
                    checkedAtMillis = 2_000,
                )
            }
            await { indexOf("raw:${R.string.device_data_predictor}:header") >= 0 }
            assertEquals(bottomBefore, scroll(), 0.01f)
            main { savedPredictor = savedPredictor.copy(loading = true) }
            instrumentation.waitForIdleSync()
            assertEquals(bottomBefore, scroll(), 0.01f)
            main { savedPredictor = savedPredictor.copy(loading = false) }
            main { tab = DiagnosticsTab.BATTERY }
            await { indexOf("1:0:${R.string.diag_section_counters}") >= 0 }
            main { list().config[SemanticsActions.ScrollToIndex].action!!.invoke(2) }
            await { scroll() > 0f }
            main { tab = DiagnosticsTab.RAW }
            await { indexOf("raw:${R.string.diag_section_service}:basic_0") >= 0 }
            assertTop()
            main { tab = DiagnosticsTab.OVERVIEW }
            instrumentation.waitForIdleSync()
            main { tab = DiagnosticsTab.RAW }
            assertTop()
        }
    }

    @Test
    fun componentStatusStaysOffBatteryAndFallsBackToAppOperationWhenComponentsDisappears() {
        var tab by mutableStateOf(DiagnosticsTab.BATTERY)
        var state by mutableStateOf(
            DiagnosticsState(
                powerProfileResourcePresent = true,
                componentMonitor = ComponentMonitorState(
                    discovery = PowerMonitorDiscovery(status = PowerMonitorStatus.UNSUPPORTED),
                ),
            ),
        )
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            scenario.onActivity { testActivity ->
                activity = testActivity
                activity.setContent {
                    AppBatteryTheme {
                        DiagnosticsScreen(state, {}, {}, {}, {}, onTab = { tab = it }, tab = tab)
                    }
                }
            }
            await { hasList() }
            assertEquals(-1, indexOf("monitor:discovery"))
            main { tab = DiagnosticsTab.COMPONENTS }
            val unsupported = instrumentation.targetContext.getString(PowerMonitorStatus.UNSUPPORTED.label)
            await { indexOf("components:public") >= 0 && unsupported in texts() }
            main {
                state = DiagnosticsState(
                    componentMonitor = ComponentMonitorState().withDiscovery(
                        PowerMonitorDiscovery(available = true, status = PowerMonitorStatus.EMPTY),
                    ),
                )
            }
            await { tab == DiagnosticsTab.DEFAULT && hasList() && indexOf("components:public") < 0 }
            assertEquals(-1, indexOf("monitor:discovery"))
            main { tab = DiagnosticsTab.OVERVIEW }
            val status = instrumentation.targetContext.getString(PowerMonitorStatus.EMPTY.label)
            await { indexOf("monitor:discovery") >= 0 && texts().any { status in it } }
            main { tab = DiagnosticsTab.RAW }
            await { indexOf("raw:${R.string.diag_component_energy}:PowerMonitor/status") >= 0 }
            await { texts().contains(PowerMonitorStatus.EMPTY.name) }
        }
    }

    @Test
    fun raw_search_exposes_original_power_monitor_values_and_source_timestamps() {
        val rail = PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "Fixture rail")
        val subsystem = PowerMonitorChannel(PowerMonitorChannel.TYPE_CONSUMER, "Fixture subsystem")
        val channels = listOf(rail, subsystem)
        val state = DiagnosticsState(
            basic = snapshot("Android", "other"),
            componentMonitor = ComponentMonitorState(
                channels = channels,
                rawBatch = PowerMonitorBatch.fromRaw(
                    listOf(
                        PowerMonitorSample(rail, 0, 8_941),
                        PowerMonitorSample(subsystem, -1, 8_499),
                    ),
                    collectedElapsedMillis = 10_000,
                    collectedTimeMillis = 1_700_000_000_000,
                    channels = channels,
                ),
            ),
        )
        var tab by mutableStateOf(DiagnosticsTab.OVERVIEW)
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            scenario.onActivity { testActivity ->
                activity = testActivity
                activity.setContent {
                    AppBatteryTheme {
                        DiagnosticsScreen(state, {}, {}, {}, {}, onTab = { tab = it }, tab = tab)
                    }
                }
            }
            main { tab = DiagnosticsTab.RAW }
            val unrelatedKey = "raw:${R.string.diag_section_service}:other_0"
            val railEnergy = "PowerMonitor/rail/Fixture rail/energy_uj"
            val rawGroup = "raw:${R.string.diag_component_energy}"
            awaitCondition({ "Raw Diagnostics rows did not load" }) {
                indexOf(unrelatedKey) >= 0 && indexOf("$rawGroup:$railEnergy") >= 0
            }
            main {
                val search = nodes().first { it.config.contains(SemanticsActions.SetText) }
                assertTrue(
                    search.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("PowerMonitor")) == true,
                )
            }
            awaitCondition({ "Searching Raw did not retain only the matching monitor rows" }) {
                indexOf(unrelatedKey) < 0 && indexOf("$rawGroup:$railEnergy") >= 0
            }
            val readings = mapOf(
                railEnergy to "0",
                "PowerMonitor/rail/Fixture rail/timestamp_elapsed_ms" to "8941",
                "PowerMonitor/subsystem/Fixture subsystem/energy_uj" to "-1",
                "PowerMonitor/subsystem/Fixture subsystem/timestamp_elapsed_ms" to "8499",
            )
            for ((readingKey, readingValue) in readings) {
                val rowIndex = indexOf("$rawGroup:$readingKey")
                assertTrue("Missing filtered Raw reading $readingKey", rowIndex >= 0)
                main {
                    assertTrue(
                        list().config[SemanticsActions.ScrollToIndex].action?.invoke(
                            rowIndex,
                        ) == true,
                    )
                }
                awaitCondition({ "Expected Raw row $readingKey to expose $readingValue" }) {
                    main {
                        nodes().any { row ->
                            row.config.contains(SemanticsActions.OnClick) && row.rawRowTexts()
                                .let { readingKey in it && readingValue in it }
                        }
                    }
                }
            }
        }
    }

    private fun SemanticsNode.rawRowTexts(): List<String> = config.getOrNull(SemanticsProperties.Text).orEmpty()
        .map { it.text } + children.flatMap { it.rawRowTexts() }

    private fun snapshot(access: String, prefix: String, value: String = "original") = AdvancedBatterySnapshot().apply {
        accessMethod = access
        serviceLabels.addAll((0..49).map { "${prefix}_$it" })
        serviceValues.addAll(List(50) { value })
        sysfsLabels.add("$prefix/sysfs")
        sysfsValues.add(value)
        metadataLabels.add("BATTERY_PROPERTY_CURRENT_NOW")
        metadataValues.add(value)
        metadataLabels.add("$prefix/metadata")
        metadataValues.add(value)
    }

    private fun assertTop() {
        instrumentation.waitForIdleSync()
        await { scroll() == 0f }
        assertEquals(0f, scroll(), 0f)
    }

    private fun list() = nodes().first { it.config.contains(SemanticsActions.ScrollToIndex) }
    private fun indexOf(key: String): Int {
        var index = -1
        main {
            index =
                nodes().firstOrNull { it.config.contains(SemanticsProperties.IndexForKey) }?.config?.get(
                    SemanticsProperties.IndexForKey,
                )?.invoke(key) ?: -1
        }
        return index
    }

    private fun scroll(): Float {
        var value = -1f
        main {
            value =
                nodes().firstOrNull { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }?.config?.get(
                    SemanticsProperties.VerticalScrollAxisRange,
                )?.value?.invoke() ?: -1f
        }
        return value
    }

    private fun hasList(): Boolean {
        var present = false
        main { present = nodes().any { it.config.contains(SemanticsActions.ScrollToIndex) } }
        return present
    }

    private fun atBottom(): Boolean {
        var bottom = false
        main {
            val range = list().config[SemanticsProperties.VerticalScrollAxisRange]
            bottom = range.value() >= range.maxValue()
        }
        return bottom
    }

    private fun texts(): List<String> {
        var values = emptyList<String>()
        main {
            values = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .map { it.text }
        }
        return values
    }

    private fun nodes(): List<SemanticsNode> = composeNodes(activity.window.decorView)

    private fun await(ready: () -> Boolean) =
        awaitCondition({ "Diagnostics did not reach the expected staged scroll position" }, ready)
}
