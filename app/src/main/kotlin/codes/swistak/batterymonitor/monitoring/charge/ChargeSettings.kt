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

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.annotation.StringRes
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.widgets.WidgetSettingsReceiver
import org.json.JSONObject
import java.util.UUID
import codes.swistak.batterymonitor.settings.SettingsContract as Keys

@SuppressLint("UseKtx")
internal object ChargeSettings {
    const val KEY = "_charge_policy_v1"
    const val GENERATION = "_charge_generation"
    const val METHOD = "charge.transition"

    @StringRes
    fun assessmentLabel(state: ChargePolicy): Int = when {
        state.evidence != null -> warningLabel(state.evidence)
        state.firstFrozen != null -> R.string.charge_frozen_pending
        state.consistent -> R.string.charge_consistent
        else -> R.string.charge_unknown
    }

    @StringRes
    fun warningLabel(session: ChargeSession): Int =
        if (session.trend == ChargeTrend.FROZEN) R.string.charge_frozen else R.string.charge_expected

    fun preferences(context: Context): SharedPreferences = context.getSharedPreferences(Keys.SETTINGS_FILE, 0)

    fun visibility(prefs: SharedPreferences) = ChargeVisibility(
        prefs.getBoolean(Keys.KEY_SHOW_REMAINING_CHARGE, true),
        prefs.getStringSet(Keys.KEY_VITAL_SIGNS_CONTENT, null)?.toSet() ?: Keys.DEFAULT_VITAL_SIGNS_CONTENT,
        prefs.getStringSet(Keys.KEY_CHIP_CONTENT, null)?.toSet() ?: Keys.DEFAULT_CHIP_CONTENT,
    )

    @Synchronized
    fun read(prefs: SharedPreferences): ChargePolicy {
        val raw = prefs.getString(KEY, null) ?: return ChargePolicy()
        return runCatching { ChargeCodec.decode(raw).normalized(visibility(prefs)) }.getOrDefault(ChargePolicy())
    }

    private fun update(
        context: Context,
        orderChange: Pair<String, String>? = null,
        change: (ChargePolicy, ChargeVisibility) -> Pair<ChargePolicy, ChargeVisibility>,
    ): Boolean = synchronized(this) {
        val prefs = preferences(context)
        val before = visibility(prefs)
        val state = read(prefs)
        val (policy, values) = change(state, before)
        val originalOrder = orderChange?.let { prefs.getString(it.first, null) }
        val editor = prefs.edit()
        orderChange?.let { (key, order) -> editor.putString(key, order) }
        if (values.current != before.current) editor.putBoolean(Keys.KEY_SHOW_REMAINING_CHARGE, values.current)
        if (values.vitals != before.vitals) editor.putStringSet(Keys.KEY_VITAL_SIGNS_CONTENT, values.vitals)
        if (values.chip != before.chip) editor.putStringSet(Keys.KEY_CHIP_CONTENT, values.chip)
        val encoding = ChargeCodec.encode(policy.normalized(values))
        if (prefs.getString(KEY, null) != encoding) editor.putString(KEY, encoding)
        val saved = editor.commit()
        if (!saved) {
            val rollback = prefs.edit()
            orderChange?.let { rollback.putString(it.first, originalOrder) }
            rollback.putBoolean(Keys.KEY_SHOW_REMAINING_CHARGE, before.current)
            rollback.putStringSet(Keys.KEY_VITAL_SIGNS_CONTENT, before.vitals)
            rollback.putStringSet(Keys.KEY_CHIP_CONTENT, before.chip)
            rollback.putString(KEY, ChargeCodec.encode(state))
            if (!rollback.commit()) android.util.Log.e("ChargeSettings", "Could not roll back charge preferences")
        } else if (values != before || policy != state) {
            WidgetSettingsReceiver.synchronize(context, prefs)
        }
        saved
    }

    fun current(context: Context, enabled: Boolean) = update(context) { state, values ->
        state.manual(ChargeDisplay.CURRENT, enabled) to values.copy(current = enabled)
    }

    fun ordered(
        context: Context,
        orderKey: String,
        changedOrder: String?,
        opened: Set<String>,
        edited: Set<String>,
    ): Boolean {
        val chip = orderKey == Keys.KEY_CHIP_CONTENT_ORDER
        val change = changedOrder?.let { orderKey to it }
        return update(context, change) { state, values ->
            val display = if (chip) ChargeDisplay.CHIP else ChargeDisplay.VITALS
            val key = if (chip) Keys.CHIP_CONTENT_CHARGE else Keys.VITAL_SIGN_CHARGE
            val merged = mergeSelection(opened, edited, if (chip) values.chip else values.vitals)
            val next = when {
                (key in edited) != (key in opened) -> state.manual(display, key in edited)
                chip && (edited != opened || changedOrder != null) -> state.copy(fallback = false)
                else -> state
            }
            next to if (chip) values.copy(chip = merged.ifEmpty { Keys.DEFAULT_CHIP_CONTENT })
            else values.copy(vitals = merged)
        }
    }

    fun answer(context: Context, shown: ChargePolicy, restore: Boolean): Boolean = update(context) { state, values ->
        if (state == shown && state.notice != null) state.answer(values, restore) else state to values
    }

    fun transition(context: Context, data: Bundle) {
        check(
            update(context) { state, values ->
                when {
                    data.containsKey("widget") -> state.widget(
                        data.getInt("widget"),
                        data.getBoolean("selected"),
                        data.getBoolean("show").takeIf { data.containsKey("show") },
                    ) to values

                    data.containsKey("old") -> state.remap(
                        requireNotNull(data.getIntArray("old")).toList(),
                        requireNotNull(data.getIntArray("new")).toList(),
                    ) to values

                    data.getString("generation") != preferences(context).getString(GENERATION, null) -> state to values

                    else -> {
                        val source = requireNotNull(data.getString("source"))
                        val current = state.changeSource(source)
                        val session = data.getString("session")?.let { ChargeCodec.session(JSONObject(it)) }
                        if (session == null) current to values
                        else current.complete(session, values, data.getIntArray("widgets")?.toSet().orEmpty())
                    }
                }
            },
        ) { "Could not persist charge assessment" }
    }

    @Synchronized
    fun restore(
        prefs: SharedPreferences,
        imported: ChargePolicy? = null,
        matching: ChargeVisibility? = null,
        settings: (SharedPreferences.Editor) -> Unit = {},
    ) {
        val local = read(prefs)
        val next = when {
            imported == null -> local.copy(hidden = emptySet(), forced = emptySet(), fallback = false)

            matching != null -> imported.normalized(matching).copy(widgets = local.widgets)

            else -> imported.copy(
                hidden = local.hidden,
                forced = local.forced,
                widgets = local.widgets,
                fallback = local.fallback,
                notifyHidden = local.notifyHidden,
            ).normalized(visibility(prefs))
        }
        val editor = prefs.edit()
        settings(editor)
        val localEvidence = if (imported == null) next else next.copy(firstFrozen = null)
        val restored = if (localEvidence.hasHidden && !localEvidence.recovered) {
            localEvidence.copy(consistent = false)
        } else localEvidence
        editor.putString(KEY, ChargeCodec.encode(restored))
        editor.putString(GENERATION, UUID.randomUUID().toString())
        check(editor.commit()) { "Could not persist charge settings" }
    }
}
