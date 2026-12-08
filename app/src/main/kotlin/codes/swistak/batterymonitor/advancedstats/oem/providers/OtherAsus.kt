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
package codes.swistak.batterymonitor.advancedstats.oem.providers

import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemBatteryStatistic
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

private const val ASUSLIB = "/sys/class/asuslib"
private const val CYCLES = "/proc/Batt_Cycle_Count/cycle_count"
private val cycleLine = Regex("""cycle count:\s*(\d+)""")
private val cellPair = Regex("""cell1 voltage=(-?\d+),\s*cell2 voltage=(-?\d+)""")
private val commonAsusFields = listOf("get_usb_type", "charger_limit_en", "charger_limit_cap")

private fun OemDevice.matchesAsus(code: String, marketedModel: String) = isBrand("asus") && (
    matchesHardware(code, "ASUS_$code") || model.equals(
        marketedModel,
        ignoreCase = true,
    )
    )

private fun collectAsus(access: OemReadAccess, fields: List<String>): List<OemRaw> =
    access.files((commonAsusFields + fields).map { "$ASUSLIB/$it" }) + access.files(
        listOf(CYCLES),
        multiline = true,
    ).map {
        if (it.availability == OemAvailability.SUCCESS && parseAsusCycles(it.value) == null) it.copy(
            availability = OemAvailability.MALFORMED,
        )
        else it
    }

internal fun parseAsusCycles(value: String?): Long? = value?.lineSequence()
    ?.mapNotNull { cycleLine.matchEntire(it.trim())?.groupValues?.get(1)?.toLongOrNull() }
    ?.singleOrNull()

internal fun parseRogCellPair(value: String?): Pair<Int, Int>? {
    val match = cellPair.matchEntire(value?.trim() ?: return null) ?: return null
    val first = match.groupValues[1].toIntOrNull() ?: return null
    val second = match.groupValues[2].toIntOrNull() ?: return null
    return first to second
}

private fun commonAsusMeasurement(reading: OemRaw, value: String): OemMeasurement? = when (reading.path) {
    CYCLES -> parseAsusCycles(value)?.let {
        OemMeasurement(
            "cycle_count",
            reading.path,
            it.toString(),
            OemUnit.COUNT,
            OemKind.COUNTER,
            batteryStatistic = OemBatteryStatistic.CYCLE_COUNT,
        )
    }

    "$ASUSLIB/get_usb_type" -> value.takeUnless { it.equals("unknown", true) }?.let {
        OemMeasurement(
            "usb_protocol",
            reading.path,
            it,
            OemUnit.NONE,
            OemKind.STATE,
            OemScope.INPUT_PORT,
        )
    }

    "$ASUSLIB/charger_limit_cap" -> value.toIntOrNull()?.takeIf { it in 0..100 }?.let {
        OemMeasurement(
            "charge_limit",
            reading.path,
            it.toString(),
            OemUnit.PERCENT,
            OemKind.LIMIT,
            OemScope.CHARGER,
        )
    }

    "$ASUSLIB/charger_limit_en" -> asusFlag(reading, value, "charge_limit_enabled")

    else -> null
}

private fun asusFlag(reading: OemRaw, value: String, metric: String): OemMeasurement? =
    value.takeIf { it == "0" || it == "1" }?.let {
        OemMeasurement(metric, reading.path, it, OemUnit.NONE, OemKind.STATE, OemScope.CHARGER)
    }

internal object OtherAsusZenfone9Source : OemDataSource {
    override val id = "asus_zenfone9"
    override fun matches(device: OemDevice) = device.matchesAsus("AI2202", "Zenfone 9")

