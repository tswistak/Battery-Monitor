/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.diagnostics

import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemReading
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemSensitivity
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import codes.swistak.batterymonitor.advancedstats.oem.isComponentEnergyOrPower
import codes.swistak.batterymonitor.advancedstats.oem.providers.OnePlusQpnpSource
import codes.swistak.batterymonitor.advancedstats.oem.providers.PixelBatterySource
import codes.swistak.batterymonitor.monitoring.BatteryCurrent
import java.text.NumberFormat
import java.util.Locale

internal fun rawOemDiagnosticGroups(snapshots: List<AdvancedBatterySnapshot>): List<DiagnosticGroup> {
    val rows = oemReadings(snapshots).filter { it.raw.value != null }.map { reading ->
        val row = reading.toRow(key = reading.key)
        val excluded = reading.measurements.firstOrNull {
            it.metric == "charge_now" && it.sensitivity == OemSensitivity.RAW
        }
        if (excluded == null) row else row.copy(
            unit = excluded.unit.symbol.orEmpty(),
            validationMessage = R.string.diag_charge_now_inconsistent,
        )
    }
    return if (rows.isEmpty()) emptyList() else listOf(
        DiagnosticGroup(R.string.diag_section_oem_raw, rows, DiagnosticSection.RAW),
    )
}

internal fun interpretedOemDiagnosticGroups(
    snapshots: List<AdvancedBatterySnapshot>,
    display: DiagnosticsFormat,
): List<DiagnosticGroup> {
    val rows = oemReadings(snapshots).flatMap { reading ->
        reading.measurements.mapNotNull { measurement ->
            if (!reading.isPublicInterpretation(measurement)) return@mapNotNull null
            val section = when (measurement.scope) {
                OemScope.RAIL, OemScope.COMPONENT -> DiagnosticSection.COMPONENTS.takeIf {
                    measurement.isComponentEnergyOrPower
                }
                    ?: return@mapNotNull null

                OemScope.CHARGER, OemScope.INPUT_PORT -> DiagnosticSection.CHARGING

                else -> DiagnosticSection.BATTERY
            }
            val key = listOf(
                reading.provider,
                reading.schema,
                measurement.metric,
                measurement.scope.name,
                measurement.channel.orEmpty(),
                measurement.path,
            ).joinToString(" / ")
            Triple(section, measurement, reading.toRow(key, measurement, display))
        }
    }
    val ordered = rows.sortedWith(
        compareBy({ diagnosticMetricOrder(it.second) }, { it.second.metric }, { it.third.rawKey }),
    )
    return ordered.groupBy({ it.first }, { it.third }).map { (section, candidates) ->
        val selected = candidates.groupBy { it.rawKey }.values.mapNotNull { observations ->
            latestObservation(observations.filterNot { it.retained }) ?: latestObservation(
                observations,
            )
        }
        val title = when (section) {
            DiagnosticSection.BATTERY -> R.string.diag_section_oem_battery
            DiagnosticSection.CHARGING -> R.string.diag_section_oem_charging
            else -> R.string.diag_components_oem
        }
        DiagnosticGroup(title, selected, section)
    }
}

internal fun hasOemComponentReadings(snapshots: List<AdvancedBatterySnapshot>): Boolean =
    oemReadings(snapshots).any { reading ->
        reading.measurements.any { measurement ->
            measurement.isComponentEnergyOrPower && reading.isPublicInterpretation(measurement)
        }
    }

private fun diagnosticMetricOrder(measurement: OemMeasurement): Int = when (measurement.kind) {
    OemKind.STATE -> 0

    OemKind.LIMIT -> 4

    else -> when (measurement.unit) {
        OemUnit.PERCENT, OemUnit.UAh, OemUnit.MAh, OemUnit.COUNT -> 1
        OemUnit.UV, OemUnit.MV, OemUnit.UA, OemUnit.MA, OemUnit.WATTS -> 2
        OemUnit.CELSIUS -> 3
        else -> 5
    }
}

private fun oemReadings(snapshots: List<AdvancedBatterySnapshot>): List<OemReading> =
    snapshots.flatMap { it.oemReadings }.groupBy { it.key }.values.map { observations ->
        observations.maxWith(
            compareBy(
                { it.attempt?.elapsedMillis ?: Long.MIN_VALUE },
                { it.attempt?.wallMillis ?: Long.MIN_VALUE },
            ),
        )
    }

