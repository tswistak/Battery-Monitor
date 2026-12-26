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
package codes.swistak.batterymonitor.ui.history

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.logs.HistoryRangeState
import codes.swistak.batterymonitor.logs.HistorySelection
import codes.swistak.batterymonitor.logs.savedHistorySelection
import codes.swistak.batterymonitor.logs.savedName
import codes.swistak.batterymonitor.ui.analysis.AnalysisRoute
import codes.swistak.batterymonitor.ui.theme.AppBatteryTheme

internal data class FullscreenChartRequest(val metric: HistorySelection, val range: HistoryRangeState)

internal fun fullscreenChartRequest(metric: String?, start: Long, end: Long): FullscreenChartRequest? {
    val selected = savedHistorySelection(metric) ?: return null
    if (start !in 0..<end) return null
    return FullscreenChartRequest(selected, HistoryRangeState(start, end))
}

class FullscreenChartActivity : AppCompatActivity() {
    private lateinit var viewModel: FullscreenChartViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.bi_compose_theme)
        super.onCreate(savedInstanceState)
        val request = fullscreenChartRequest(
            intent.getStringExtra(EXTRA_METRIC),
            intent.getLongExtra(EXTRA_START, -1),
            intent.getLongExtra(EXTRA_END, -1),
        )
        if (request == null) {
            finish()
            return
        }
        enableEdgeToEdge()
        hideStatusBar()
        if (!isInMultiWindowMode) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        viewModel = ViewModelProvider(this)[FullscreenChartViewModel::class.java]
        viewModel.initialize(
            request.metric,
            request.range,
            intent.getStringExtra(EXTRA_LABEL) ?: "custom",
            savedInstanceState?.getBundle("chart_state"),
        )
        setContent { AppBatteryTheme { ChartContent() } }
    }

    @Composable
    private fun ChartContent() {
        val state by viewModel.state.collectAsStateWithLifecycle()
        HistoryChangeEffect(viewModel::historyChanged, viewModel::historyChanged)
        var activity by rememberSaveable { mutableStateOf(intent.extras ?: Bundle()) }
        var start by rememberSaveable { mutableLongStateOf(0) }
        var end by rememberSaveable { mutableLongStateOf(0) }
        fun showActivity(filter: HistoryActivityFilter?) {
            activity = Bundle().apply { writeActivity(filter) }
        }
        if (start < end) {
            BackHandler { end = 0 }
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { end = 0 }) {
                            Icon(painterResource(R.drawable.ui_back), stringResource(R.string.nav_up))
                        }
                        Text(stringResource(R.string.nav_analysis), style = MaterialTheme.typography.titleLarge)
                    }
                    AnalysisRoute(
                        initialRange = HistoryRangeState(start, end),
                        onHistory = { range, app, user ->
                            if (range.start != start || range.end != end) viewModel.range(range, "custom")
                            showActivity(HistoryActivityFilter(app, user))
                            end = 0
                        },
                    )
                }
            }
        } else state?.let {
            FullscreenChartScreen(
                state = it,
                onMetric = viewModel::metric,
                onComparison = viewModel::comparison,
                onRange = viewModel::range,
                onViewport = viewModel::viewport,
                onScale = viewModel::scale,
                onStyle = viewModel::style,
                onValueScale = viewModel::valueScale,
                onSelect = viewModel::select,
                onRetry = viewModel::refresh,
                onBack = ::finish,
                onViewportObserved = viewModel::observeViewport,
                activity = activity.readActivity(),
                onActivity = ::showActivity,
                onAnalyze = { range ->
                    start = range.start
                    end = range.end
                },
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar()
    }

    private fun hideStatusBar() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.statusBars())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::viewModel.isInitialized) outState.putBundle("chart_state", viewModel.save())
        super.onSaveInstanceState(outState)
    }

    companion object {
        private const val EXTRA_METRIC = "chart.metric"
        private const val EXTRA_START = "chart.start"
        private const val EXTRA_END = "chart.end"
        private const val EXTRA_LABEL = "chart.label"

        internal fun intent(
            context: Context,
            metric: HistorySelection,
            range: HistoryRangeState,
            label: String,
            activity: HistoryActivityFilter? = null,
        ) = Intent(context, FullscreenChartActivity::class.java).putExtra(
            EXTRA_METRIC,
            metric.savedName(),
        ).putExtra(EXTRA_START, range.start).putExtra(EXTRA_END, range.end)
            .putExtra(EXTRA_LABEL, label)
            .putExtras(Bundle().apply { writeActivity(activity) })
    }
}
