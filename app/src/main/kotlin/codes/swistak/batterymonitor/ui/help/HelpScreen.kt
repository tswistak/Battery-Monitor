/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.help

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.text.Html
import android.text.SpannableString
import android.text.Spanned
import android.text.style.URLSpan
import android.text.util.Linkify
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorReader
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.ui.components.ActionLabel
import codes.swistak.batterymonitor.ui.settings.helpHeadingIcon

@Composable
fun HelpScreen(
    topic: String? = null,
    onRate: (() -> Unit)? = null,
    onPrivilegedAccessSettings: (() -> Unit)? = null,
    onOpenLicenses: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val settings = remember(context) {
        context.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
    }
    var chargingTargetMode by remember(settings) {
        mutableStateOf(settings.getString(SettingsContract.KEY_CHARGING_TARGET_MODE, null))
    }
    DisposableEffect(settings) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { preferences, key ->
            if (key == null || key == SettingsContract.KEY_CHARGING_TARGET_MODE) {
                chargingTargetMode =
                    preferences.getString(SettingsContract.KEY_CHARGING_TARGET_MODE, null)
            }
        }
        settings.registerOnSharedPreferenceChangeListener(listener)
        onDispose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var monitorHelp by remember(context, topic) { mutableStateOf(PowerMonitorHelp()) }
    val sections = remember(topic, chargingTargetMode, monitorHelp) {
        helpSections(topic, Build.VERSION.SDK_INT, chargingTargetMode, monitorHelp)
    }
    val hasAdbHelp = sections.any { it.titleResource == R.string.diagnostics_adb }
    val explainsComponents = topic == SettingsContract.KEY_ADVANCED_INFO_HELP || topic == ANALYSIS_HELP_TOPIC
    LaunchedEffect(context, topic, hasAdbHelp) {
        if (hasAdbHelp || explainsComponents) {
            monitorHelp = powerMonitorHelp(
                Build.VERSION.SDK_INT,
                explainsComponents,
                permissionDefined = { PowerMonitorReader.finePermissionDefined(context) },
                hasMonitors = { PowerMonitorReader.get(context).discover().channels.isNotEmpty() },
            )
        }
    }
    // Android assigns each user/profile a range of 100,000 app UIDs.
    val userId = context.applicationInfo.uid / 100_000
    val version = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "…"
    }
    val versionText = stringResource(
        R.string.nav_help_version,
        stringResource(R.string.app_full_name),
        version,
    )
    LazyColumn(
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        items(sections) { section ->
            OutlinedCard(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.outlinedCardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    section.titleResource?.let { title ->
                        HelpHeading(
                            resources.getText(title),
                            section.controlKey,
                            iconResource = section.iconResource,
                        )
                    }
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            for (paragraph in section.paragraphs) {
                                val (textResource, subheading, controlKey, iconResources) = paragraph
                                val text = if (textResource == R.string.nav_help_version) {
                                    versionText
                                } else resources.getText(textResource)
                                if (subheading) {
                                    HelpHeading(
                                        text,
                                        controlKey,
                                        small = true,
                                        iconResources = iconResources,
                                    )
                                } else Text(
                                    helpText(text),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                for (command in paragraph.adbCommands(
                                    context.packageName,
                                    userId,
                                )) {
                                    Text(
                                        command,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                        }
                    }
                    HelpAction(section, topic, onRate, onPrivilegedAccessSettings)
                    if (section.titleResource == R.string.help_cat_open_source) {
                        OutlinedButton(
                            onClick = onOpenLicenses,
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        ) {
                            Column(
                                Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    stringResource(R.string.help_licenses_title),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                Text(
                                    stringResource(R.string.help_licenses_summary),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HelpAction(
    section: HelpSection,
    topic: String?,
    onRate: (() -> Unit)?,
    onPrivilegedAccessSettings: (() -> Unit)?,
) {
    val advanced = topic == ANALYSIS_HELP_TOPIC && section.titleResource == R.string.pref_cat_privileged_access
    val action = when {
        advanced -> onPrivilegedAccessSettings
        topic == null && section.titleResource == R.string.help_cat_version -> onRate
        else -> null
    } ?: return
    OutlinedButton(
        onClick = action,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        if (advanced) ActionLabel(stringResource(R.string.advanced_settings), R.drawable.ui_settings)
        else ActionLabel(stringResource(R.string.rating_action), R.drawable.ui_external)
    }
}

@Composable
internal fun HelpHeading(
    text: CharSequence,
    controlKey: String? = null,
    small: Boolean = false,
    @DrawableRes iconResource: Int? = null,
    iconResources: List<Int> = emptyList(),
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icons =
            iconResources.ifEmpty { listOfNotNull(iconResource ?: helpHeadingIcon(controlKey)) }
        if (icons.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (icon in icons) {
                    Icon(
                        painterResource(icon),
                        contentDescription = null,
                        Modifier.size(if (small) 20.dp else 23.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
        Text(
            helpText(text),
            Modifier
                .weight(1f)
                .semantics { heading() },
            style = if (small) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
internal fun helpText(text: CharSequence): AnnotatedString {
    val linkColor = MaterialTheme.colorScheme.primary
    return remember(text, linkColor) {
        val linked = SpannableString(text)
        val autoLinked = SpannableString(text.toString())
        Linkify.addLinks(autoLinked, Linkify.WEB_URLS or Linkify.EMAIL_ADDRESSES)
        for (link in autoLinked.getSpans(0, autoLinked.length, URLSpan::class.java)) {
            val start = autoLinked.getSpanStart(link)
            val end = autoLinked.getSpanEnd(link)
            if (linked.getSpans(start, end, URLSpan::class.java).isEmpty()) {
                linked.setSpan(link, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        AnnotatedString.fromHtml(
            Html.toHtml(linked, Html.TO_HTML_PARAGRAPH_LINES_CONSECUTIVE),
            linkStyles = TextLinkStyles(
                SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
            ),
        ).let { value ->
            val end = value.text.indexOfLast { !it.isWhitespace() } + 1
            value.subSequence(0, end)
        }
    }
}
