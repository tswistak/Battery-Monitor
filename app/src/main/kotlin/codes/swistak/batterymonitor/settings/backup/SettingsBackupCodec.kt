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

import android.content.SharedPreferences
import codes.swistak.batterymonitor.settings.ChipContentOrder
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.VitalSignsOrder

internal object SettingsBackupCodec {
    const val KEY_VITAL_SIGN_HEALTH = "vital_signs_health"
    const val KEY_VITAL_SIGN_TEMPERATURE = "vital_signs_temperature"
    const val KEY_VITAL_SIGN_VOLTAGE = "vital_signs_voltage"
    const val KEY_VITAL_SIGN_CURRENT = "vital_signs_current"
    const val KEY_VITAL_SIGN_CHARGE = "vital_signs_charge"
    const val KEY_VITAL_SIGN_STATUS_DURATION = "vital_signs_status_duration"

    const val KEY_VITAL_SIGN_HEALTH_ORDER = "vital_signs_health_order"
    const val KEY_VITAL_SIGN_TEMPERATURE_ORDER = "vital_signs_temperature_order"
    const val KEY_VITAL_SIGN_VOLTAGE_ORDER = "vital_signs_voltage_order"
    const val KEY_VITAL_SIGN_CURRENT_ORDER = "vital_signs_current_order"
    const val KEY_VITAL_SIGN_CHARGE_ORDER = "vital_signs_charge_order"
    const val KEY_VITAL_SIGN_STATUS_DURATION_ORDER = "vital_signs_status_duration_order"

    const val KEY_CHIP_CONTENT_PERCENTAGE = "chip_content_percentage"
    const val KEY_CHIP_CONTENT_TEMPERATURE = "chip_content_temperature"
    const val KEY_CHIP_CONTENT_VOLTAGE = "chip_content_voltage"
    const val KEY_CHIP_CONTENT_CURRENT = "chip_content_current"
    const val KEY_CHIP_CONTENT_CHARGE = "chip_content_charge"

    const val KEY_CHIP_CONTENT_PERCENTAGE_ORDER = "chip_content_percentage_order"
    const val KEY_CHIP_CONTENT_TEMPERATURE_ORDER = "chip_content_temperature_order"
    const val KEY_CHIP_CONTENT_VOLTAGE_ORDER = "chip_content_voltage_order"
    const val KEY_CHIP_CONTENT_CURRENT_ORDER = "chip_content_current_order"
    const val KEY_CHIP_CONTENT_CHARGE_ORDER = "chip_content_charge_order"

    val chipContentByBackupKey: Map<String, String> = linkedMapOf(
        KEY_CHIP_CONTENT_PERCENTAGE to SettingsContract.CHIP_CONTENT_PERCENTAGE,
        KEY_CHIP_CONTENT_TEMPERATURE to SettingsContract.CHIP_CONTENT_TEMPERATURE,
        KEY_CHIP_CONTENT_VOLTAGE to SettingsContract.CHIP_CONTENT_VOLTAGE,
        KEY_CHIP_CONTENT_CURRENT to SettingsContract.CHIP_CONTENT_CURRENT,
        KEY_CHIP_CONTENT_CHARGE to SettingsContract.CHIP_CONTENT_CHARGE,
    )

    val chipContentOrderByBackupKey: Map<String, String> = linkedMapOf(
        KEY_CHIP_CONTENT_PERCENTAGE_ORDER to SettingsContract.CHIP_CONTENT_PERCENTAGE,
        KEY_CHIP_CONTENT_TEMPERATURE_ORDER to SettingsContract.CHIP_CONTENT_TEMPERATURE,
        KEY_CHIP_CONTENT_VOLTAGE_ORDER to SettingsContract.CHIP_CONTENT_VOLTAGE,
        KEY_CHIP_CONTENT_CURRENT_ORDER to SettingsContract.CHIP_CONTENT_CURRENT,
        KEY_CHIP_CONTENT_CHARGE_ORDER to SettingsContract.CHIP_CONTENT_CHARGE,
    )

    val vitalSignsContentByBackupKey: Map<String, String> = linkedMapOf(
        KEY_VITAL_SIGN_HEALTH to SettingsContract.VITAL_SIGN_HEALTH,
        KEY_VITAL_SIGN_TEMPERATURE to SettingsContract.VITAL_SIGN_TEMPERATURE,
        KEY_VITAL_SIGN_VOLTAGE to SettingsContract.VITAL_SIGN_VOLTAGE,
        KEY_VITAL_SIGN_CURRENT to SettingsContract.VITAL_SIGN_CURRENT,
        KEY_VITAL_SIGN_CHARGE to SettingsContract.VITAL_SIGN_CHARGE,
        KEY_VITAL_SIGN_STATUS_DURATION to SettingsContract.VITAL_SIGN_STATUS_DURATION,
    )

    val vitalSignsOrderByBackupKey: Map<String, String> = linkedMapOf(
        KEY_VITAL_SIGN_HEALTH_ORDER to SettingsContract.VITAL_SIGN_HEALTH,
        KEY_VITAL_SIGN_TEMPERATURE_ORDER to SettingsContract.VITAL_SIGN_TEMPERATURE,
        KEY_VITAL_SIGN_VOLTAGE_ORDER to SettingsContract.VITAL_SIGN_VOLTAGE,
        KEY_VITAL_SIGN_CURRENT_ORDER to SettingsContract.VITAL_SIGN_CURRENT,
        KEY_VITAL_SIGN_CHARGE_ORDER to SettingsContract.VITAL_SIGN_CHARGE,
        KEY_VITAL_SIGN_STATUS_DURATION_ORDER to SettingsContract.VITAL_SIGN_STATUS_DURATION,
    )

