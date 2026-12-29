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
package codes.swistak.batterymonitor.ui.components

import android.content.res.Resources
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.monitoring.charge.ChargeSession
import java.text.NumberFormat
import java.util.Date

private const val PERCENT_SCALE = 100.0
private val darkAmber = Color(0xFF633B00)
private val lightAmber = Color(0xFFFFDA79)

internal fun chargeEvidence(resources: Resources, evidence: ChargeSession): String {
    val locale = resources.configuration.locales[0]
    val percent = NumberFormat.getPercentInstance(locale)
    val mah = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 3 }
    val direction = resources.getString(
        if (evidence.charging) R.string.status_charging else R.string.status_discharging,
    )
    val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, locale)
    return direction + "\n" + evidence.representatives.joinToString("\n") { point ->
        val charge = resources.getString(R.string.remaining_charge_value, mah.format(point.uah / 1000.0))
        listOf(date.format(Date(point.time)), percent.format(point.percent / PERCENT_SCALE), charge).joinToString(" · ")
    }
}

@Composable
internal fun ChargeWarningIcon(background: Color, onClick: () -> Unit) {
    IconButton(onClick = onClick) { ChargeWarningSymbol(background) }
}

@Composable
internal fun ChargeWarningSymbol(background: Color) {
    Icon(
        painterResource(R.drawable.ui_warning),
        stringResource(R.string.charge_warning),
        tint = if (background.luminance() > 0.30f) darkAmber else lightAmber,
    )
}

@Composable
internal fun HistoryChargeWarning() {
    var open by rememberSaveable { mutableStateOf(false) }
    ChargeWarningIcon(MaterialTheme.colorScheme.surface) { open = true }
    if (open && applicationDialogsAllowed()) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.charge_warning)) },
        text = { Text(stringResource(R.string.pref_show_remaining_charge_help)) },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.ok)) }
        },
    )
}