private fun OemReading.toRow(
    key: String,
    measurement: OemMeasurement? = null,
    display: DiagnosticsFormat? = null,
): DiagnosticRow {
    val label = measurement?.let { oemMetricLabel(it.metric, provider) } ?: 0
    val unit = measurement?.unit?.symbol
    val timestamp = measurement?.sourceTimestampMillis ?: raw.sourceTimestampMillis
    val sourceClock =
        if (measurement?.sourceTimestampMillis != null) measurement.sourceClock else raw.sourceClock
    val availability = latestAvailability
    val sensitivity = if (raw.sensitivity == OemSensitivity.IDENTIFIER) raw.sensitivity
    else measurement?.sensitivity ?: raw.sensitivity
    return DiagnosticRow(
        label = label,
        rawKey = key,
        value = if (measurement == null) raw.value else formatOemValue(
            measurement,
            checkNotNull(display),
            preserveGaugeUnits = OnePlusQpnpSource.entries.any { it.id == provider },
        ),
        rawValue = raw.value,
        valueLabel = measurement?.let { chargingValueLabel(it, provider) } ?: 0,
        unit = unit ?: "unknown",
        source = measurement?.path ?: raw.path,
        observedAtMillis = raw.time?.wallMillis ?: 0,
        accessMethod = backend.orEmpty(),
        observedElapsedMillis = raw.time?.elapsedMillis,
        checkedAtMillis = attempt?.wallMillis ?: 0,
        checkedElapsedMillis = attempt?.elapsedMillis,
        checkFailed = availability in setOf(OemAvailability.FAILED, OemAvailability.INACCESSIBLE),
        checkUnsupported = availability == OemAvailability.UNSUPPORTED,
        retained = retained || availability == OemAvailability.STALE,
        titleOverride = measurement?.metric?.takeIf { label == 0 },
        oem = DiagnosticOemDetails(
            provider = provider,
            schema = schema,
            status = availability.name.lowercase(Locale.ROOT),
            sensitivity = sensitivity.name.lowercase(Locale.ROOT),
            kind = measurement?.kind?.name?.lowercase(Locale.ROOT),
            scope = measurement?.scope?.name?.lowercase(Locale.ROOT),
            channel = measurement?.channel,
            note = measurement?.note,
            uid = uid,
            sourceTimestampMillis = timestamp,
            sourceClock = timestamp?.let { sourceClock.name.lowercase(Locale.ROOT) },
            durationMillis = measurement?.durationMillis,
            counterEpochMillis = measurement?.counterEpochMillis,
            normalizedValue = measurement?.value ?: componentValues(measurements),
        ),
    )
}

private fun componentValues(measurements: List<OemMeasurement>): String? =
    measurements.filter { it.scope == OemScope.RAIL || it.scope == OemScope.COMPONENT }
        .joinToString("\n") { measurement ->
            val channel = measurement.channel?.let { " [$it]" }.orEmpty()
            val unit = measurement.unit.symbol?.let { " $it" } ?: " (unknown unit)"
            "${measurement.metric}$channel = ${measurement.value}$unit"
        }.takeUnless(String::isEmpty)

private fun formatOemValue(
    measurement: OemMeasurement,
    display: DiagnosticsFormat,
    preserveGaugeUnits: Boolean,
): String {
    val symbol = measurement.unit.symbol
    val number = measurement.value.toBigDecimalOrNull()
    if (number == null || symbol == null || measurement.kind == OemKind.STATE ||
        measurement.sensitivity == OemSensitivity.IDENTIFIER
    ) return measurement.value
    val (value, renderedUnit) = when (measurement.unit) {
        OemUnit.UAh -> if (preserveGaugeUnits) number to symbol else number.movePointLeft(3) to "mAh"

        OemUnit.UA, OemUnit.MA -> {
            val milliAmps = if (measurement.unit == OemUnit.UA) number.movePointLeft(3) else number
            val calibrated =
                if (measurement.scope == OemScope.BATTERY && measurement.kind == OemKind.MEASUREMENT &&
                    measurement.metric in wholeBatteryCurrents
                ) {
                    milliAmps.multiply(display.multiplier.toBigDecimal())
                } else milliAmps
            val current = BatteryCurrent.formatMilliAmps(calibrated.toDouble(), display.locale)
            return "$current\u00A0mA"
        }

        OemUnit.UV -> if (preserveGaugeUnits) number to symbol else number.movePointLeft(6) to "V"

        OemUnit.MV -> number.movePointLeft(3) to "V"

        OemUnit.CELSIUS -> {
            if (display.fahrenheit) {
                number.multiply(1.8.toBigDecimal()).add(32.toBigDecimal()) to "°F"
            } else number to symbol
        }

        else -> number to symbol
    }
    val format = NumberFormat.getNumberInstance(display.locale).apply {
        maximumFractionDigits = value.scale().coerceIn(0, 6)
    }
    val spacing = if (renderedUnit.isEmpty() || renderedUnit == "%") "" else "\u00A0"
    return "${format.format(value)}$spacing$renderedUnit"
}