    override fun collect(access: OemReadAccess) = collectAsus(
        access,
        listOf(
            "asus_get_FG_SoC",
            "asus_get_BattID",
            "batt_FCC",
            "charging_suspend_en",
            "usbin_suspend_en",
        ),
    )

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull { reading ->
        val value = reading.successValue() ?: return@mapNotNull null
        commonAsusMeasurement(reading, value) ?: when (reading.path) {
            "$ASUSLIB/asus_get_FG_SoC" -> value.toIntOrNull()?.takeIf { it in 0..100 }?.let {
                // This driver already rounds the firmware value to integer percent.
                OemMeasurement(
                    "gauge_soc",
                    reading.path,
                    it.toString(),
                    OemUnit.PERCENT,
                    OemKind.ESTIMATE,
                )
            }

            "$ASUSLIB/charging_suspend_en" -> asusFlag(reading, value, "charging_suspended")

            "$ASUSLIB/usbin_suspend_en" -> asusFlag(reading, value, "usb_input_suspended")

            else -> null
        }
    }
}

internal object OtherAsusRog7Source : OemDataSource {
    override val id = "asus_rog7"
    override fun matches(device: OemDevice) = device.matchesAsus("AI2205", "ROG Phone 7")

    override fun collect(access: OemReadAccess) = collectAsus(
        access,
        listOf(
            "asus_get_cell_voltage",
            "asus_get_TFCC",
            "asus_get_TRM",
            "vbus_side_btm",
            "get_emark_cable",
            "get_adapter_vid",
            "get_charging_source_type",
            "asus_get_FG_SoC",
            "asus_get_batt_temp",
            "bypass_stop_charging",
        ),
    ).map {
        if (it.path == "$ASUSLIB/asus_get_cell_voltage" && it.availability == OemAvailability.SUCCESS &&
            parseRogCellPair(
                it.value,
            ) == null
        ) it.copy(availability = OemAvailability.MALFORMED)
        else it
    }

    override fun interpret(raw: List<OemRaw>) = raw.flatMap { reading ->
        val value = reading.successValue() ?: return@flatMap emptyList()
        commonAsusMeasurement(reading, value)?.let { return@flatMap listOf(it) }
        when (reading.path) {
            "$ASUSLIB/asus_get_cell_voltage" -> parseRogCellPair(value)?.toList()
                ?.mapIndexed { index, cellVoltage ->
                    OemMeasurement(
                        "cell_voltage",
                        reading.path,
                        cellVoltage.toString(),
                        scope = OemScope.CELL,
                        channel = (index + 1).toString(),
                        note = "Firmware unit is unconfirmed.",
                        sensitivity = OemSensitivity.RAW,
                    )
                }.orEmpty()

            "$ASUSLIB/vbus_side_btm" -> listOfNotNull(
                when (value) {
                    "0" -> "none"
                    "1" -> "bottom"
                    "2" -> "side"
                    else -> null
                }?.let {
                    OemMeasurement(
                        "active_usb_port",
                        reading.path,
                        it,
                        OemUnit.NONE,
                        OemKind.STATE,
                        OemScope.INPUT_PORT,
                    )
                },
            )

            "$ASUSLIB/get_emark_cable" -> listOfNotNull(
                value.takeIf { it == "0" || it == "1" }
                    ?.let {
                        OemMeasurement(
                            "cable_e_marker",
                            reading.path,
                            it,
                            OemUnit.NONE,
                            OemKind.METADATA,
                            OemScope.INPUT_PORT,
                        )
                    },
            )

            "$ASUSLIB/get_adapter_vid" -> listOfNotNull(
                asusFlag(reading, value, "asus_adapter_detected"),
            )

            "$ASUSLIB/get_charging_source_type" -> listOfNotNull(
                value.toIntOrNull()
                    ?.takeIf { it in 0..8 }?.let {
                        OemMeasurement(
                            "adapter_class",
                            reading.path,
                            it.toString(),
                            OemUnit.NONE,
                            OemKind.METADATA,
                            OemScope.CHARGER,
                            note = "ASUS adapter and rating class.",
                        )
                    },
            )

            "$ASUSLIB/bypass_stop_charging" -> listOfNotNull(
                asusFlag(
                    reading,
                    value,
                    "bypass_stop_charging",
                ),
            )

            else -> emptyList()
        }
    }
}
