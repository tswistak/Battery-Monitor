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

import codes.swistak.batterymonitor.settings.SettingsContract as Keys

internal enum class ChargeDisplay { CURRENT, VITALS, CHIP }
internal enum class WidgetDecision { AUTO_HIDDEN, FORCED, KEEP_HIDDEN }
internal enum class ChargeNotice { HIDDEN, RECOVERED }

internal data class ChargeVisibility(val current: Boolean, val vitals: Set<String>, val chip: Set<String>) {
    fun enabled(display: ChargeDisplay) = when (display) {
        ChargeDisplay.CURRENT -> current
        ChargeDisplay.VITALS -> Keys.VITAL_SIGN_CHARGE in vitals
        ChargeDisplay.CHIP -> Keys.CHIP_CONTENT_CHARGE in chip
    }

    fun set(display: ChargeDisplay, enabled: Boolean, removeFallback: Boolean = false) = when (display) {
        ChargeDisplay.CURRENT -> copy(current = enabled)

        ChargeDisplay.VITALS -> copy(vitals = vitals.select(Keys.VITAL_SIGN_CHARGE, enabled))

        ChargeDisplay.CHIP -> copy(
            chip = (if (removeFallback) chip - Keys.CHIP_CONTENT_PERCENTAGE else chip)
                .select(Keys.CHIP_CONTENT_CHARGE, enabled).ifEmpty { Keys.DEFAULT_CHIP_CONTENT },
        )
    }

    private fun Set<String>.select(item: String, enabled: Boolean) = if (enabled) this + item else this - item
}