private val wholeBatteryCurrents = setOf(
    "battery_current",
    "current_now",
    "current_average",
    "current_avg",
    "gauge_current",
    "log_battery_current",
    "samsung_gauge_current",
    "sc27xx_average_current",
)

private val googleStateLabels = mapOf(
    "NORMAL" to R.string.normal,
    "COLD" to R.string.diag_charging_too_cold,
    "HOT" to R.string.diag_charging_too_hot,
    "LONG_LIFE" to R.string.diag_charge_long_life,
    "ADAPTIVE" to R.string.charging_diagnostics_condition_adaptive,
)

private val googlePolicyLabels = mapOf(
    "DEFAULT" to R.string.diag_policy_default,
    "ADAPTIVE_AON" to R.string.diag_google_adaptive_aon,
    "ADAPTIVE_AC" to R.string.diag_policy_adaptive_ac,
    "LONG_LIFE" to R.string.diag_charge_long_life,
    "FORCE_FULL" to R.string.diag_google_force_full,
)

private val googleStageLabels = mapOf(
    "Active" to R.string.diag_google_stage_active,
    "Done" to R.string.diag_google_stage_done,
    "Inactive" to R.string.diag_google_inactive,
    "Disabled" to R.string.diag_google_stage_disabled,
    "Enabled" to R.string.diag_google_stage_enabled,
)

private val qpnpProtectionLabels = mapOf(
    "0" to R.string.diag_qpnp_no_reason,
    "1" to R.string.diag_qpnp_input_overvoltage,
    "2" to R.string.diag_qpnp_presence,
    "3" to R.string.diag_qpnp_timeout,
    "4" to R.string.diag_qpnp_battery_overvoltage,
    "5" to R.string.diag_qpnp_hot,
    "6" to R.string.diag_qpnp_cold,
    "7" to R.string.diag_qpnp_slightly_cold,
    "9" to R.string.diag_qpnp_warm,
)

private fun chargingValueLabel(measurement: OemMeasurement, provider: String): Int {
    val value = measurement.value
    return when (measurement.metric) {
        "google_charging_state" if provider == PixelBatterySource.id -> googleStateLabels[value]

        "google_charging_policy" if provider == PixelBatterySource.id -> googlePolicyLabels[value]

        "google_charge_to_limit" if provider == PixelBatterySource.id && value == "0" -> R.string.diag_google_inactive

        "charge_stage" if provider == PixelBatterySource.id -> googleStageLabels[value]

        "qpnp_protection_reason" -> qpnpProtectionLabels[value]

        "samsung_full_capacity_enable", "samsung_soc_recharge", "samsung_full_capacity_event",
        "qpnp_battery_user_allowed", "qpnp_input_user_allowed", "qpnp_aicl_complete",
        -> when (value) {
            "true", "1" -> R.string.yes
            "false", "0" -> R.string.diag_no
            else -> 0
        }

        else -> 0
    } ?: 0
}

