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
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

private const val LG = "/sys/devices/platform/lge-unified-nodes"
private const val BMS = "/sys/class/power_supply/bms"
private const val BATTERY = "/sys/class/power_supply/battery"
private const val SONY_PERSIST = "/mnt/vendor/persist/battery"
private const val NUBIA = "/sys/kernel/nubia_charge"
private const val QCOM_BATTERY = "/sys/class/qcom-battery"
private const val FA5 = "/sys/class/power_supply/qcom-battmgr-bat"

internal fun OemRaw.successValue(): String? = value?.trim()?.takeIf {
    availability == OemAvailability.SUCCESS && it.isNotEmpty()
}

internal object OtherLgSm8150Source : OemDataSource {
    override val id = "lg_sm8150_unified_nodes"
    private val fields = listOf(
        "battery_age",
        "battery_condition",
        "battery_cycle",
        "charger_name",
        "charger_highspeed",
        "charger_incompatible",
        "charging_step",
        "charging_completed",
        "charging_enable",
        "thermald_iusb",
        "thermald_ibat",
        "thermald_idc",
        "thermald_vdc",
    )

    override fun matches(device: OemDevice) = device.isBrand("lg", "lge") && device.matchesHardware(
        "msmnile",
        "sm8150",
        "alphalm",
        "flashlm",
        "flashlmdd",
        "mh2lm",
    )