internal data class ChargePolicy(
    val source: String? = null,
    val evidence: ChargeSession? = null,
    val charging: Int = 0,
    val discharging: Int = 0,
    val counted: Set<String> = emptySet(),
    val consistent: Boolean = false,
    val hidden: Set<ChargeDisplay> = emptySet(),
    val forced: Set<ChargeDisplay> = emptySet(),
    val fallback: Boolean = false,
    val widgets: Map<Int, WidgetDecision> = emptyMap(),
    val notifyHidden: Boolean = false,
    val recovered: Boolean = false,
    val firstFrozen: String? = null,
) {
    val unreliable get() = evidence != null
    val hasHidden get() = hidden.isNotEmpty() || WidgetDecision.AUTO_HIDDEN in widgets.values
    val notice get() = when {
        !hasHidden -> null
        unreliable && notifyHidden -> ChargeNotice.HIDDEN
        recovered -> ChargeNotice.RECOVERED
        else -> null
    }

    fun normalized(visibility: ChargeVisibility): ChargePolicy {
        val automatic = hidden.filterNot(visibility::enabled).toSet()
        return copy(
            hidden = automatic,
            forced = forced.filter(visibility::enabled).toSet(),
            notifyHidden = unreliable && notifyHidden &&
                (automatic.isNotEmpty() || WidgetDecision.AUTO_HIDDEN in widgets.values),
            fallback = fallback && ChargeDisplay.CHIP in automatic && visibility.chip == Keys.DEFAULT_CHIP_CONTENT,
        )
    }

    fun changeSource(newSource: String): ChargePolicy = if (newSource == source) this else ChargePolicy(
        source = newSource,
        hidden = hidden,
        fallback = fallback,
        forced = forced,
        widgets = widgets,
    )

    fun complete(
        session: ChargeSession,
        visibility: ChargeVisibility,
        selectedWidgets: Set<Int>,
    ): Pair<ChargePolicy, ChargeVisibility> {
        val duplicate = session.id in counted || session.id == evidence?.id || session.id == firstFrozen
        if (session.source != source || duplicate) return this to visibility
        return when (session.trend) {
            ChargeTrend.INSUFFICIENT_DATA -> this to visibility

            ChargeTrend.SUSPECT -> hide(session, visibility, selectedWidgets)

            ChargeTrend.FROZEN -> if (firstFrozen != null || evidence?.trend == ChargeTrend.FROZEN) {
                hide(session, visibility, selectedWidgets)
            } else {
                copy(
                    firstFrozen = session.id,
                    consistent = false,
                    charging = 0,
                    discharging = 0,
                    counted = emptySet(),
                    recovered = false,
                ) to visibility
            }

            ChargeTrend.CONSISTENT -> {
                val next = credit(session)
                val paired = firstFrozen.takeIf { next.evidence?.trend == ChargeTrend.FROZEN }
                next.copy(firstFrozen = paired) to visibility
            }
        }
    }

    private fun hide(
        session: ChargeSession,
        visibility: ChargeVisibility,
        selectedWidgets: Set<Int>,
    ): Pair<ChargePolicy, ChargeVisibility> {
        val toHide = ChargeDisplay.entries.filter { visibility.enabled(it) && it !in forced }
        val widgetIds = selectedWidgets - widgets.keys
        val next = copy(
            evidence = session,
            firstFrozen = firstFrozen.takeIf { session.trend == ChargeTrend.FROZEN },
            counted = emptySet(),
            consistent = false,
            charging = 0,
            discharging = 0,
            recovered = false,
            hidden = hidden + toHide,
            fallback = fallback || (ChargeDisplay.CHIP in toHide && visibility.chip.size == 1),
            widgets = widgets + widgetIds.associateWith { WidgetDecision.AUTO_HIDDEN },
            notifyHidden = notifyHidden || toHide.isNotEmpty() || widgetIds.isNotEmpty(),
        )
        return next to toHide.fold(visibility) { settings, display -> settings.set(display, false) }
    }

    private fun credit(session: ChargeSession): ChargePolicy {
        val progress = if (session.charging) charging else discharging
        return when {
            consistent || progress == 2 -> this
            !unreliable && !hasHidden -> copy(consistent = true)
            else -> advance(session)
        }
    }

    private fun advance(session: ChargeSession): ChargePolicy {
        val up = if (session.charging) minOf(2, charging + 1) else charging
        val down = if (session.charging) discharging else minOf(2, discharging + 1)
        val progress = copy(counted = counted + session.id, charging = up, discharging = down)
        if (up < 2 || down < 2) return progress
        return progress.copy(
            evidence = null,
            recovered = true,
            consistent = true,
            notifyHidden = false,
            forced = emptySet(),
            widgets = widgets.filterValues { it != WidgetDecision.FORCED },
        )
    }

    fun manual(display: ChargeDisplay, enabled: Boolean) = copy(
        hidden = hidden - display,
        forced = if (enabled && unreliable) forced + display else forced - display,
        fallback = fallback && display != ChargeDisplay.CHIP,
    )

    fun widget(id: Int, selected: Boolean, show: Boolean?): ChargePolicy {
        val decision = when {
            !selected -> null
            show == false -> WidgetDecision.KEEP_HIDDEN
            show == true -> if (unreliable) WidgetDecision.FORCED else null
            else -> widgets[id] ?: WidgetDecision.AUTO_HIDDEN.takeIf { unreliable }
        }
        return copy(
            widgets = if (decision == null) widgets - id else widgets + (id to decision),
            notifyHidden = notifyHidden || (decision == WidgetDecision.AUTO_HIDDEN && id !in widgets),
        )
    }

    fun suppressWidget(id: Int) = when (widgets[id]) {
        WidgetDecision.FORCED -> false
        WidgetDecision.AUTO_HIDDEN, WidgetDecision.KEEP_HIDDEN -> true
        null -> false
    }

    fun remap(old: List<Int>, new: List<Int>): ChargePolicy {
        val moved = old.zip(new).mapNotNull { (from, to) -> widgets[from]?.let { to to it } }
        return copy(widgets = (widgets - old.toSet() - new.toSet()) + moved)
    }

    fun answer(visibility: ChargeVisibility, restore: Boolean): Pair<ChargePolicy, ChargeVisibility> {
        if (notice != ChargeNotice.RECOVERED) return copy(notifyHidden = false) to visibility
        val next = if (!restore) visibility else hidden.fold(visibility) { settings, display ->
            settings.set(display, true, fallback && display == ChargeDisplay.CHIP)
        }
        val remaining = widgets.filterValues { it != WidgetDecision.AUTO_HIDDEN || !restore }
            .mapValues { (_, decision) ->
                if (decision == WidgetDecision.AUTO_HIDDEN) WidgetDecision.KEEP_HIDDEN else decision
            }
        return copy(hidden = emptySet(), fallback = false, widgets = remaining) to next
    }
}

internal fun mergeSelection(opened: Set<String>, edited: Set<String>, latest: Set<String>) =
    latest - (opened - edited) + (edited - opened)

internal fun includeVital(key: String, selected: Set<String>, expanded: Boolean, currentCharge: Boolean) =
    if (expanded && key == Keys.VITAL_SIGN_CHARGE) currentCharge else key in selected
