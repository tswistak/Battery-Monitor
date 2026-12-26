/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.analysis

import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.AnalysisEnergy
import codes.swistak.batterymonitor.analysis.AppInterval
import codes.swistak.batterymonitor.analysis.AppUsage
import codes.swistak.batterymonitor.analysis.EnergyReport
import codes.swistak.batterymonitor.analysis.NamedUsage
import codes.swistak.batterymonitor.analysis.PowerReport
import codes.swistak.batterymonitor.analysis.ScreenReport
import codes.swistak.batterymonitor.analysis.UidPower
import codes.swistak.batterymonitor.analysis.usageRows
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.monitoring.ScreenUsageRecorder
import codes.swistak.batterymonitor.testsupport.ComposeTestActivity
import codes.swistak.batterymonitor.testsupport.awaitCondition
import codes.swistak.batterymonitor.testsupport.clickSemantics
import codes.swistak.batterymonitor.testsupport.composeWindowNodes
import codes.swistak.batterymonitor.testsupport.runOnMain
import codes.swistak.batterymonitor.ui.theme.AppBatteryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AnalysisNavigationInstrumentedTest {
    @Test
    fun openSystemShowsNewlyStoredEstimatesWithoutTakingAnotherReading() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(target.cacheDir, "analysis-${System.nanoTime()}").apply { mkdirs() }
        try {
            ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
                lateinit var context: ContextWrapper
                scenario.onActivity { activity ->
                    context = object : ContextWrapper(activity) {
                        override fun getNoBackupFilesDir(): File = directory
                    }
                    activity.setContent {
                        CompositionLocalProvider(LocalContext provides context) {
                            AppBatteryTheme {
                                AnalysisRoute(null, onHistory = { _, _, _ -> }, initialLabel = "1h")
                            }
                        }
                    }
                }
                click(context.getString(R.string.analysis_system))
                // Only the isolated database receives these synthetic readings. No privileged setup is needed.
                check(AppUsage.setEnabled(context, true))
                val start = AppUsage.consentEpoch(context)
                fun sample(total: Double) = PowerReport(1, "ADB", total, emptyMap(), mapOf("cpu" to total))
                AnalysisEnergy.collect(context, start) { sample(1.0) }
                AnalysisEnergy.collect(context, start + 1) { sample(24.0) }
                context.sendBroadcast(
                    Intent(ScreenUsageRecorder.ACTION_ANALYSIS_CHANGED).setPackage(context.packageName),
                )
                awaitCondition({ "System did not display the new interval while open" }) {
                    runOnMain {
                        composeWindowNodes().any { node ->
                            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "23 mAh" }
                        }
                    }
                }
                assertEquals(start + 1, AnalysisEnergy.status(context)?.time)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun componentSharesUseTheAndroidTotalAndOnlyMeasuredTimesAppear() {
        val energy = EnergyReport(
            "ADB", 0, 7_200_000, 7_200_000, false, 80.0, emptyMap(),
            mapOf("screen" to 20.0, "cpu" to 12.0), null, durationsMillis = mapOf("screen" to 4_320_000L),
        )
        val report = AnalysisData(
            HistoryRangeState(energy.start, energy.end), "custom", ScreenReport(), emptyList(), energy, emptyList(),
            recording = true, access = true, source = null, partial = false,
        )
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            lateinit var screen: List<String>
            lateinit var processor: List<String>
            scenario.onActivity { activity ->
                activity.setContent {
                    AppBatteryTheme {
                        screen = listOf(analysisDuration(4_320_000L), mah(20.0), points(25.0))
                        processor = listOf(mah(12.0), points(15.0))
                        SystemSummary(report, false) {}
                    }
                }
            }
            awaitCondition({ "Expected a time for the screen only and a share for both components" }) {
                runOnMain {
                    val rows = composeWindowNodes().mapNotNull { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }?.drop(1)
                    }
                    rows.isNotEmpty() && screen in rows && processor in rows
                }
            }
        }
    }

    @Test
    fun listShowsTimeEnergyAndBatteryDropAndDistinguishesZeroFromMissingData() {
        val intervals = listOf(AppInterval(0, 5_000, "example.maps", 10502))
        val row = usageRows(intervals, emptyMap(), mapOf(intervals.single() to 0.0)) { emptyList() }.single()
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    AppBatteryTheme {
                        Column {
                            AppEntry(
                                NamedUsage(row, "Maps"),
                                AppSort.TIME,
                                5000.0,
                                highlighted = false,
                                first = true,
                                last = false,
                            ) {}
                            val measured = row.copy(power = UidPower(2.0))
                            AppEntry(
                                NamedUsage(measured, "Mail"),
                                AppSort.TIME,
                                5000.0,
                                highlighted = false,
                                first = false,
                                last = false,
                            ) {}
                            AppEntry(
                                NamedUsage(measured.copy(deviceDrain = null), "Reader"),
                                AppSort.TIME,
                                5000.0,
                                highlighted = false,
                                first = false,
                                last = true,
                            ) {}
                        }
                    }
                }
            }
            val names = setOf("Maps", "Mail", "Reader")
            fun visibleMetrics() = runOnMain {
                composeWindowNodes().mapNotNull { node ->
                    val text = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
                    text.takeIf { it.firstOrNull() in names }?.let { it.first() to it.drop(1) }
                }.toMap()
            }
            awaitCondition({ "Missing app rows" }) { visibleMetrics().keys == names }
            val rows = visibleMetrics()
            val (time, energy, drain) = rows.getValue("Mail")
            assertTrue(time.any(Char::isDigit))
            assertTrue(energy.any(Char::isDigit))
            assertTrue(drain.any { it.digitToIntOrNull() == 0 })
            fun measurements(name: String) = rows.getValue(name).map { value -> value.takeIf { it.any(Char::isDigit) } }
            assertEquals(listOf(time, null, drain), measurements("Maps"))
            assertEquals(listOf(time, energy, null), measurements("Reader"))
        }
    }

    @Test
    fun sortMenuChangesRowOrderAndPrimaryValueWithAndWithoutAndroidEnergy() {
        val maps = AppInterval(0, 5_000, "example.maps", 10502)
        val mail = AppInterval(5_000, 15_000, "example.mail", 10503)
        val drops = mapOf(maps to 3.0, mail to 1.0)
        for (energy in listOf(emptyMap(), mapOf(10502 to UidPower(2.0), 10503 to UidPower(4.0)))) {
            val rows = usageRows(listOf(maps, mail), energy, drops) { emptyList() }
            val report = AnalysisData(
                HistoryRangeState(0, 15_000), "custom", ScreenReport(),
                rows.map { NamedUsage(it, if (it.uid == 10502) "Maps" else "Mail") }, null, emptyList(),
                recording = true, access = true, source = null, partial = false,
            )
            ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
                lateinit var menu: String
                lateinit var drain: String
                lateinit var power: String
                scenario.onActivity { activity ->
                    menu = activity.getString(R.string.analysis_sort)
                    drain = activity.getString(R.string.analysis_sort_drain) +
                        " (" + activity.getString(R.string.percent_symbol) + ")"
                    power = activity.getString(R.string.analysis_energy) + " (mAh)"
                    activity.setContent {
                        AppBatteryTheme {
                            var sort by rememberSaveable { mutableStateOf(AppSort.TIME) }
                            AnalysisContent(
                                report, true, R.string.analysis_apps, tabs = {}, onHistory = { _, _, _ -> },
                                appSort = sort, onSort = { sort = it }, saving = false, activate = {}, header = {},
                            )
                        }
                    }
                }
                checkLeadingRow("Mail", null)
                click(menu)
                click(drain)
                checkLeadingRow("Maps", "%")
                if (energy.isNotEmpty()) {
                    click(menu)
                    click(power)
                    checkLeadingRow("Mail", "mAh")
                }
            }
        }
    }

    private fun checkLeadingRow(name: String, unit: String?) {
        awaitCondition({ "Expected $name first with primary unit $unit" }) {
            runOnMain {
                val rows = composeWindowNodes().sortedBy { it.boundsInWindow.top }.mapNotNull { node ->
                    val text = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
                    text.takeIf { it.firstOrNull() in listOf("Mail", "Maps") && it.size == 4 }
                }
                rows.size == 2 && rows.first().first() == name && (unit == null || unit in rows.first()[1]) &&
                    rows.all { row -> row.any { '%' in it } && row.any { it.endsWith("mAh") } }
            }
        }
    }

    @Test
    fun phoneSheetKeepsProfileAndPeriod() = checkHistoryLink(false)

    @Test
    fun tabletDetailsKeepProfileAndPeriod() = checkHistoryLink(true)

    private fun checkHistoryLink(wide: Boolean) {
        val period = HistoryRangeState(10, 350_000)
        val interval = AppInterval(100, 5_000, "example.map", null, 12)
        val row = usageRows(listOf(interval), emptyMap()) { emptyList() }.single()
        val report = AnalysisData(
            period, "custom", ScreenReport(), listOf(NamedUsage(row, "Maps")), null, emptyList(),
            recording = true, access = true, source = "Android", partial = false,
        )
        var opened: Triple<HistoryRangeState, String?, Int?>? = null
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            var link = ""
            scenario.onActivity { activity ->
                link = activity.getString(R.string.analysis_history)
                activity.setContent {
                    AppBatteryTheme {
                        AnalysisContent(
                            report,
                            wide,
                            R.string.analysis_apps,
                            tabs = {},
                            onHistory = { range, app, user -> opened = Triple(range, app, user) },
                            appSort = AppSort.TIME,
                            onSort = { error("Only one metric available") },
                            saving = false,
                            activate = { error("Unexpected activation") },
                            header = {},
                        )
                    }
                }
            }
            click("Maps")
            click(link, exact = true)
            assertEquals(Triple(period, "example.map", 12), opened)
        }
    }

    private fun click(label: String, exact: Boolean = false) {
        awaitCondition({ "Missing action for $label" }) {
            runOnMain {
                val node = composeWindowNodes().firstOrNull {
                    val text = it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { item -> item.text }
                    it.config.contains(SemanticsActions.OnClick) && label in text && (!exact || text.size == 1)
                }
                node?.clickSemantics()
                node != null
            }
        }
    }
}
