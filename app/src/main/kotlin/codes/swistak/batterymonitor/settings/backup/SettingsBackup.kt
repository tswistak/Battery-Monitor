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
package codes.swistak.batterymonitor.settings.backup

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import codes.swistak.batterymonitor.devicebackup.readBackupJson
import codes.swistak.batterymonitor.devicebackup.writeBackupJson
import codes.swistak.batterymonitor.settings.ChipContentOrder
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.VitalSignsOrder
import codes.swistak.batterymonitor.settings.migration.ChipContentMigration
import codes.swistak.batterymonitor.settings.migration.SplitPrivilegedAccessMigration
import codes.swistak.batterymonitor.settings.migration.TemperatureUnitPreferencesMigration
import codes.swistak.batterymonitor.settings.migration.VitalSignsContentMigration
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

internal object SettingsBackup {
    const val SCHEMA_VERSION: Int = Version5SettingsImporter.VERSION

    const val MAX_IMPORT_BYTES = 1024 * 1024

    fun parsedSettings(root: JSONObject): Pair<Int, Map<String, Any>> {
        val version = root.optInt("version", 0)
        val importer = settingsImporterForVersion(version)
        val settings = root.getJSONObject("settings")
        val values = buildMap<String, Any> {
            val keys = settings.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key in importer.schema) put(key, settings.get(key))
            }
            if (SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER !in this) {
                remove(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER_AUTO)
            }
        }
        SettingsBackupValidation.validate(values, importer.schema)
        if (version >= Version3SettingsImporter.VERSION) {
            SettingsBackupCodec.vitalSignsOrderFromBackup(values)
            SettingsBackupCodec.chipContentOrderFromBackup(values)
        }
        return version to values
    }

    @Throws(JSONException::class)
    fun exportToJson(prefs: SharedPreferences): JSONObject {
        val settings = JSONObject()
        settings.put(
            SettingsContract.KEY_COLOR_BATTERY_BY_LEVEL,
            SettingsContract.DEFAULT_COLOR_BATTERY_BY_LEVEL,
        )
        for ((key, value) in prefs.all) {
            if (Version5SettingsImporter.schema.containsKey(key)) {
                settings.put(key, value)
            }
        }
        settings.put(
            SettingsContract.KEY_SHOW_REMAINING_CHARGE,
            prefs.getBoolean(SettingsContract.KEY_SHOW_REMAINING_CHARGE, true),
        )
        for (key in PrivilegedAccessSettings.keys) {
            if (!settings.has(key)) settings.put(key, false)
        }

        if (!settings.has(SettingsContract.KEY_HISTORY_SAMPLING_MODE)) {
            settings.put(
                SettingsContract.KEY_HISTORY_SAMPLING_MODE,
                SettingsContract.HISTORY_SAMPLING_MODE_STANDARD,
            )
        }

        putContentSettings(settings, prefs)

        val root = JSONObject()
        root.put("version", SCHEMA_VERSION)
        root.put("settings", settings)
        return root
    }

    private fun putContentSettings(settings: JSONObject, prefs: SharedPreferences) {
        val vitalSignsContent = prefs.getStringSet(
            SettingsContract.KEY_VITAL_SIGNS_CONTENT,
            SettingsContract.DEFAULT_VITAL_SIGNS_CONTENT,
        ) ?: SettingsContract.DEFAULT_VITAL_SIGNS_CONTENT
        for ((backupKey, contentValue) in SettingsBackupCodec.vitalSignsContentWithPower) {
            settings.put(backupKey, contentValue in vitalSignsContent)
        }
        val vitalSignsOrder = VitalSignsOrder.parse(
            prefs.getString(SettingsContract.KEY_VITAL_SIGNS_ORDER, null),
        )
        putContentOrder(
            settings,
            vitalSignsOrder,
            SettingsBackupCodec.vitalSignsOrderByBackupKey,
            SettingsContract.VITAL_SIGN_POWER,
            SettingsBackupCodec.KEY_VITAL_SIGN_POWER_ORDER,
        )

        val chipContent = prefs.getStringSet(
            SettingsContract.KEY_CHIP_CONTENT,
            SettingsContract.DEFAULT_CHIP_CONTENT,
        ) ?: SettingsContract.DEFAULT_CHIP_CONTENT
        for ((backupKey, contentValue) in SettingsBackupCodec.chipContentWithPower) {
            settings.put(backupKey, contentValue in chipContent)
        }
        val chipContentOrder = ChipContentOrder.parse(
            prefs.getString(SettingsContract.KEY_CHIP_CONTENT_ORDER, null),
        )
        putContentOrder(
            settings,
            chipContentOrder,
            SettingsBackupCodec.chipContentOrderByBackupKey,
            SettingsContract.CHIP_CONTENT_POWER,
            SettingsBackupCodec.KEY_CHIP_CONTENT_POWER_ORDER,
        )
    }

    private fun putContentOrder(
        settings: JSONObject,
        order: List<String>,
        legacyKeys: Map<String, String>,
        power: String,
        powerOrderKey: String,
    ) {
        // Older v4 readers validate the original positions as a contiguous permutation.
        val legacyOrder = order - power
        for ((key, value) in legacyKeys) settings.put(key, legacyOrder.indexOf(value))
        settings.put(powerOrderKey, order.indexOf(power))
    }

    fun restore(editor: SharedPreferences.Editor, parsed: Pair<Int, Map<String, Any>>) {
        val (version, validatedSettings) = parsed
        if (SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER in validatedSettings ||
            SettingsContract.LEGACY_KEY_BATTERY_CURRENT_MULTIPLIER in validatedSettings
        ) editor.remove(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER_AUTO)
        settingsImporterForVersion(version).restore(editor, validatedSettings)
        if (version < Version5SettingsImporter.VERSION) {
            val enabled = validatedSettings[SettingsContract.KEY_USE_PRIVILEGED_ACCESS] as? Boolean
                ?: validatedSettings[SettingsContract.LEGACY_KEY_USE_PRIVILEGED_BATTERY_CURRENT] as? Boolean
                ?: false
            SplitPrivilegedAccessMigration.restoreLegacyChoice(editor, enabled)
        }
        TemperatureUnitPreferencesMigration.restoreImportedSettings(editor, validatedSettings)
        if (version < Version3SettingsImporter.VERSION) {
            VitalSignsContentMigration.restoreImportedSettings(editor, validatedSettings)
            ChipContentMigration.restoreImportedSettings(editor, validatedSettings)
        }
    }

    @Throws(IOException::class)
    fun writeToUri(context: Context, uri: Uri, json: JSONObject) = writeBackupJson(context, uri, json, MAX_IMPORT_BYTES)

    @Throws(IOException::class)
    fun readFromUri(context: Context, uri: Uri): Pair<Int, Map<String, Any>> =
        parsedSettings(readBackupJson(context, uri, MAX_IMPORT_BYTES))
}