    const val KEY_VITAL_SIGN_POWER = "vital_signs_power"
    const val KEY_VITAL_SIGN_POWER_ORDER = "vital_signs_power_order"
    const val KEY_CHIP_CONTENT_POWER = "chip_content_power"
    const val KEY_CHIP_CONTENT_POWER_ORDER = "chip_content_power_order"

    val vitalSignsContentWithPower =
        vitalSignsContentByBackupKey + (KEY_VITAL_SIGN_POWER to SettingsContract.VITAL_SIGN_POWER)
    val chipContentWithPower =
        chipContentByBackupKey + (KEY_CHIP_CONTENT_POWER to SettingsContract.CHIP_CONTENT_POWER)

    private val vitalSignsBackupKeys =
        vitalSignsContentWithPower.keys + vitalSignsOrderByBackupKey.keys + KEY_VITAL_SIGN_POWER_ORDER
    private val chipContentBackupKeys =
        chipContentWithPower.keys + chipContentOrderByBackupKey.keys + KEY_CHIP_CONTENT_POWER_ORDER

    fun restore(editor: SharedPreferences.Editor, settings: Map<String, Any>) {
        for ((key, value) in settings) {
            if (key !in vitalSignsBackupKeys && key !in chipContentBackupKeys) {
                if (key == SettingsContract.LEGACY_KEY_USE_PRIVILEGED_BATTERY_CURRENT) {
                    if (SettingsContract.KEY_USE_PRIVILEGED_ACCESS !in settings) {
                        editor.putBoolean(
                            SettingsContract.KEY_USE_PRIVILEGED_ACCESS,
                            value as Boolean,
                        )
                    }
                } else {
                    editor.putSetting(key, value)
                }
            }
        }

        editor.remove(SettingsContract.LEGACY_KEY_USE_PRIVILEGED_BATTERY_CURRENT)
        editor.putStringSet(
            SettingsContract.KEY_VITAL_SIGNS_CONTENT,
            vitalSignsContentFromBackup(settings),
        )
        editor.putString(
            SettingsContract.KEY_VITAL_SIGNS_ORDER,
            VitalSignsOrder.serialize(vitalSignsOrderFromBackup(settings)),
        )

        editor.putStringSet(
            SettingsContract.KEY_CHIP_CONTENT,
            chipContentFromBackup(settings),
        )
        editor.putString(
            SettingsContract.KEY_CHIP_CONTENT_ORDER,
            ChipContentOrder.serialize(chipContentOrderFromBackup(settings)),
        )

        if (settings.containsKey(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER)) {
            editor.remove(SettingsContract.KEY_BATTERY_CURRENT_MULTIPLIER_DETECTION_PENDING)
        }
    }

    internal fun vitalSignsContentFromBackup(settings: Map<String, Any>): Set<String> =
        vitalSignsContentWithPower.mapNotNullTo(linkedSetOf()) { (backupKey, contentValue) ->
            val defaultValue = contentValue in SettingsContract.DEFAULT_VITAL_SIGNS_CONTENT
            if (settings[backupKey] as? Boolean ?: defaultValue) contentValue else null
        }

    internal fun chipContentFromBackup(settings: Map<String, Any>): Set<String> =
        chipContentWithPower.mapNotNullTo(linkedSetOf()) { (backupKey, contentValue) ->
            val defaultValue = contentValue in SettingsContract.DEFAULT_CHIP_CONTENT
            if (settings[backupKey] as? Boolean ?: defaultValue) contentValue else null
        }.ifEmpty { SettingsContract.DEFAULT_CHIP_CONTENT }

    internal fun vitalSignsOrderFromBackup(settings: Map<String, Any>) = orderFromBackup(
        settings,
        vitalSignsOrderByBackupKey,
        KEY_VITAL_SIGN_POWER_ORDER,
        SettingsContract.VITAL_SIGN_POWER,
    )

    internal fun chipContentOrderFromBackup(settings: Map<String, Any>) = orderFromBackup(
        settings,
        chipContentOrderByBackupKey,
        KEY_CHIP_CONTENT_POWER_ORDER,
        SettingsContract.CHIP_CONTENT_POWER,
    )

    private fun orderFromBackup(
        settings: Map<String, Any>,
        legacyKeys: Map<String, String>,
        powerOrderKey: String,
        power: String,
    ): List<String> {
        val ordered = MutableList(legacyKeys.size) { "" }
        legacyKeys.entries.forEachIndexed { defaultIndex, (key, value) ->
            val index = settings[key] as? Int ?: defaultIndex
            require(index in ordered.indices && ordered[index].isEmpty()) {
                "Invalid or duplicate position for '$key'"
            }
            ordered[index] = value
        }
        val powerIndex = settings[powerOrderKey] as? Int ?: ordered.size
        require(powerIndex in 0..ordered.size) { "Invalid position for '$powerOrderKey'" }
        ordered.add(powerIndex, power)
        return ordered
    }
}
