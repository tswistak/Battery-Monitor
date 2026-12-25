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
package codes.swistak.batterymonitor.monitoring.charginglimit

internal fun diagnosticSettingKeys(profile: DeviceProfile): List<Pair<SettingNamespace, String>> = buildList {
    if (profile.hasGrapheneOsSystemPackage) add(SettingNamespace.GLOBAL to "battery_charge_limit")
    if (profile.hasLineageSettingsProvider) {
        add(SettingNamespace.LINEAGE_SYSTEM to "charging_control_enabled")
        add(SettingNamespace.LINEAGE_SYSTEM to "charging_control_mode")
        add(SettingNamespace.LINEAGE_SYSTEM to "charging_control_charging_limit")
    }
    if (PixelChargingLimitAdapter.supports(profile)) {
        add(SettingNamespace.SECURE to PixelChargingLimitAdapter.MODE_KEY)
        add(SettingNamespace.SECURE to PixelChargingLimitAdapter.ADAPTIVE_KEY)
        add(SettingNamespace.GLOBAL to "adaptive_charging_active_state")
    }
    addManufacturerSettings(profile)
}

private fun MutableList<Pair<SettingNamespace, String>>.addManufacturerSettings(profile: DeviceProfile) {
    fun system(vararg keys: String) = keys.forEach { add(SettingNamespace.SYSTEM to it) }
    when (profile.manufacturer.lowercase()) {
        "honor" -> system("UserSmartPeakCap", "asw_ui_state")

        "huawei" -> system("asw_ui_state")

        "asus" -> add(SettingNamespace.GLOBAL to "asus_batteryfulllevel")

        "vivo" -> {
            add(SettingNamespace.SECURE to "smart_charge_upper_value")
            system("optimize_charge_switch")
        }

        "infinix" -> system("tran_settings_ai_charging_on")

        "nothing" -> system("nt_battery_health")

        "lenovo" -> system("battery_protected_charge")

        "oneplus", "oppo", "realme" -> system(
            "regular_charge_protection_switch_state",
            "smart_charge_protection_switch_state",
            "regular_charge_protection_open_power_level",
        )

        "samsung" -> {
            add(SettingNamespace.GLOBAL to "protect_battery")
            add(SettingNamespace.GLOBAL to "battery_protection_threshold")
        }

        "xiaomi", "poco", "redmi" -> {
            add(SettingNamespace.SECURE to "security_pc_secure_protect_mode_key")
            if (profile.model == "24069PC21G") system("charging_control_mode", "charging_control_charging_limit")
        }
    }
}

internal fun DeviceProfile.diagnosticAdapterSignals(): Map<String, String> = buildMap {
    val selected = selectedAdapter(DEFAULT_CHARGING_LIMIT_ADAPTERS)
    put("selected_adapter", selected?.id ?: "none")
    put("rom/grapheneos_system_package", hasGrapheneOsSystemPackage.toString())
    put("rom/trusted_lineage_provider", hasLineageSettingsProvider.toString())
    for (adapter in DEFAULT_CHARGING_LIMIT_ADAPTERS) {
        val eligible = adapter.supports(this@diagnosticAdapterSignals)
        val prefix = "adapter/${adapter.id}"
        put("$prefix/eligible", eligible.toString())
        if (eligible) put("$prefix/precedence", if (adapter == selected) "SELECTED" else "LOWER_PRIORITY")
        when (adapter) {
            GrapheneOsChargingLimitAdapter, LineageOsChargingLimitAdapter -> continue

            PixelChargingLimitAdapter -> put(
                "$prefix/manufacturer_match",
                manufacturer.equals("Google", true).toString(),
            )

            NothingChargingLimitAdapter -> {
                val match = NothingChargingLimitAdapter.systemFeatureFor(manufacturer) != null
                put("$prefix/manufacturer_match", match.toString())
            }

            else -> put("$prefix/manufacturer_match", eligible.toString())
        }
    }
    putAll(romSignals())
}

private fun DeviceProfile.romSignals(): Map<String, String> = buildMap {
    if (manufacturer.equals("Google", true)) {
        val emulator = PixelChargingLimitAdapter.isGoogleEmulator(this@romSignals)
        put("adapter/pixel/emulator_excluded", emulator.toString())
    }
    oneUiMajor?.let { put("rom/oneui_major", it.toString()) }
    oplusMajor?.let { put("rom/oplus_major", it.toString()) }
    hyperOsMajor?.let { put("rom/hyperos_major", it.toString()) }
    NothingChargingLimitAdapter.systemFeatureFor(manufacturer)?.let { feature ->
        put("feature/$feature", hasNothingFeature?.toString() ?: "unavailable")
        if (!NothingChargingLimitAdapter.supports(this@romSignals)) {
            put("nothing_os", "MISSING_OS_SIGNAL")
        }
    }
}

private const val MAX_LINEAGE_BYTES = 8192

internal fun lineageHealthSummary(dump: String?): String = when {
    dump.isNullOrBlank() -> "UNAVAILABLE"
    dump.toByteArray().size > MAX_LINEAGE_BYTES -> "TRUNCATED"
    dump.contains("permission", true) || dump.contains("SecurityException", true) -> "INACCESSIBLE"
    else -> observedLineageProvider(dump)
}

private fun observedLineageProvider(dump: String): String {
    val fields = dump.lineSequence().map(String::trim).toList()
    fun unique(prefix: String) = fields.singleOrNull { it.startsWith(prefix) }?.removePrefix(prefix)?.trim()
    val provider = when (unique("Provider:")) {
        "org.lineageos.platform.internal.health.ccprovider.Limit" -> "Limit"
        "org.lineageos.platform.internal.health.ccprovider.Toggle" -> "Toggle"
        "org.lineageos.platform.internal.health.ccprovider.Deadline" -> "Deadline"
        else -> "unknown"
    }
    val mode = unique("Mode:")?.toIntOrNull()?.takeIf { it in 0..3 }
    return "observed provider=$provider, mode=${mode ?: "unknown"}"
}
