/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.help

import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.monitoring.power.FINE_POWER_MONITOR_PERMISSION
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.SettingsDefinitions
import codes.swistak.batterymonitor.ui.settings.SettingCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HelpContentTest {
    @Test
    fun `all ADB Help topics share the eligibility of the fine instructions and commands`() = runBlocking {
        val incompatible = powerMonitorHelp(34, false, { error("API unavailable") }) {
            error("API unavailable")
        }
        val undefined = powerMonitorHelp(35, false, { false }) { error("Permission undefined") }
        val noMonitors = powerMonitorHelp(35, false, { true }) { false }
        val eligibleWithoutGrant = powerMonitorHelp(35, false, { true }) { true }
        for ((eligible, expected) in listOf(
            incompatible to false,
            undefined to false,
            noMonitors to false,
            eligibleWithoutGrant to true,
        )) {
            assertEquals(expected, eligible.fine)
            for (topic in listOf(
                ADB_PERMISSIONS_HELP_TOPIC,
                SettingsContract.KEY_ADVANCED_SETTINGS,
                SettingsContract.KEY_ADVANCED_INFO_HELP,
                MONITORING_HELP_TOPIC,
            )) {
                val paragraphs = helpSections(
                    topic,
                    35,
                    null,
                    eligible,
                ).single { it.titleResource == R.string.diagnostics_adb }.paragraphs
                assertEquals(
                    expected,
                    paragraphs.any {
                        it.textResource == R.string.adb_help_fine_power_monitors
                    },
                )
                val appId = "codes.swistak.batterymonitor.debug"
                val commands = paragraphs.flatMap { it.adbCommands(appId, 10) }
                for (verb in listOf("grant", "revoke")) {
                    val prefix = "adb shell pm $verb --user 10 $appId "
                    assertTrue("${prefix}android.permission.BATTERY_STATS" in commands)
                    assertTrue("${prefix}android.permission.DUMP" in commands)
                    assertTrue("${prefix}android.permission.PACKAGE_USAGE_STATS" in commands)
                    assertEquals(expected, "$prefix$FINE_POWER_MONITOR_PERMISSION" in commands)
                }
            }
        }
    }

    @Test
    fun `Diagnostics Help explains each source and keeps optional ADB instructions separate`() = runBlocking {
        for ((sdkInt, hasMonitors, defined) in listOf(
            Triple(34, true, true),
            Triple(35, false, true),
            Triple(35, true, false),
            Triple(35, true, true),
        )) {
            val availability = powerMonitorHelp(sdkInt, true, { defined }) { hasMonitors }
            val sections = helpSections(
                SettingsContract.KEY_ADVANCED_INFO_HELP,
                sdkInt,
                null,
                availability,
            )
            val components =
                sections.single { it.titleResource == R.string.history_components }.paragraphs
            val componentText = components.map { it.textResource }
            assertTrue(R.string.diag_help_power_profile in componentText)
            assertTrue(R.string.diag_help_oem_components in componentText)
            assertEquals(
                sdkInt >= 35 && hasMonitors,
                R.string.diag_help_component_energy in componentText,
            )
            assertTrue(R.string.adb_help_fine_power_monitors !in componentText)
            assertTrue(components.all { it.adbCommands("test.package", 0).isEmpty() })
            val analysis = helpSections(ANALYSIS_HELP_TOPIC, sdkInt, null, availability)
            assertTrue(analysis.flatMap { it.paragraphs }.all { it.adbCommands("test.package", 0).isEmpty() })
            val system = analysis.single { it.titleResource == R.string.analysis_system }
            assertEquals(
                sdkInt >= 35 && hasMonitors,
                system.paragraphs.any { it.textResource == R.string.help_analysis_rails },
            )
            val adbText =
                sections.single { it.titleResource == R.string.diagnostics_adb }.paragraphs.map { it.textResource }
            assertEquals(
                sdkInt >= 35 && hasMonitors && defined,
                R.string.adb_help_fine_power_monitors in adbText,
            )
        }
    }

    @Test
    fun `settings categories resolve to contextual help instead of the fallback overview`() {
        val overview = helpSections("unknown-topic", 37, null)
        for (topic in SettingsDefinitions.categories.keys) {
            val sections = helpSections(topic, 37, SettingsContract.CHARGING_TARGET_MODE_CUSTOM)
            assertTrue(topic, sections.isNotEmpty())
            assertTrue(topic, sections != overview)
            assertTrue(topic, sections.all { it.paragraphs.isNotEmpty() })
        }
    }

    @Test
    fun `custom charging target help follows the selected charging target mode`() {
        val customTexts =
            setOf(R.string.pref_custom_charging_target, R.string.pref_custom_charging_target_help)
        for (mode in listOf(
            null,
            SettingsContract.CHARGING_TARGET_MODE_AUTOMATIC,
            "100",
            SettingsContract.CHARGING_TARGET_MODE_CUSTOM,
        )) {
            val paragraphs = helpSections(
                SettingsContract.KEY_TIME_ESTIMATES_SETTINGS,
                37,
                mode,
            ).flatMap { it.paragraphs }.map { it.textResource }.toSet()
            val expected =
                if (mode == SettingsContract.CHARGING_TARGET_MODE_CUSTOM) customTexts else emptySet()
            assertEquals("Charging target mode $mode", expected, paragraphs.intersect(customTexts))
            assertTrue(paragraphs.contains(R.string.pref_discharging_target))
            assertTrue(paragraphs.contains(R.string.pref_prediction_type_help))
        }
    }

    @Test
    fun `status bar chip help is available from Android 16`() {
        for (sdkInt in listOf(35, 36)) {
            val sections = helpSections(
                SettingsContract.KEY_NOTIFICATION_SETTINGS,
                sdkInt,
                SettingsContract.CHARGING_TARGET_MODE_AUTOMATIC,
            )
            assertEquals(
                sdkInt >= 36,
                sections.any { it.titleResource == R.string.status_bar_chip_settings },
            )
            assertEquals(
                sdkInt >= 36,
                sections.flatMap { it.paragraphs }
                    .any { it.textResource == R.string.pref_chip_content },
            )
            assertTrue(sections.any { it.titleResource == R.string.status_bar_icon_settings })
        }
    }

    @Test
    fun `general help retains the dynamic version and unknown topics open settings overview`() {
        val general = helpSections(null, 37, SettingsContract.CHARGING_TARGET_MODE_AUTOMATIC)
        val version = general.first()
        assertEquals(R.string.help_cat_version, version.titleResource)
        assertEquals(R.string.nav_help_version, version.paragraphs.single().textResource)

        val overview = helpSections("main", 37, SettingsContract.CHARGING_TARGET_MODE_AUTOMATIC)
        assertEquals(R.string.settings_overview, overview.first().titleResource)
        assertEquals(
            overview,
            helpSections("unknown-topic", 37, SettingsContract.CHARGING_TARGET_MODE_AUTOMATIC),
        )
        assertTrue(overview.none { it.titleResource == R.string.diagnostics })
        assertTrue(
            overview.flatMap { it.paragraphs }.none {
                it.textResource == R.string.diag_help_overview
            },
        )
        assertTrue(
            helpSections(
                SettingsContract.KEY_ADVANCED_INFO_HELP,
                37,
                null,
            ).flatMap { it.paragraphs }.any { it.textResource == R.string.diag_help_overview },
        )
    }

    @Test
    fun `advanced help introduces the monitoring and charging detail destinations`() {
        val paragraphs = helpSections(
            SettingsContract.KEY_ADVANCED_SETTINGS,
            37,
            SettingsContract.CHARGING_TARGET_MODE_AUTOMATIC,
        ).flatMap { it.paragraphs }.map { it.textResource }
        assertTrue(R.string.diagnostics_help_overview in paragraphs)
        assertTrue(R.string.charging_diagnostics_help_overview in paragraphs)
    }

    @Test
    fun `detail help follows the destination including every settings search highlight`() {
        assertEquals(SettingsContract.KEY_ADVANCED_INFO_HELP, diagnosticDetailHelpTopic(null))
        assertEquals(MONITORING_HELP_TOPIC, diagnosticDetailHelpTopic("monitor"))
        assertEquals(CHARGING_TOOLS_HELP_TOPIC, diagnosticDetailHelpTopic("charging-tools"))
        for ((key, route) in SettingCatalog.diagnosticRoutes) {
            val expected =
                if (route == "charging-tools") CHARGING_TOOLS_HELP_TOPIC else MONITORING_HELP_TOPIC
            assertEquals(key, expected, diagnosticDetailHelpTopic("$route:$key"))
            assertEquals(
                key,
                diagnosticDetailHelpTopic(route),
                diagnosticDetailHelpTopic("$route:$key"),
            )
        }
    }

    @Test
    fun `monitoring and charging topics retain their own report guidance without a duplicate debug option`() {
        val monitoring = helpSections(MONITORING_HELP_TOPIC, 37, null).flatMap { it.paragraphs }
            .map { it.textResource }.toSet()
        val charging = helpSections(CHARGING_TOOLS_HELP_TOPIC, 37, null).flatMap { it.paragraphs }
            .map { it.textResource }.toSet()
        assertTrue(R.string.diagnostics_root_help in monitoring)
        assertTrue(R.string.diagnostics_root_help !in charging)
        assertTrue(R.string.diagnostics_shizuku_help in monitoring)
        val access = helpSections(
            MONITORING_HELP_TOPIC,
            37,
            null,
        ).first { it.titleResource == R.string.diagnostics_permissions }.paragraphs
        assertEquals(
            listOf(
                HelpParagraph(
                    R.string.diagnostics_shizuku,
                    subheading = true,
                    controlKey = "diagnostics_shizuku",
                ),
                HelpParagraph(R.string.diagnostics_shizuku_help),
                HelpParagraph(R.string.monitoring_privileged_access_help),
            ),
            access.takeLast(3),
        )
        assertEquals(1, access.count { it.textResource == R.string.monitoring_privileged_access_help })
        assertTrue(R.string.charging_diagnostics_help_steps in charging)
        assertTrue(R.string.charging_diagnostics_help_steps !in monitoring)
        assertTrue(R.string.diagnostics_help_report in monitoring)
        assertTrue(R.string.diag_include_debug !in monitoring)
        assertTrue(
            helpSections(
                SettingsContract.KEY_ADVANCED_INFO_HELP,
                37,
                null,
            ).flatMap { it.paragraphs }.any { it.textResource == R.string.diag_export_report_help },
        )
    }

    @Test
    fun `disabled visible settings explain Android requirements and notification dependencies`() {
        for (sdk in listOf(26, 30, 31, 32, 33, 37)) {
            val general = helpSections(
                SettingsContract.KEY_OTHER_SETTINGS,
                sdk,
                null,
            ).flatMap { it.paragraphs }.map { it.textResource }.toSet()
            assertEquals(sdk < 31, R.string.settings_color_palette_unsupported_help in general)
            assertEquals(sdk >= 31, R.string.settings_color_palette_help in general)
            assertEquals(sdk < 33, R.string.settings_app_language_unavailable_help in general)
            assertEquals(sdk >= 33, R.string.pref_change_app_language_help in general)
            val monitor = helpSections(MONITORING_HELP_TOPIC, sdk, null).flatMap { it.paragraphs }
                .map { it.textResource }.toSet()
            assertEquals(sdk >= 36, R.string.settings_live_update_help in monitor)
        }
    }
}
