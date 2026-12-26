package codes.swistak.batterymonitor.ui.current

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.analysis.ScreenReport
import codes.swistak.batterymonitor.analysis.ScreenTotals
import codes.swistak.batterymonitor.analysis.ScreenUsage
import codes.swistak.batterymonitor.ui.analysis.analysisDuration
import codes.swistak.batterymonitor.ui.analysis.analysisRate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private data class Summary(val start: Long, val end: Long, val plugged: Boolean, val report: ScreenReport)

private fun readSummary(context: Context, sinceReset: Boolean): Summary? {
    val now = System.currentTimeMillis()
    return try {
        val anchors = ScreenUsage.anchors(context, now)
        val start = if (sinceReset) anchors.reset else anchors.sessionStart
        val end = if (sinceReset) now else anchors.sessionEnd
        if (start == null || end == null || end <= start) return null
        val report = ScreenUsage.report(context, start, end, includeSegments = false)
        Summary(start, end, anchors.plugged, report).takeIf { report.on.durationMs + report.off.durationMs > 0L }
    } catch (_: SQLiteException) {
        null
    }
}

@Composable
internal fun AnalysisSummary(
    sinceReset: Boolean,
    statusTime: Long?,
    expanded: Boolean,
    onAnalysis: (Long, Long) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val current by produceState<Summary?>(null, lifecycle, sinceReset, statusTime) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = withContext(Dispatchers.IO) { readSummary(context, sinceReset) }
                delay(60_000)
            }
        }
    }
    val summary = current
    OutlinedCard(
        onClick = {
            if (sinceReset && summary != null) onAnalysis(summary.start, summary.end)
            else onAnalysis(0L, 0L)
        },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            Modifier.padding(horizontal = if (expanded) 22.dp else 15.dp, vertical = if (expanded) 16.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SummaryHeading(summary, sinceReset)
            if (summary != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ScreenMetric(stringResource(R.string.analysis_on), summary.report.on, Modifier.weight(1f))
                    ScreenMetric(stringResource(R.string.analysis_off), summary.report.off, Modifier.weight(1f))
                }
                if (summary.report.partial) Text(
                    stringResource(R.string.analysis_partial),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SummaryHeading(summary: Summary?, sinceReset: Boolean) {
    val label = when {
        summary == null -> R.string.analysis_summary_waiting
        sinceReset -> R.string.analysis_since_reset
        summary.plugged -> R.string.analysis_history_session
        else -> R.string.analysis_session
    }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (sinceReset && summary != null) {
                stringResource(label) + " · " + analysisDuration(summary.end - summary.start)
            } else stringResource(label),
            modifier = Modifier.padding(end = 8.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                painterResource(R.drawable.ui_analysis),
                null,
                Modifier.size(19.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                stringResource(R.string.nav_analysis),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun ScreenMetric(label: String, totals: ScreenTotals, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(analysisDuration(totals.durationMs), style = MaterialTheme.typography.titleMedium)
        Text(
            analysisRate(totals.rate),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