    override fun collect(access: OemReadAccess): List<OemRaw> = access.files(
        fields.map { "$LG/$it" } + listOf(
            "$BMS/charge_full",
            "$BMS/charge_full_design",
            "$BMS/cycle_count",
        ),
    ).let { readings ->
        val bmsCycles = readings.firstOrNull { it.path == "$BMS/cycle_count" }?.successValue()
        val capacitiesKnown = lgPercent(readings) != null
        readings.map {
            if ((it.path == "$LG/battery_age" && it.successValue() == "0" && !capacitiesKnown) ||
                (it.path == "$LG/battery_cycle" && it.successValue() == "0" && bmsCycles != "0")
            ) it.copy(
                availability = OemAvailability.NOT_READY,
            )
            else it
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> {
        val verifiedAge = lgPercent(raw)
        val confirmedCycles =
            raw.firstOrNull { it.path == "$BMS/cycle_count" }?.successValue()?.toLongOrNull()
        return raw.mapNotNull { item ->
            val value = item.successValue() ?: return@mapNotNull null
            when (item.path) {
                "$LG/battery_age" -> verifiedAge?.takeIf { it.toString() == value }?.let {
                    OemMeasurement(
                        "capacity_retention",
                        item.path,
                        value,
                        OemUnit.PERCENT,
                        OemKind.ESTIMATE,
                        note = "Learned full charge divided by design charge, capped at 100%.",
                    )
                }

                "$LG/battery_condition" -> verifiedAge?.let(::lgCondition)
                    ?.takeIf { it.toString() == value }?.let {
                        OemMeasurement(
                            "lg_battery_condition",
                            item.path,
                            value,
                            OemUnit.NONE,
                            OemKind.STATE,
                        )
                    }

                "$LG/battery_cycle" -> value.toLongOrNull()
                    ?.takeIf { it > 0L || (it == 0L && confirmedCycles == 0L) }?.let {
                        OemMeasurement(
                            "cycle_count",
                            item.path,
                            it.toString(),
                            OemUnit.COUNT,
                            OemKind.COUNTER,
                            batteryStatistic = OemBatteryStatistic.CYCLE_COUNT,
                        )
                    }

                "$LG/charger_name" -> OemMeasurement(
                    "charger_class",
                    item.path,
                    value,
                    OemUnit.NONE,
                    OemKind.METADATA,
                    OemScope.CHARGER,
                )

                "$LG/charging_step" -> OemMeasurement(
                    "charging_stage",
                    item.path,
                    value,
                    OemUnit.NONE,
                    OemKind.STATE,
                    OemScope.CHARGER,
                    note = "Cached LG charging policy state.",
                )

                "$LG/charging_completed" -> legacyFlag(
                    item.path,
                    value,
                    "charging_complete",
                    invert = true,
                )

                "$LG/charger_highspeed" -> legacyFlag(item.path, value, "charger_highspeed")

                "$LG/charger_incompatible" -> legacyFlag(item.path, value, "charger_incompatible")

                "$LG/charging_enable" -> legacyFlag(item.path, value, "charging_enabled")

                "$LG/thermald_iusb" -> lgVotedLimit(
                    item.path,
                    value,
                    "usb_input_current_limit",
                    "usb",
                )

                "$LG/thermald_ibat" -> lgVotedLimit(
                    item.path,
                    value,
                    "battery_charge_current_limit",
                    "battery",
                )

                "$LG/thermald_idc" -> lgVotedLimit(
                    item.path,
                    value,
                    "wireless_input_current_limit",
                    "wireless",
                )

                else -> null
            }
        }
    }

    private fun lgPercent(raw: List<OemRaw>): Long? {
        val full = raw.firstOrNull { it.path == "$BMS/charge_full" }?.successValue()?.toIntOrNull()
            ?: return null
        val design =
            raw.firstOrNull { it.path == "$BMS/charge_full_design" }?.successValue()?.toIntOrNull()
                ?: return null
        if (full <= 0 || design <= 0) return null
        return (full.toLong() * 100 / design).coerceAtMost(100)
    }

    private fun lgCondition(age: Long): Int = when {
        age >= 80 -> 1
        age >= 50 -> 2
        else -> 3
    }

    private fun lgVotedLimit(path: String, raw: String, metric: String, channel: String): OemMeasurement? {
        val value = raw.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val scope = if (channel == "battery") OemScope.CHARGER else OemScope.INPUT_PORT
        // veneer-primitives.h rounds INT_MAX down to a multiple of ten for a released vote.
        return if (value == 2_147_483_640) OemMeasurement(
            "${metric}_vote",
            path,
            "released",
            OemUnit.NONE,
            OemKind.STATE,
            scope,
            channel,
        ) else OemMeasurement(
            metric,
            path,
            value.toString(),
            OemUnit.MA,
            OemKind.LIMIT,
            scope,
            channel,
        )
    }
}

internal object OtherSonyHealthSource : OemDataSource {
    override val id = "sony_open_devices_health"
    override fun matches(device: OemDevice) = device.isBrand("sony", "sonyericsson")

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val live = access.files(listOf("$BATTERY/charge_full", "$BATTERY/cycle_count"))
        val fallback = live.filter { it.availability != OemAvailability.SUCCESS }
            .map { "$BMS/${it.path.substringAfterLast('/')}" }
        return live + access.files(fallback) + access.files(
            listOf("$SONY_PERSIST/battery_charge_full", "$SONY_PERSIST/battery_cycle_count"),
        )
    }

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull { item ->
        val value = item.successValue()?.toLongOrNull() ?: return@mapNotNull null
        when (item.path) {
            "$BATTERY/charge_full", "$BMS/charge_full" -> value.takeIf { it > 0 }?.let {
                OemMeasurement(
                    "charge_full",
                    item.path,
                    it.toString(),
                    OemUnit.UAh,
                    OemKind.ESTIMATE,
                    batteryStatistic = OemBatteryStatistic.FULL_CHARGE,
                )
            }

            "$BATTERY/cycle_count", "$BMS/cycle_count" -> value.takeIf { it >= 0 }?.let {
                OemMeasurement(
                    "cycle_count",
                    item.path,
                    it.toString(),
                    OemUnit.COUNT,
                    OemKind.COUNTER,
                    batteryStatistic = OemBatteryStatistic.CYCLE_COUNT,
                )
            }

            "$SONY_PERSIST/battery_charge_full" -> value.takeIf { it > 0 }?.let {
                OemMeasurement(
                    "backup_full_charge",
                    item.path,
                    it.toString(),
                    OemUnit.UAh,
                    OemKind.METADATA,
                    note = "Persistent backup. Sample age is unknown.",
                )
            }

            "$SONY_PERSIST/battery_cycle_count" -> value.takeIf { it >= 0 }?.let {
                OemMeasurement(
                    "backup_cycle_count",
                    item.path,
                    it.toString(),
                    OemUnit.COUNT,
                    OemKind.METADATA,
                    note = "Persistent backup. Sample age is unknown.",
                )
            }

            else -> null
        }
    }
}

internal object OtherSonyToneSource : OemDataSource {
    override val id = "sony_tone"
    override fun matches(device: OemDevice) = device.isBrand("sony", "sonyericsson") && device.matchesHardware(
        "tone",
        "kagura",
        "F8331",
        "F8332",
    )

