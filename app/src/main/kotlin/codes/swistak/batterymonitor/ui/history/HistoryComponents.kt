/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.logs.HistoryComponentQuantity
import codes.swistak.batterymonitor.logs.HistoryComponentSeries
import codes.swistak.batterymonitor.logs.HistoryPowerMonitorChannel
import codes.swistak.batterymonitor.logs.availableFor
import codes.swistak.batterymonitor.logs.containsSeries
import codes.swistak.batterymonitor.logs.historyChannelOrder
import codes.swistak.batterymonitor.logs.savedHistorySelection
import codes.swistak.batterymonitor.logs.savedName
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import codes.swistak.batterymonitor.ui.components.historyValue
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun componentQuantityLabel(quantity: HistoryComponentQuantity): String = stringResource(
    when (quantity) {
        HistoryComponentQuantity.AVERAGE_POWER -> R.string.history_component_average_power
        HistoryComponentQuantity.CUMULATIVE_ENERGY -> R.string.history_component_energy
    },
)

internal fun componentName(channel: PowerMonitorChannel, channels: List<HistoryPowerMonitorChannel>): String {
    if (channel.discriminator == null) return channel.name
    val matching = channels.filter {
        it.channel.type == channel.type && it.channel.name == channel.name
    }.sortedWith(historyChannelOrder)
    if (matching.size < 2) return channel.name
    val position = matching.indexOfFirst { it.channel == channel }
    return if (position < 0) channel.name else "${channel.name} (${position + 1})"
}

@Composable
internal fun HistoryComponentPicker(
    channels: List<HistoryPowerMonitorChannel>,
    applied: HistoryComponentSeries?,
    onDismiss: () -> Unit,
    onApply: (HistoryComponentSeries) -> Unit,
) {
    var quantity by rememberSaveable {
        mutableStateOf(
            applied?.quantity ?: HistoryComponentQuantity.AVERAGE_POWER,
        )
    }
    var draftName by rememberSaveable { mutableStateOf(applied?.savedName()) }
    var filter by rememberSaveable { mutableStateOf("") }
    val draftChannel = (savedHistorySelection(draftName) as? HistoryComponentSeries)?.channel
    val draft =
        draftChannel?.let { HistoryComponentSeries(it, quantity) }?.takeIf(channels::containsSeries)
    val groups = remember(channels, quantity, filter) {
        channels.filter {
            it.availableFor(quantity) && it.channel.name.contains(filter.trim(), ignoreCase = true)
        }.sortedWith(historyChannelOrder).groupBy { it.channel.type }
    }
    AlertDialog(
        title = { Text(stringResource(R.string.history_components)) },
        onDismissRequest = onDismiss,
        text = {
            LazyColumn(Modifier.heightIn(max = 410.dp)) {
                item {
                    Column(Modifier.selectableGroup()) {
                        for (choice in HistoryComponentQuantity.entries) {
                            MonitorRadioRow(
                                componentQuantityLabel(choice),
                                choice == quantity,
                            ) { quantity = choice }
                        }
                    }
                }
                if (channels.size > 8) item {
                    OutlinedTextField(
                        value = filter,
                        onValueChange = { filter = it },
                        label = { Text(stringResource(R.string.history_component_filter)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (groups.isEmpty()) item {
                    Text(
                        stringResource(R.string.history_component_no_matching),
                        Modifier.padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                for ((type, entries) in groups) {
                    item {
                        Text(
                            stringResource(
                                if (type == PowerMonitorChannel.TYPE_CONSUMER) R.string.history_component_subsystems
                                else R.string.history_component_rails,
                            ),
                            Modifier
                                .padding(top = 12.dp, bottom = 4.dp)
                                .semantics { heading() },
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    items(entries, key = {
                        HistoryComponentSeries(
                            it.channel,
                            quantity,
                        ).savedName()
                    }) { entry ->
                        MonitorRadioRow(
                            componentName(entry.channel, channels),
                            draft?.channel == entry.channel,
                        ) {
                            draftName = HistoryComponentSeries(entry.channel, quantity).savedName()
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(
                enabled = draft != null,
                onClick = { draft?.let(onApply) },
            ) { Text(stringResource(R.string.history_component_apply)) }
        },
    )
}

@Composable
private fun MonitorRadioRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected, onClick = onSelect, role = Role.RadioButton)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
internal fun HistoryComponentDetail(observation: PowerMonitorObservation, locale: Locale) {
    val channel = observation.channel
    val type = stringResource(
        if (channel.type == PowerMonitorChannel.TYPE_CONSUMER) R.string.history_component_subsystem
        else R.string.history_component_rail,
    )
    val energy = NumberFormat.getIntegerInstance(locale).format(observation.energyMicroJoules)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.history_component_title, channel.name, type),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            stringResource(
                R.string.history_component_title,
                componentQuantityLabel(
                    HistoryComponentQuantity.CUMULATIVE_ENERGY,
                ),
                "$energy µJ",
            ),
        )
        val power = observation.averagePowerMilliwatts
        val interval = observation.intervalMillis
        if (power != null && interval != null) {
            val series = HistoryComponentSeries(channel, HistoryComponentQuantity.AVERAGE_POWER)
            val duration = NumberFormat.getNumberInstance(locale).apply {
                maximumFractionDigits = 3
            }.format(interval / 1000.0)
            val value = historyValue(power, series, false, locale)
            Text(
                stringResource(
                    R.string.history_component_title,
                    componentQuantityLabel(series.quantity),
                    stringResource(R.string.history_component_power_interval, value, duration),
                ),
            )
        }
    }
}
