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
package codes.swistak.batterymonitor.advancedstats

import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherHuaweiKirin980Source
import codes.swistak.batterymonitor.advancedstats.oem.providers.SamsungBatterySource

internal object PowerSupplyReadPolicy {
    // Linux power_supply class properties and the already supported Android health attributes.
    // Read vendor attributes only through their matched provider. Reading uevent invokes all getters.
    val diagnosticProperties = setOf(
        "type",
        "present",
        "online",
        "status",
        "health",
        "technology",
        "capacity",
        "capacity_level",
        "temp",
        "temp_ambient",
        "cycle_count",
        "state_of_health",
        "time_to_full_now",
        "time_to_empty_now",
        "charge_type",
        "voltage_now",
        "voltage_avg",
        "voltage_max",
        "voltage_max_design",
        "voltage_min_design",
        "current_now",
        "current_avg",
        "current_max",
        "charge_counter",
        "charge_now",
        "charge_full",
        "charge_full_design",
        "energy_now",
        "energy_full",
        "energy_full_design",
        "input_current_limit",
        "input_voltage_limit",
        "constant_charge_current",
        "constant_charge_current_max",
        "constant_charge_voltage",
        "constant_charge_voltage_max",
        "charge_control_start_threshold",
        "charge_control_end_threshold",
        "charge_control_limit",
        "charge_control_limit_max",
        "charge_behaviour",
        "usb_type",
    )

    fun allows(supply: String, property: String, device: OemDevice): Boolean {
        if (property !in diagnosticProperties) return false
        if (property == "time_to_empty_now" && supply != "max170xx_battery") return false
        if (property == "charge_type" && !hasReviewedChargeType(supply, device)) return false
        if (device.isBrand("Xiaomi", "Redmi", "POCO")) {
            if (supply.equals("bms", true) && property in setOf(
                    "capacity",
                    "charge_full",
                    "charge_full_design",
                )
            ) return false
            if (supply.equals("usb", true) && property == "charge_full") return false
        }
        if (device.isBrand(
                "Nothing",
                "CMF",
                "CMF by Nothing",
            ) && (property == "energy_now" || (supply == "mtk-gauge" && property != "type"))
        ) return false
        if (device.isBrand("Google") && supply.equals("maxfg", true) && property in setOf(
                "status",
                "present",
                "temp",
                "current_now",
                "current_avg",
                "voltage_now",
                "voltage_avg",
                "voltage_max",
                "charge_full",
                "charge_full_design",
            )
        ) return false
        // SEC battery currents use mA. The MAX77705 average/voltage and SOC reads can change gauge state.
        if (supply.equals(
                "battery",
                true,
            ) && SamsungBatterySource.matches(device) && property in setOf(
                "current_now",
                "current_avg",
                "charge_now",
                "charge_full",
            )
        ) return false
        if (supply.equals("max77705-fuelgauge", true) && property != "type") return false
        if (device.matchesHardware(
                "SM-X200",
                "SM-X205",
            ) && property == "energy_full_design"
        ) return false
        if (supply.equals("sc27xx-fgu", true) && property in setOf(
                "energy_now",
                "energy_full_design",
            )
        ) return false
        if (OtherHuaweiKirin980Source.matches(device) && property in setOf(
                "charge_now",
                "charge_full",
                "charge_full_design",
                "current_now",
                "current_avg",
                "charge_counter",
                "voltage_max",
            )
        ) return false
        return true
    }

    private fun hasReviewedChargeType(supply: String, device: OemDevice): Boolean {
        if (supply != "battery") return supply == "qcom-battmgr-bat"
        return (device.isBrand("Google") && device.matchesHardware("gs101", "oriole", "raven", "bluejay")) ||
            (device.isBrand("Xiaomi", "Redmi", "POCO") && device.matchesHardware("kona", "SM8250")) ||
            (device.isBrand("OnePlus") && device.matchesHardware("lahaina", "SM8350"))
    }
}