    override fun collect(access: OemReadAccess) = access.files(
        listOf(
            "batt_aging",
            "capacity_raw",
            "charge_now_raw",
            "resistance",
            "voltage_ocv",
            "soc_reporting_ready",
        ).map { "$BMS/$it" } + listOf(
            "lrc_enable",
            "lrc_socmax",
            "lrc_socmin",
            "smart_charging_activation",
            "smart_charging_interruption",
            "smart_charging_status",
        ).map { "$BATTERY/$it" },
    )

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> {
        val gaugeReady = raw.firstOrNull { it.path == "$BMS/soc_reporting_ready" }?.successValue()
        return raw.mapNotNull { item ->
            val value = item.successValue() ?: return@mapNotNull null
            val field = item.path.substringAfterLast('/')
            if (item.path.startsWith("$BMS/") && field != "batt_aging" &&
                (gaugeReady == "0" || (gaugeReady == null && value == "0"))
            ) return@mapNotNull null
            when (item.path) {
                "$BMS/batt_aging" -> value.takeIf { it == "0" || it == "1" }?.let {
                    OemMeasurement("battery_aging_mode", item.path, it, OemUnit.NONE, OemKind.STATE)
                }

                "$BMS/capacity_raw" -> value.toIntOrNull()?.takeIf { it in 0..10_000 }?.let {
                    OemMeasurement(
                        "gauge_raw_soc",
                        item.path,
                        it.toBigDecimal().movePointLeft(2).toPlainString(),
                        OemUnit.PERCENT,
                        OemKind.ESTIMATE,
                    )
                }

                "$BMS/charge_now_raw" -> value.toIntOrNull()?.takeIf { it != Int.MIN_VALUE }?.let {
                    OemMeasurement(
                        "gauge_coulomb_counter",
                        item.path,
                        it.toString(),
                        OemUnit.UAh,
                        OemKind.COUNTER,
                    )
                }

                "$BMS/resistance" -> value.toIntOrNull()?.takeIf { it > 0 }?.let {
                    OemMeasurement("battery_esr", item.path, it.toString(), OemUnit.MICRO_OHM)
                }

                "$BMS/voltage_ocv" -> value.toIntOrNull()?.takeIf { it > 0 }?.let {
                    OemMeasurement("open_circuit_voltage", item.path, it.toString(), OemUnit.UV)
                }

                "$BATTERY/lrc_enable", "$BATTERY/smart_charging_activation",
                "$BATTERY/smart_charging_interruption", "$BATTERY/smart_charging_status",
                -> legacyFlag(
                    item.path,
                    value,
                    field,
                )

                "$BATTERY/lrc_socmin", "$BATTERY/lrc_socmax" -> value.toIntOrNull()
                    ?.takeIf { it in 0..100 }?.let {
                        OemMeasurement(
                            field,
                            item.path,
                            it.toString(),
                            OemUnit.PERCENT,
                            OemKind.LIMIT,
                            OemScope.CHARGER,
                        )
                    }

                else -> null
            }
        }
    }
}

internal object OtherNubiaNx679sSource : OemDataSource {
    override val id = "nubia_nx679s"
    private val adapterTypes =
        setOf("nubia_none", "nubia_30w", "nubia_65w", "nubia_120w", "nubia_165w", "disconnect")

