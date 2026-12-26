package codes.swistak.batterymonitor.ui.analysis

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.ScreenReport
import codes.swistak.batterymonitor.analysis.ScreenSegment
import codes.swistak.batterymonitor.analysis.ScreenTotals
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.testsupport.ComposeTestActivity
import codes.swistak.batterymonitor.testsupport.awaitCondition
import codes.swistak.batterymonitor.testsupport.clickSemantics
import codes.swistak.batterymonitor.testsupport.composeWindowNodes
import codes.swistak.batterymonitor.testsupport.runOnMain
import codes.swistak.batterymonitor.ui.theme.AppBatteryTheme
import org.junit.Test

class LiveAnalysisInstrumentedTest {
    @Test
    fun switchingFromAppsToLiveKeepsThePeriodAndDeviceSummaryOnPhonesAndTablets() {
        val screen = ScreenReport(
            on = ScreenTotals(120_000, 2.0),
            off = ScreenTotals(60_000, 1.0),
            segments = listOf(
                ScreenSegment(0, 120_000, on = true, plugged = false, startLevel = 83, endLevel = 81),
                ScreenSegment(120_000, 180_000, on = false, plugged = false, startLevel = 81, endLevel = 80),
            ),
            partial = false,
            startLevel = 83,
            endLevel = 80,
        )
        val report = AnalysisData(
            HistoryRangeState(0, 180_000), "session", screen, emptyList(), null, emptyList(),
            recording = true, access = true, source = null, partial = false,
        )
        for (wide in listOf(false, true)) checkLiveSummary(report, wide)
    }

    @Composable
    private fun TestAnalysis(report: AnalysisData, wide: Boolean) {
        var mode by remember { mutableIntStateOf(R.string.analysis_apps) }
        AnalysisContent(
            report, wide, mode,
            tabs = { AnalysisTabs(mode) { mode = it } },
            onHistory = { _, _, _ -> },
            appSort = AppSort.TIME,
            onSort = {},
            saving = false,
            activate = {},
            header = { Text(stringResource(R.string.analysis_session)) },
        )
    }

    private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun checkLiveSummary(report: AnalysisData, wide: Boolean) {
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            lateinit var summary: List<String>
            lateinit var cpu: List<String>
            lateinit var live: String
            scenario.onActivity { activity ->
                summary = listOf(
                    activity.getString(R.string.analysis_session),
                    activity.getString(R.string.analysis_drop),
                    activity.getString(R.string.analysis_on),
                    activity.getString(R.string.analysis_off),
                )
                cpu = listOf(
                    activity.getString(R.string.analysis_cpu_reading),
                    activity.getString(R.string.analysis_cpu_access),
                    activity.getString(R.string.analysis_cpu_total),
                )
                live = activity.getString(R.string.analysis_live)
                activity.setContent {
                    BoxWithConstraints {
                        val width = if (wide) 960 else 360
                        val height = if (wide) 600 else 760
                        val scale = minOf(
                            constraints.maxWidth.toFloat() / width,
                            constraints.maxHeight.toFloat() / height,
                        )
                        CompositionLocalProvider(LocalDensity provides Density(scale)) {
                            AppBatteryTheme {
                                Box(Modifier.size(width.dp, height.dp)) { TestAnalysis(report, wide) }
                            }
                        }
                    }
                }
            }
            awaitCondition({ "Missing device summary or live tab before switching, wide=$wide" }) {
                runOnMain {
                    val nodes = composeWindowNodes()
                    if (!nodes.flatMap { it.labels() }.containsAll(summary)) return@runOnMain false
                    val tab = nodes.firstOrNull {
                        it.config.contains(SemanticsActions.OnClick) && live in it.labels()
                    } ?: return@runOnMain false
                    tab.clickSemantics()
                    true
                }
            }
            awaitCondition({ "Live processes did not retain the device summary, wide=$wide" }) {
                runOnMain {
                    val labels = composeWindowNodes().flatMap { it.labels() }
                    labels.containsAll(summary) && cpu.any { it in labels }
                }
            }
        }
    }
}
