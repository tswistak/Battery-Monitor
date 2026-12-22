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
package codes.swistak.batterymonitor.monitoring.charge

import codes.swistak.batterymonitor.widgets.WidgetConfiguration
import codes.swistak.batterymonitor.widgets.WidgetFamily
import codes.swistak.batterymonitor.widgets.WidgetMetric
import codes.swistak.batterymonitor.widgets.WidgetRenderer
import codes.swistak.batterymonitor.widgets.WidgetStatusExtra
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import codes.swistak.batterymonitor.settings.SettingsContract as Keys

class ChargePolicyTest {
    private val initial =
        ChargeVisibility(true, setOf("extra", Keys.VITAL_SIGN_CHARGE), setOf(Keys.CHIP_CONTENT_CHARGE))
    private fun session(id: String, charging: Boolean = true, trend: ChargeTrend = ChargeTrend.CONSISTENT) =
        ChargeSession(id, "counter", charging, trend, emptyList())

    private fun suspect(values: ChargeVisibility = initial) = ChargePolicy(source = "counter").complete(
        session("bad", trend = ChargeTrend.SUSPECT),
        values,
        setOf(11, 12),
    )

    @Test
    fun oneContradictoryGaugePointLeavesThePlatformCounterAndUserChoicesAlone() {
        val (hidden, values) = suspect()
        val manual = hidden.manual(ChargeDisplay.CURRENT, true).widget(11, selected = true, show = true)
        val enabled = values.set(ChargeDisplay.CURRENT, true)
        val sample = ChargeTrendEvaluator.evaluate(
            "single",
            "/sys/class/power_supply/bms/charge_now",
            charging = false,
            listOf(ChargePoint(74, 0, 1000)),
        )
        assertEquals(ChargeTrend.INSUFFICIENT_DATA, sample.trend)
        val widgets = setOf(11, 12)
        assertEquals(manual to enabled, manual.complete(sample, enabled, widgets))
        val gauge = ChargePolicy(source = sample.source)
        assertEquals(gauge to initial, gauge.complete(sample, initial, widgets))
    }

    @Test
    fun recoveryNeedsTwoDistinctSessionsEachWayAndRestoresOnlyAutomaticChanges() {
        for (startingUp in listOf(true, false)) {
            val (hidden, values) = suspect()
            assertEquals(ChargeDisplay.entries.toSet(), hidden.hidden)
            assertEquals(ChargeNotice.HIDDEN, hidden.notice)
            assertEquals(ChargeVisibility(false, setOf("extra"), Keys.DEFAULT_CHIP_CONTENT), values)
            val one = hidden.complete(session("1", startingUp), values, emptySet()).first
            val two = one.complete(session("2", !startingUp), values, emptySet()).first
            assertTrue(two.unreliable)
            assertEquals(two, two.complete(session("1", startingUp), values, emptySet()).first)
            assertEquals(two, two.complete(session("bad", trend = ChargeTrend.SUSPECT), values, emptySet()).first)
            assertEquals(two, two.complete(session("2", !startingUp), values, emptySet()).first)
            assertEquals(
                two,
                two.complete(session("?", trend = ChargeTrend.INSUFFICIENT_DATA), values, emptySet()).first,
            )
            val three = two.complete(session("3", startingUp), values, emptySet()).first
            assertTrue(three.unreliable)
            val reset = three.complete(session("again", trend = ChargeTrend.SUSPECT), values, emptySet()).first
            assertEquals(0, reset.charging + reset.discharging)
            val recovered = three.complete(session("4", !startingUp), values, emptySet()).first
            assertFalse(recovered.unreliable)
            assertEquals(ChargeNotice.RECOVERED, recovered.notice)
            assertEquals(initial, recovered.answer(values, true).second)
            val declined = recovered.answer(values, false)
            assertEquals(values, declined.second)
            assertNull(declined.first.notice)
            assertTrue(declined.first.suppressWidget(11))
            assertFalse(declined.first.widget(11, selected = true, show = true).suppressWidget(11))
            assertTrue(declined.first.suppressWidget(12))
        }
    }

    @Test
    fun alreadyDisabledAndExplicitlyEnabledLocationsAreIndependent() {
        val (hidden, values) = suspect(initial.copy(current = false))
        assertFalse(ChargeDisplay.CURRENT in hidden.hidden)
        for (location in ChargeDisplay.entries) {
            val manual = hidden.manual(location, true)
            val enabled = values.set(location, true)
            val repeated = manual.complete(session("again", trend = ChargeTrend.SUSPECT), enabled, setOf(11, 12))
            assertEquals(enabled, repeated.second)
            assertEquals(setOf(location), repeated.first.forced)
            val disabled = repeated.first.manual(location, false)
            assertFalse(location in disabled.hidden || location in disabled.forced)
        }
        val incompatible = hidden.normalized(initial)
        assertTrue(incompatible.hidden.isEmpty())
        assertFalse(incompatible.fallback)
        val changed = hidden.changeSource("other")
        assertNull(changed.evidence)
        assertEquals(0, changed.discharging + changed.charging)
        assertNull(changed.notice)
    }

    @Test
    fun dialogEditsAreDeltasAndExpandedNotificationsUseCurrentVisibility() {
        val charge = Keys.VITAL_SIGN_CHARGE
        val opened = setOf(charge, "temperature")
        assertEquals(
            setOf("concurrent", "new"),
            mergeSelection(opened, setOf(charge, "new"), setOf("concurrent", "temperature")),
        )
        assertEquals(setOf(charge), mergeSelection(emptySet(), emptySet(), setOf(charge)))
        assertFalse(includeVital(charge, opened, expanded = true, currentCharge = false))
        assertTrue(includeVital(charge, emptySet(), expanded = true, currentCharge = true))
        assertTrue(includeVital(charge, opened, expanded = false, currentCharge = false))
        assertFalse(includeVital(charge, emptySet(), expanded = false, currentCharge = true))
        assertTrue(includeVital("temperature", opened, expanded = true, currentCharge = false))
    }

    @Test
    fun filteringDoesNotChangeTheSavedWidgetOrOtherWidgets() {
        val status = WidgetConfiguration(statusExtra = WidgetStatusExtra.REMAINING_CHARGE)
        assertTrue(status.selectsCharge(WidgetFamily.STATUS))
        assertFalse(status.selectsCharge(WidgetFamily.TREND))
        for (count in 2..4) {
            val order = WidgetMetric.entries.reversed()
            val config = status.copy(metricOrder = order, selectedMetrics = order.take(count).toSet())
            val stored = config.encode()
            assertEquals(order.drop(1).take(count - 1), config.visibleMetrics(true))
            assertEquals(order.take(count), config.visibleMetrics(false))
            assertEquals(config, WidgetConfiguration.decode(stored))
            assertTrue(config.isValid())
        }
        assertEquals(1, WidgetRenderer.measurementColumns(300, 240, 1))
        val hidden = suspect().first.widget(11, selected = true, show = true).widget(12, true, null)
        assertFalse(hidden.suppressWidget(11))
        assertTrue(hidden.suppressWidget(12))
        val remapped = hidden.remap(listOf(11, 12), listOf(12, 13))
        assertFalse(remapped.suppressWidget(12))
        assertTrue(remapped.suppressWidget(13))
        assertFalse(12 in remapped.remap(listOf(12), emptyList()).widgets)
        assertFalse(remapped.suppressWidget(11))
        assertTrue(remapped.widget(15, true, null).suppressWidget(15))
    }
}
