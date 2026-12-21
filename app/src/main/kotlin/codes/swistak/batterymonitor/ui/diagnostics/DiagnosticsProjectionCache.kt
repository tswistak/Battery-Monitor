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

import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.diagnostics.DiagnosticsDurationFormatter
import codes.swistak.batterymonitor.diagnostics.SystemPowerProfileSnapshot
import codes.swistak.batterymonitor.monitoring.PredictorRecentState
import codes.swistak.batterymonitor.monitoring.PredictorStoredState
import java.util.Locale

internal data class DiagnosticsFormat(val multiplier: Int, val fahrenheit: Boolean, val locale: Locale)

internal fun rawDiagnosticGroupTitle(group: DiagnosticGroup): Int =
    if (group.title == R.string.diag_section_service) R.string.diag_raw_values else group.title

internal class DiagnosticsProjectionCache {
    private var snapshots: List<AdvancedBatterySnapshot>? = null
    private var format: DiagnosticsFormat? = null
    private var normalized: List<DiagnosticGroup>? = null
    private var battery: List<DiagnosticGroup>? = null
    private var charging: List<DiagnosticGroup>? = null
    private var raw: List<DiagnosticGroup>? = null
    private var components: List<DiagnosticGroup>? = null

    @Synchronized
    fun groups(
        sources: List<AdvancedBatterySnapshot>,
        display: DiagnosticsFormat,
        tab: DiagnosticsTab,
        profile: SystemPowerProfileSnapshot? = null,
        includeRawOem: Boolean = true,
        componentMonitor: ComponentMonitorState? = null,
    ): List<DiagnosticGroup> {
        if (tab == DiagnosticsTab.OVERVIEW) return emptyList()
        if (snapshots != sources) {
            snapshots = sources.toList()
            normalized = null
            battery = null
            charging = null
            raw = null
            components = null
        }
        if (tab == DiagnosticsTab.RAW) {
            val base = if (includeRawOem) {
                raw ?: mergedRawDiagnosticGroups(sources).also { raw = it }
            } else mergedRawDiagnosticGroups(sources, includeOem = false)
            val componentGroups =
                componentMonitor?.let { rawComponentMonitorGroups(it, it.monitorDetails()) }
                    .orEmpty() + profileRawGroups(profile)
            return if (componentGroups.isEmpty()) base else base + componentGroups
        }
        if (format != display) {
            format = display
            normalized = null
            battery = null
            charging = null
            components = null
        }
        val merged = normalized ?: (
            mergedDiagnosticGroups(
                sources,
                display.multiplier,
                display.fahrenheit,
                display.locale,
            ) + interpretedOemDiagnosticGroups(sources, display)
            ).also { normalized = it }
        return when (tab) {
            DiagnosticsTab.BATTERY -> {
                val base = battery
                    ?: (
                        merged.filter { it.section == DiagnosticSection.BATTERY } + deviceDiagnosticGroups(
                            sources,
                            charging = false,
                            locale = display.locale,
                        )
                        ).also { battery = it }
                withNominalCapacity(base, profile, display.locale)
            }

            DiagnosticsTab.CHARGING ->
                charging
                    ?: (
                        merged.filter { it.section == DiagnosticSection.CHARGING } + deviceDiagnosticGroups(
                            sources,
                            charging = true,
                            locale = display.locale,
                        )
                        ).also { charging = it }

            DiagnosticsTab.COMPONENTS -> profileComponentGroups(
                profile,
                display.locale,
            ) + (
                components ?: merged.filter { it.section == DiagnosticSection.COMPONENTS }
                    .also { components = it }
                )

            DiagnosticsTab.OVERVIEW, DiagnosticsTab.RAW -> error("Tab was already handled")
        }
    }
}

internal data class PredictorDiagnosticsProjection(
    val stored: DiagnosticGroup? = null,
    val recent: DiagnosticGroup? = null,
    val combined: DiagnosticGroup? = null,
    val raw: DiagnosticGroup? = null,
)

internal fun preparePredictorDiagnostics(
    stored: PredictorStoredState?,
    recent: PredictorRecentState?,
    observedAtMillis: Long,
    locale: Locale,
    unitPattern: (Int) -> String,
    storedCheckedAtMillis: Long = observedAtMillis,
): PredictorDiagnosticsProjection {
    val duration: (Long) -> String = {
        DiagnosticsDurationFormatter.format(locale, it, unitPattern)
    }
    val saved =
        stored?.let { predictorDiagnosticGroup(it, storedCheckedAtMillis, locale, duration) }
    val latest =
        recent?.let { recentPredictorDiagnosticGroup(it, observedAtMillis, locale, duration) }
    val combined = combinedPredictorDiagnosticGroup(saved, latest)
    return PredictorDiagnosticsProjection(
        saved,
        latest,
        combined,
        combined?.let(::rawPredictorDiagnosticGroup)?.takeIf { it.rows.isNotEmpty() },
    )
}