private fun oemMetricLabel(metric: String, provider: String): Int = when (metric) {
    "google_charging_state" -> R.string.diag_google_charging_state

    "google_charging_policy" -> R.string.diag_google_charging_policy

    "google_charging_speed" -> R.string.diag_google_charging_speed

    "google_charge_to_limit" -> R.string.diag_google_charge_to_limit

    "charge_limit" if provider == PixelBatterySource.id -> R.string.diag_google_charge_limit

    "samsung_protect_battery_mode" -> R.string.diag_samsung_protect_battery_mode

    "samsung_maximum_protection_threshold" -> R.string.diag_samsung_maximum_protection_threshold

    "samsung_protection_threshold" -> R.string.diag_samsung_protection_threshold

    "samsung_full_capacity_enable" -> R.string.diag_samsung_full_capacity_enable

    "samsung_full_capacity_threshold" -> R.string.diag_samsung_full_capacity_threshold

    "samsung_soc_recharge" -> R.string.diag_samsung_soc_recharge

    "samsung_full_capacity_event" -> R.string.diag_samsung_full_capacity_event

    "qpnp_battery_user_allowed" -> R.string.diag_qpnp_battery_user_allowed

    "qpnp_input_user_allowed" -> R.string.diag_qpnp_input_user_allowed

    "qpnp_aicl_complete" -> R.string.diag_qpnp_aicl_complete

    "qpnp_aicl_limit" -> R.string.diag_qpnp_aicl_limit

    "qpnp_thermal_level" -> R.string.diag_qpnp_thermal_level

    "qpnp_protection_reason" -> R.string.diag_qpnp_protection_reason

    "battery_temperature", "log_battery_temperature", "temperature" -> R.string.current_temperature

    "battery_voltage", "log_battery_voltage", "voltage", "voltage_now" -> R.string.current_voltage

    "charging_type", "chr_type", "log_charger_type" -> R.string.diag_charge_type

    "charging_enabled" -> R.string.diag_charging_input_enabled

    "charger_highspeed" -> R.string.diag_fast_charging

    "charge_counter", "charge_remaining", "gauge_charge_counter",
    "log_remaining_charge", "remaining_charge",
    -> R.string.diag_field_charge_counter

    "charge_time_remaining", "log_ttf", "time_to_full" -> R.string.diag_field_charge_time_remaining

    "charging_policy" -> R.string.diag_field_charging_policy

    "charging_state", "log_charging_status" -> R.string.diag_field_charging_state

    "current_average", "current_avg", "sc27xx_average_current" -> R.string.diag_field_current_average

    "battery_current", "current_now", "log_battery_current" -> R.string.diag_field_current_now

    "battery_cycle_count", "cycle_count", "gauge_cycle_count", "log_cycle_count" -> R.string.diag_field_cycle_count

    "charge_full_design", "design_charge", "design_charge_capacity",
    "log_design_charge",
    -> R.string.diag_field_design_capacity

    "equivalent_discharge_cycles" -> R.string.diag_field_equivalent_discharge_cycles

    "charge_full", "full_charge", "full_charge_capacity", "log_full_charge",
    "reported_full_charge",
    -> R.string.diag_field_full_charge_capacity

    "log_soc", "log_state_of_charge", "reported_capacity", "soc",
    "state_of_charge",
    -> R.string.diag_field_reported_capacity

    "battery_soh", "state_of_health" -> R.string.diag_field_state_of_health

    "input_current" -> R.string.diag_input_current

    "input_current_limit" -> R.string.diag_input_current_limit

    "input_voltage" -> R.string.diag_input_voltage

    "input_voltage_limit" -> R.string.diag_input_voltage_limit

    "accumulated_charge" -> R.string.diag_oem_field_accumulated_charge

    "act_impedance" -> R.string.diag_oem_field_act_impedance

    "active_usb_port" -> R.string.diag_oem_field_active_usb_port

    "adapter_class" -> R.string.diag_oem_field_adapter_class

    "asus_adapter_detected" -> R.string.diag_oem_field_asus_adapter_detected

    "authenticate" -> R.string.diag_oem_field_authenticate

    "average_battery_voltage" -> R.string.diag_oem_field_average_battery_voltage

    "backup_cycle_count" -> R.string.diag_oem_field_backup_cycle_count

    "backup_full_charge" -> R.string.diag_oem_field_backup_full_charge

    "batt_wpc_temp" -> R.string.diag_oem_field_batt_wpc_temp

    "battery_aging_mode" -> R.string.diag_oem_field_battery_aging_mode

    "battery_brand" -> R.string.diag_oem_field_battery_brand

    "battery_charge_current_limit", "battery_charge_current_limit_vote" ->
        R.string.diag_oem_field_battery_charge_current_limit

    "battery_chem_id" -> R.string.diag_oem_field_battery_chem_id

    "battery_esr" -> R.string.diag_oem_field_battery_esr

    "battery_first_usage_date", "first_usage_date", "first_use_date" -> R.string.diag_oem_field_battery_first_usage_date

    "battery_id_voltage" -> R.string.diag_oem_field_battery_id_voltage

    "battery_manu_date", "manufacturing_date" -> R.string.diag_oem_field_battery_manu_date

    "BatteryNotify", "battery_notify_code", "notify_code" -> R.string.diag_oem_field_battery_notify_code

    "battery_type" -> R.string.diag_oem_field_battery_type

    "battery_ui_cc" -> R.string.diag_oem_field_battery_ui_cc

    "battery_ui_soh" -> R.string.diag_oem_field_battery_ui_soh

    "battery_used_flag" -> R.string.diag_oem_field_battery_used_flag

    "bcc_gauge_current" -> R.string.diag_oem_field_bcc_gauge_current

    "boot_open_circuit_voltage" -> R.string.diag_oem_field_boot_open_circuit_voltage

    "bypass_stop_charging" -> R.string.diag_oem_field_bypass_stop_charging

    "cable_e_marker" -> R.string.diag_oem_field_cable_e_marker

    "capacity_retention" -> R.string.diag_oem_field_capacity_retention

    "cc_report" -> R.string.diag_oem_field_cc_report

    "cell_count" -> R.string.diag_oem_field_cell_count

    "cell_voltage" -> R.string.diag_oem_field_cell_voltage

    "charge_deadline" -> R.string.diag_oem_field_charge_deadline

    "charge_done", "charging_complete" -> R.string.diag_oem_field_charge_done

    "charge_learning_state" -> R.string.diag_oem_field_charge_learning_state

    "charge_limit" -> R.string.diag_oem_field_charge_limit

    "charge_limit_enabled" -> R.string.diag_oem_field_charge_limit_enabled

    "charge_stage" -> R.string.diag_oem_field_charge_stage

    "charge_technology" -> R.string.diag_oem_field_charge_technology

    "charger_adc_battery_current" -> R.string.diag_oem_field_charger_adc_battery_current

    "charger_adc_input_voltage" -> R.string.diag_oem_field_charger_adc_input_voltage

    "charger_class" -> R.string.diag_oem_field_charger_class

    "charger_full_state" -> R.string.diag_oem_field_charger_full_state

    "charger_incompatible" -> R.string.diag_oem_field_charger_incompatible

    "charger_power_bucket_count" -> R.string.diag_oem_field_charger_power_bucket_count

    "charging_bypass" -> R.string.diag_oem_field_charging_bypass

    "charging_exposure" -> R.string.diag_oem_field_charging_exposure

    "charging_lcd_state" -> R.string.diag_oem_field_charging_lcd_state

    "charging_speed" -> R.string.diag_oem_field_charging_speed

    "charging_stage" -> R.string.diag_oem_field_charging_stage

    "charging_suspended" -> R.string.diag_oem_field_charging_suspended

    "chg_temp" -> R.string.diag_oem_field_chg_temp

    "chip_ok" -> R.string.diag_oem_field_chip_ok

    "deep_discharge_count" -> R.string.diag_oem_field_deep_discharge_count

    "device_charge_power_limit" -> R.string.diag_oem_field_device_charge_power_limit

    "discharging_exposure" -> R.string.diag_oem_field_discharging_exposure

    "eis_charging_state" -> R.string.diag_oem_field_eis_charging_state

    "esr_actual" -> R.string.diag_oem_field_esr_actual

    "esr_count" -> R.string.diag_oem_field_esr_count

    "esr_nominal" -> R.string.diag_oem_field_esr_nominal

    "fast_charge_current_limit" -> R.string.diag_oem_field_fast_charge_current_limit

    "fast_chg_type" -> R.string.diag_oem_field_fast_chg_type

    "fcp_status" -> R.string.diag_oem_field_fcp_status

    "ffc_enable" -> R.string.diag_oem_field_ffc_enable

    "filtered_soc" -> R.string.diag_oem_field_filtered_soc

    "float_voltage_limit" -> R.string.diag_oem_field_float_voltage_limit

    "gauge_charge_error" -> R.string.diag_oem_field_gauge_charge_error

    "gauge_coulomb_counter" -> R.string.diag_oem_field_gauge_coulomb_counter

    "gauge_current", "samsung_gauge_current" -> R.string.diag_oem_field_gauge_current

    "gauge_delta_charge" -> R.string.diag_oem_field_gauge_delta_charge

    "gauge_full_charge" -> R.string.diag_oem_field_gauge_full_charge

    "gauge_full_charge_limit" -> R.string.diag_oem_field_gauge_full_charge_limit

    "gauge_pack_voltage_estimate" -> R.string.diag_oem_field_gauge_pack_voltage_estimate

    "gauge_qmax" -> R.string.diag_oem_field_gauge_qmax

    "gauge_qmax_candidate" -> R.string.diag_oem_field_gauge_qmax_candidate

    "gauge_raw_soc" -> R.string.diag_oem_field_gauge_raw_soc

    "gauge_remaining_charge" -> R.string.diag_oem_field_gauge_remaining_charge

    "gauge_reported_design_charge" -> R.string.diag_oem_field_gauge_reported_design_charge

    "gauge_reported_full_charge" -> R.string.diag_oem_field_gauge_reported_full_charge

    "gauge_soc", "gauge_state_of_charge" -> R.string.diag_oem_field_gauge_soc

    "gauge_soh" -> R.string.diag_oem_field_gauge_soh

    "gauge_temperature" -> R.string.diag_oem_field_gauge_temperature

    "gauge_type" -> R.string.diag_oem_field_gauge_type

    "gauge_unfiltered_soc" -> R.string.diag_oem_field_gauge_unfiltered_soc

    "gauge_unusable_charge" -> R.string.diag_oem_field_gauge_unusable_charge

    "gauge_voltage" -> R.string.diag_oem_field_gauge_voltage

    "health_get_cal_state" -> R.string.diag_oem_field_health_get_cal_state

    "health_indi_cap" -> R.string.diag_oem_field_health_indi_cap

    "health_safety_margin" -> R.string.diag_oem_field_health_safety_margin

    "historic_soh_date" -> R.string.diag_oem_field_historic_soh_date

    "hv_charger_status" -> R.string.diag_oem_field_hv_charger_status

    "hv_wc_charger_status" -> R.string.diag_oem_field_hv_wc_charger_status

    "i2c_error_count" -> R.string.diag_oem_field_i2c_error_count

    "isc_alert_level" -> R.string.diag_oem_field_isc_alert_level

    "jeita_chg_index" -> R.string.diag_oem_field_jeita_chg_index

    "lg_battery_condition" -> R.string.diag_oem_field_lg_battery_condition

    "log_battery_voltage_limit" -> R.string.diag_oem_field_log_battery_voltage_limit

    "log_reserve_soc" -> R.string.diag_oem_field_log_reserve_soc

    "log_ui_soc", "ui_state_of_charge" -> R.string.diag_oem_field_log_ui_soc

    "log_ui_ttf" -> R.string.diag_oem_field_log_ui_ttf

    "lrc_enable" -> R.string.diag_oem_field_lrc_enable

    "lrc_socmax" -> R.string.diag_oem_field_lrc_socmax

    "lrc_socmin" -> R.string.diag_oem_field_lrc_socmin

    "minimum_gauge_voltage" -> R.string.diag_oem_field_minimum_gauge_voltage

    "modeled_battery_resistance" -> R.string.diag_oem_field_modeled_battery_resistance

    "moisture_detection_status" -> R.string.diag_oem_field_moisture_detection_status

    "mt6375_coulomb_accumulator", "sc27xx_coulomb_accumulator" -> R.string.diag_oem_field_mt6375_coulomb_accumulator

    "parallel_cells_available" -> R.string.diag_oem_field_parallel_cells_available

    "parallel_cells_total" -> R.string.diag_oem_field_parallel_cells_total

    "pd_type" -> R.string.diag_oem_field_pd_type

    "pmic_input_voltage" -> R.string.diag_oem_field_pmic_input_voltage

    "power_metrics_interval" -> R.string.diag_oem_field_power_metrics_interval

    "power_metrics_polling_rate" -> R.string.diag_oem_field_power_metrics_polling_rate

    "power_role" -> R.string.diag_oem_field_power_role

    "ppschg_ing" -> R.string.diag_oem_field_ppschg_ing

    "protocol_type" -> R.string.diag_oem_field_protocol_type

    "ptim_current" -> R.string.diag_oem_field_ptim_current

    "Pump_Express" -> R.string.diag_oem_field_pump_express

    "quick_charge_type" -> R.string.diag_oem_field_quick_charge_type

    "real_type" -> R.string.diag_oem_field_real_type

    "resistance" -> R.string.diag_oem_field_resistance

    "resistance_avg" -> R.string.diag_oem_field_resistance_avg

    "resistance_id" -> R.string.diag_oem_field_resistance_id

    "reverse_chg_type" -> R.string.diag_oem_field_reverse_chg_type

    "reverse_wireless_chg_state" -> R.string.diag_oem_field_reverse_wireless_chg_state

    "samsung_battery_cycle" -> R.string.diag_oem_field_samsung_battery_cycle

    "samsung_cisd_wire_count" -> R.string.diag_oem_field_samsung_cisd_wire_count

    "samsung_fg_cycle" -> R.string.diag_oem_field_samsung_fg_cycle

    "samsung_gauge_asoc" -> R.string.diag_oem_field_samsung_gauge_asoc

    "android_estimated" -> R.string.diag_android_estimated

    "android_learned" -> R.string.diag_android_learned

    "android_min" -> R.string.diag_android_min

    "android_max" -> R.string.diag_android_max

    "samsung_llb_man" -> R.string.diag_llb_man

    "samsung_llb_cal" -> R.string.diag_llb_cal

    "miui_cycles" -> R.string.diag_miui_cycles

    "qg_power_limit" -> R.string.diag_qg_power_limit

    "samsung_saved_asoc" -> R.string.diag_oem_field_samsung_saved_asoc

    "samsung_saved_bsoh" -> R.string.diag_oem_field_samsung_saved_bsoh

    "scp_status" -> R.string.diag_oem_field_scp_status

    "selected_cycle_bucket_count" -> R.string.diag_oem_field_selected_cycle_bucket_count

    "session_adapter_type" -> R.string.diag_oem_field_session_adapter_type

    "slave_chg_temp" -> R.string.diag_oem_field_slave_chg_temp

    "slow_chg_en" -> R.string.diag_oem_field_slow_chg_en

    "smart_charging_activation" -> R.string.diag_oem_field_smart_charging_activation

    "smart_charging_interruption" -> R.string.diag_oem_field_smart_charging_interruption

    "smart_charging_status" -> R.string.diag_oem_field_smart_charging_status

    "smoothed_state_of_charge" -> R.string.diag_oem_field_smoothed_state_of_charge

    "soa_alert_level" -> R.string.diag_oem_field_soa_alert_level

    "soh_report" -> R.string.diag_oem_field_soh_report

    "Thermal_throttle" -> R.string.diag_oem_field_thermal_throttle

    "ti_battery_present" -> R.string.diag_oem_field_ti_battery_present

    "ti_reg_status" -> R.string.diag_oem_field_ti_reg_status

    "ti_vbus_present" -> R.string.diag_oem_field_ti_vbus_present

    "time_to_empty" -> R.string.diag_oem_field_time_to_empty

    "time_to_empty_avg" -> R.string.diag_oem_field_time_to_empty_avg

    "time_to_full_avg" -> R.string.diag_oem_field_time_to_full_avg

    "typec_burn" -> R.string.diag_oem_field_typec_burn

    "typec_cc_orientation" -> R.string.diag_oem_field_typec_cc_orientation

    "typec_mode" -> R.string.diag_oem_field_typec_mode

    "unscaled_gauge_full_charge" -> R.string.diag_oem_field_unscaled_gauge_full_charge

    "usb_input_current_limit", "usb_input_current_limit_vote" -> R.string.diag_oem_field_usb_input_current_limit

    "usb_input_suspended" -> R.string.diag_oem_field_usb_input_suspended

    "usb_protocol" -> R.string.diag_oem_field_usb_protocol

    "usb_real_type" -> R.string.diag_oem_field_usb_real_type

    "usb_status" -> R.string.diag_oem_field_usb_status

    "usb_temp" -> R.string.diag_oem_field_usb_temp

    "voocchg_ing" -> R.string.diag_oem_field_voocchg_ing

    "warm_term" -> R.string.diag_oem_field_warm_term

    "wc_status" -> R.string.diag_oem_field_wc_status

    "wired_online" -> R.string.diag_oem_field_wired_online

    "wireless_charging_type", "wireless_type" -> R.string.diag_oem_field_wireless_charging_type

    "wireless_input_current_limit", "wireless_input_current_limit_vote" ->
        R.string.diag_oem_field_wireless_input_current_limit

    "wireless_pad_class_count" -> R.string.diag_oem_field_wireless_pad_class_count

    "wireless_status_keep" -> R.string.diag_oem_field_wireless_status_keep

    "wls_otg_status" -> R.string.diag_oem_field_wls_otg_status

    "log_open_circuit_voltage", "open_circuit_voltage", "voltage_ocv" -> R.string.diag_open_circuit_voltage

    else -> 0
}
