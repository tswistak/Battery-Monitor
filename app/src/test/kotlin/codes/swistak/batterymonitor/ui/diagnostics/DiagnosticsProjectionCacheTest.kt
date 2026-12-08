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
import codes.swistak.batterymonitor.diagnostics.PowerProfileRawValue
import codes.swistak.batterymonitor.diagnostics.PowerProfileSource
import codes.swistak.batterymonitor.diagnostics.SystemPowerProfileSnapshot
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorBatch
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class DiagnosticsProjectionCacheTest {
    private val defaults = DiagnosticsFormat(1, false, Locale.US)

    @Test
    fun `filtering raw data preserves the matching source group identity`() {
        val source = snapshot(-900, 10).apply {
            metadataLabels.add("BATTERY_PROPERTY_CURRENT_NOW")
            metadataValues.add("-900")
        }
        val raw = DiagnosticsProjectionCache().groups(listOf(source), defaults, DiagnosticsTab.RAW)
        val service = filterRawGroups(raw, "temperature").single()
        val sysfs = filterRawGroups(raw, "battery/current_now").single()
        val metadata = filterRawGroups(raw, "BATTERY_PROPERTY").single()
        assertEquals(R.string.diag_section_service, service.title)
        assertEquals(R.string.diag_raw_values, rawDiagnosticGroupTitle(service))
        assertEquals(R.string.diag_section_sysfs, rawDiagnosticGroupTitle(sysfs))
        assertEquals(R.string.diag_section_metadata, rawDiagnosticGroupTitle(metadata))
        assertEquals("-900", sysfs.rows.single().rawValue)
        assertEquals("-900", metadata.rows.single().rawValue)
    }

    @Test
    fun `raw sections merge all collector fields once using each fields latest acquisition`() {
        val basic = snapshot(-900, 10).apply {
            metadataLabels.addAll(
                listOf(
                    "BATTERY_PROPERTY_CURRENT_NOW",
                    "computeChargeTimeRemaining",
                ),
            )
            metadataValues.addAll(listOf("-900", "-1"))
            sourceReadTimes["BatteryManager / computeChargeTimeRemaining"] =
                BatteryMeasurementTime(10, 10)
        }
        val app = snapshot(-1200, 20).apply {
            accessMethod = "App UID"
            metadataLabels.addAll(
                listOf(
                    "BATTERY_PROPERTY_CURRENT_NOW",
                    "BATTERY_PROPERTY_CHARGING_POLICY",
                ),
            )
            metadataValues.addAll(listOf("  -1200\n", Int.MIN_VALUE.toString()))
            sourceReadTimes["BatteryManager / BATTERY_PROPERTY_CHARGING_POLICY"] =
                BatteryMeasurementTime(20, 20)
        }
        val root = snapshot(-1500, 15).apply {
            accessMethod = AdvancedBatterySnapshot.ACCESS_ROOT
            metadataLabels.add("BATTERY_PROPERTY_CURRENT_NOW")
            metadataValues.add("-1500")
            serviceLabels.add("root_only")
            serviceValues.add("root value")
        }
        val sources = listOf(basic, app, root)
        val cache = DiagnosticsProjectionCache()
        val raw = cache.groups(sources, defaults, DiagnosticsTab.RAW)
        assertEquals(3, raw.size)
        assertEquals(raw.size, raw.map { it.title }.distinct().size)
        raw.forEach { group ->
            assertEquals(group.rows.size, group.rows.map { it.rawKey }.distinct().size)
            assertEquals(
                sources.asSequence().flatMap(::rawDiagnosticGroups)
                    .filter { it.title == group.title }.flatMap { it.rows }.map { it.rawKey }.toSet(),
                group.rows.map { it.rawKey }.toSet(),
            )
        }
        val metadata = raw.single { it.title == R.string.diag_section_metadata }
        assertEquals(3, metadata.rows.size)
        val current = row(listOf(metadata), "BATTERY_PROPERTY_CURRENT_NOW")
        assertEquals("  -1200\n", current.rawValue)
        assertEquals("App UID", current.accessMethod)
        assertEquals("BatteryManager / BATTERY_PROPERTY_CURRENT_NOW", current.source)
        assertEquals(20L, current.observedAtMillis)
        assertEquals(20L, current.observedElapsedMillis)
        assertEquals("-1", row(raw, "computeChargeTimeRemaining").rawValue)
        assertEquals(
            Int.MIN_VALUE.toString(),
            row(raw, "BATTERY_PROPERTY_CHARGING_POLICY").rawValue,
        )
        assertEquals("-1200", row(raw, "battery/current_now").rawValue)
        assertEquals("root value", row(raw, "root_only").rawValue)
        assertEquals(listOf(current), filterRawGroups(raw, "PROPERTY_CURRENT_NOW").single().rows)
        val report = diagnosticReport(raw, { it.toString() }, true)
        assertEquals(1, report.lineSequence().count { it == R.string.diag_section_metadata.toString() })
        assertEquals(1, report.lineSequence().count { it.startsWith("BATTERY_PROPERTY_CURRENT_NOW:") })
        assertSame(raw, cache.groups(sources, defaults, DiagnosticsTab.RAW))
        assertTrue(cache.groups(emptyList(), defaults, DiagnosticsTab.RAW).isEmpty())
    }

    @Test
    fun `raw searches and tab revisits reuse prepared sources`() {
        val cache = DiagnosticsProjectionCache()
        val sources = listOf(snapshot(-900, 10))
        val raw = cache.groups(sources, defaults, DiagnosticsTab.RAW)
        for (query in listOf("b", "BATTERY", " current_now ", "missing")) {
            val filtered = filterRawGroups(raw, query)
            assertTrue(
                filtered.flatMap { it.rows }
                    .all { it.rawKey.contains(query.trim(), ignoreCase = true) },
            )
            assertSame(raw, cache.groups(sources, defaults, DiagnosticsTab.RAW))
        }
        val battery = cache.groups(sources, defaults, DiagnosticsTab.BATTERY)
        cache.groups(sources, defaults, DiagnosticsTab.CHARGING)
        assertSame(battery, cache.groups(sources, defaults, DiagnosticsTab.BATTERY))
        assertSame(raw, cache.groups(sources, defaults, DiagnosticsTab.RAW))
        assertTrue(cache.groups(sources, defaults, DiagnosticsTab.OVERVIEW).isEmpty())
    }

    @Test
    fun `locale units and multiplier invalidate displayed values without rebuilding raw sources`() {
        val cache = DiagnosticsProjectionCache()
        val sources = listOf(snapshot(-900, 10))
        val raw = cache.groups(sources, defaults, DiagnosticsTab.RAW)
        val initial = cache.groups(sources, defaults, DiagnosticsTab.BATTERY)
        assertEquals("25.0°C", row(initial, "temperature").value)
        assertEquals("4.125\u00A0V", row(initial, "voltage").value)
        assertEquals("-0.9\u00A0mA", row(initial, "current_now").value)
        val changed = defaults.copy(multiplier = 1000, fahrenheit = true, locale = Locale.GERMANY)
        val reformatted = cache.groups(sources, changed, DiagnosticsTab.BATTERY)
        assertNotSame(initial, reformatted)
        assertEquals("77,0°F", row(reformatted, "temperature").value)
        assertEquals("4,125\u00A0V", row(reformatted, "voltage").value)
        assertEquals("-900\u00A0mA", row(reformatted, "current_now").value)
        assertEquals("-900", row(reformatted, "current_now").rawValue)
        assertEquals(10L, row(reformatted, "current_now").observedAtMillis)
        assertSame(raw, cache.groups(sources, changed, DiagnosticsTab.RAW))
    }

    @Test
    fun `a replacement snapshot invalidates cached rows even with the same completion time`() {
        val cache = DiagnosticsProjectionCache()
        val initial = cache.groups(listOf(snapshot(-900, 10)), defaults, DiagnosticsTab.BATTERY)
        val replaced = cache.groups(listOf(snapshot(-1200, 20)), defaults, DiagnosticsTab.BATTERY)
        assertNotSame(initial, replaced)
        assertEquals("-1200", row(replaced, "current_now").rawValue)
        assertEquals(20L, row(replaced, "current_now").observedAtMillis)
        assertEquals(20L, row(replaced, "current_now").observedElapsedMillis)
    }

    @Test
    fun `tab order and default keep previously saved selections compatible`() {
        assertEquals(
            listOf(
                DiagnosticsTab.BATTERY,
                DiagnosticsTab.CHARGING,
                DiagnosticsTab.COMPONENTS,
                DiagnosticsTab.OVERVIEW,
                DiagnosticsTab.RAW,
            ),
            DiagnosticsTab.entries.toList(),
        )
        assertEquals(DiagnosticsTab.BATTERY, DiagnosticsTab.DEFAULT)
        assertEquals(DiagnosticsTab.BATTERY, DiagnosticsTab.fromSavedId(-1))
        assertEquals(
            listOf(
                DiagnosticsTab.OVERVIEW,
                DiagnosticsTab.BATTERY,
                DiagnosticsTab.CHARGING,
                DiagnosticsTab.RAW,
                DiagnosticsTab.COMPONENTS,
            ),
            (0..4).map(DiagnosticsTab::fromSavedId),
        )
    }

    @Test
    fun `Raw shows component energy before the resource and effective profile groups`() {
        val profile = SystemPowerProfileSnapshot(
            nominalCapacityMah = null,
            components = emptyList(),
            raw = listOf(
                PowerProfileRawValue("cpu.idle", null, 0.0, PowerProfileSource.FRAMEWORK_RESOURCE),
                PowerProfileRawValue("cpu.idle", null, 0.0, PowerProfileSource.FRAMEWORK_EFFECTIVE),
            ),
        )
        val channel = PowerMonitorChannel(PowerMonitorChannel.TYPE_MEASUREMENT, "test rail")
        val batch = PowerMonitorBatch.fromRaw(
            listOf(PowerMonitorSample(channel, 120, 10)),
            10,
            100,
            listOf(channel),
        )
        val monitor = ComponentMonitorState(channels = batch.channels, rawBatch = batch)
        val raw = DiagnosticsProjectionCache().groups(
            emptyList(),
            defaults,
            DiagnosticsTab.RAW,
            profile,
            componentMonitor = monitor,
        )
        assertEquals(
            listOf(
                R.string.diag_component_energy,
                R.string.diag_profile_raw_resource,
                R.string.diag_profile_raw_effective,
            ),
            raw.map { it.title },
        )
    }

    @Test
    fun `reading stored averages does not invent their learning time or recent calculations`() {
        val projection = preparePredictorDiagnostics(
            codes.swistak.batterymonitor.monitoring.PredictorStoredState(emptyMap(), null),
            null,
            900,
            Locale.US,
            { "unit" },
            storedCheckedAtMillis = 1200,
        )
        assertEquals(null, projection.recent)
        val rows = requireNotNull(projection.stored).rows
        assertTrue(rows.all { it.observedAtMillis == 0L && it.checkedAtMillis == 1200L })
    }

    private fun row(groups: List<DiagnosticGroup>, key: String) = groups.flatMap { it.rows }.single { it.rawKey == key }

    private fun snapshot(current: Long, time: Long) = AdvancedBatterySnapshot().apply {
        accessMethod = "Android"
        capturedAtMillis = 999
        currentNowUa = current
        fieldSources["current_now"] = "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW"
        sourceReadTimes[fieldSources.getValue("current_now")] = BatteryMeasurementTime(time, time)
        serviceLabels.addAll(listOf("temperature", "voltage"))
        serviceValues.addAll(listOf("250", "4125"))
        sourceReadTimes["ACTION_BATTERY_CHANGED / temperature"] = BatteryMeasurementTime(time, time)
        sourceReadTimes["ACTION_BATTERY_CHANGED / voltage"] = BatteryMeasurementTime(time, time)
        sysfsLabels.add("battery/current_now")
        sysfsValues.add(current.toString())
        sourceReadTimes["/sys/class/power_supply/battery/current_now"] =
            BatteryMeasurementTime(time, time)
    }
}