    override fun matches(device: OemDevice) = device.isBrand("nubia", "redmagic") && device.matchesHardware("NX679S")

    override fun collect(access: OemReadAccess) = access.files(
        listOf(
            "soh",
            "resistance",
            "usb_real_type",
            "charger_vdm",
            "float_capacity",
        ).map { "$QCOM_BATTERY/$it" } + listOf("$NUBIA/charger_bypass", "$NUBIA/charge_lcdstatus"),
    )

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull { item ->
        val value = item.successValue() ?: return@mapNotNull null
        when (item.path) {
            "$QCOM_BATTERY/usb_real_type" -> value.takeUnless { it.equals("unknown", true) }?.let {
                OemMeasurement(
                    "usb_protocol",
                    item.path,
                    it,
                    OemUnit.NONE,
                    OemKind.STATE,
                    OemScope.INPUT_PORT,
                )
            }

            "$QCOM_BATTERY/charger_vdm" -> value.takeIf { it in adapterTypes }?.let {
                OemMeasurement(
                    "adapter_class",
                    item.path,
                    it,
                    OemUnit.NONE,
                    OemKind.METADATA,
                    OemScope.CHARGER,
                    note = "Nubia adapter identification class.",
                )
            }

            "$NUBIA/charger_bypass" -> value.takeIf { it == "on" || it == "off" }?.let {
                OemMeasurement(
                    "charging_bypass",
                    item.path,
                    it,
                    OemUnit.NONE,
                    OemKind.STATE,
                    OemScope.CHARGER,
                )
            }

            "$NUBIA/charge_lcdstatus" -> legacyFlag(item.path, value, "charging_lcd_state")

            else -> null
        }
    }
}

internal object OtherFairphone5Source : OemDataSource {
    override val id = "fairphone5_qcom_battmgr"
    override fun matches(device: OemDevice) = device.isBrand("fairphone") && (
        device.matchesHardware("FP5") || device.model.equals(
            "Fairphone 5",
            true,
        )
        )

    override fun collect(access: OemReadAccess) = access.files(
        listOf(
            "charge_full",
            "charge_full_design",
            "charge_counter",
            "charge_now",
        ).map { "$FA5/$it" },
    )

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull { item ->
        val value = item.successValue()?.toLongOrNull() ?: return@mapNotNull null
        val field = item.path.substringAfterLast('/')
        when (item.path) {
            "$FA5/charge_full" -> value.takeIf { it > 0 }?.let {
                OemMeasurement(
                    field,
                    item.path,
                    it.toString(),
                    OemUnit.UAh,
                    OemKind.ESTIMATE,
                    batteryStatistic = OemBatteryStatistic.FULL_CHARGE,
                )
            }

            "$FA5/charge_full_design" -> value.takeIf { it > 0 }?.let {
                OemMeasurement(
                    field,
                    item.path,
                    it.toString(),
                    OemUnit.UAh,
                    OemKind.METADATA,
                    batteryStatistic = OemBatteryStatistic.DESIGN_CHARGE,
                )
            }

            "$FA5/charge_counter", "$FA5/charge_now" -> value.takeIf { it >= 0 }?.let {
                OemMeasurement(
                    "charge_remaining",
                    item.path,
                    it.toString(),
                    OemUnit.UAh,
                    OemKind.ESTIMATE,
                )
            }

            else -> null
        }
    }
}

private fun legacyFlag(path: String, value: String, metric: String, invert: Boolean = false): OemMeasurement? =
    value.takeIf { it == "0" || it == "1" }?.let {
        val state = if (invert) if (it == "0") "1" else "0" else it
        OemMeasurement(metric, path, state, OemUnit.NONE, OemKind.STATE, OemScope.CHARGER)
    }
