/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.rating

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.ui.components.ActionLabel
import codes.swistak.batterymonitor.ui.theme.BatterySpacing
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RatingSheet(onPresent: () -> Unit, onDismiss: () -> Unit, onDecline: () -> Unit, onRate: () -> Boolean) {
    @Suppress("DEPRECATION")
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var presented by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(false) }
    var launchFailed by rememberSaveable { mutableStateOf(false) }

    fun finish() {
        if (dismissed) return
        dismissed = true
        onDismiss()
    }

    fun act(action: () -> Boolean) {
        if (closing || dismissed) return
        closing = true
        if (action()) {
            scope.launch {
                sheet.hide()
                if (!sheet.isVisible) finish()
            }
        } else {
            launchFailed = true
            closing = false
        }
    }

    ModalBottomSheet(onDismissRequest = ::finish, sheetState = sheet, sheetGesturesEnabled = !closing) {
        RatingSheetContent(
            onRate = { act(onRate) },
            onDecline = {
                act {
                    onDecline()
                    true
                }
            },
            closing = closing,
            launchFailed = launchFailed,
            modifier = if (presented) Modifier else Modifier.onGloballyPositioned { content ->
                // Include a quick dismissal during the entrance animation, before it settles.
                val opening = sheet.isVisible || sheet.targetValue == SheetValue.Expanded
                if (!presented && opening && content.boundsInWindow().height > 0) {
                    presented = true
                    onPresent()
                }
            },
        )
    }
}

@Composable
internal fun RatingSheetContent(
    onRate: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
    closing: Boolean = false,
    launchFailed: Boolean = false,
) {
    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = BatterySpacing.lg)
            .padding(bottom = BatterySpacing.normal),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(BatterySpacing.sm),
    ) {
        Icon(
            painterResource(R.drawable.ui_star),
            contentDescription = null,
            modifier = Modifier.size(BatterySpacing.touch),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            stringResource(R.string.rating_title),
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Text(
            stringResource(R.string.rating_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (launchFailed) Text(
            stringResource(R.string.rating_open_failed),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
        )
        Button(
            onClick = onRate,
            enabled = !closing,
            modifier = Modifier.fillMaxWidth().heightIn(min = BatterySpacing.touch),
        ) {
            ActionLabel(stringResource(R.string.rating_action), R.drawable.ui_external)
        }
        TextButton(onClick = onDecline, enabled = !closing, modifier = Modifier.heightIn(min = BatterySpacing.touch)) {
            Text(stringResource(R.string.rating_dismiss))
        }
    }
}
