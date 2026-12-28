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
import codes.swistak.batterymonitor.advancedstats.oem.OemDataSource
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.OemKind
import codes.swistak.batterymonitor.advancedstats.oem.OemMeasurement
import codes.swistak.batterymonitor.advancedstats.oem.OemRaw
import codes.swistak.batterymonitor.advancedstats.oem.OemReadAccess
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

private const val BMS = "/sys/class/power_supply/bms"
private const val FULL_SOC_HUNDREDTHS = 10_000
private const val SOC_DECIMAL_PLACES = 2

private const val GEN3_FULL_SOC = 255

internal enum class OnePlusQpnpSource(override val id: String) : OemDataSource {
    LEGACY("oneplus.qpnp_fg"),
    GEN3("oneplus.fg_gen3"),
    ;

    companion object {
        private val sharedPaths = listOf(
            "$BMS/capacity_raw",
            "$BMS/charge_now_raw",
            "$BMS/voltage_ocv",
            "$BMS/resistance",
        )
        private val legacyPaths = sharedPaths + listOf("$BMS/charge_now_error", "$BMS/esr_count")

        private val signedPaths = setOf("$BMS/charge_now_raw", "$BMS/charge_now_error")

        internal fun hasOnePlus2Identifier(device: OemDevice) = device.model.equals("ONE A2003", true) ||
            listOf(device.device, device.product).any { it.equals("OnePlus2", true) }

        private fun detect(access: OemReadAccess): OnePlusQpnpSource? {
            if (!access.device.isBrand("OnePlus")) return null
            return when (access.bmsDriver?.value?.substringAfter('=')) {
                QPNP_FG -> LEGACY
                "qcom,fg-gen3" -> GEN3
                null -> LEGACY.takeIf { hasOnePlus2Identifier(access.device) }
                else -> null
            }
        }

        fun skipIdentifiers(access: OemReadAccess) =
            detect(access) != null || (access.device.isBrand("OnePlus") && hasOnePlus2Identifier(access.device))
    }

    private val paths get() = if (this == GEN3) sharedPaths else legacyPaths

    override fun matches(device: OemDevice) = device.isBrand("OnePlus")

    override fun collect(access: OemReadAccess): List<OemRaw> {
        if (detect(access) != this) return emptyList()
        val readings = access.files(paths)
        // The legacy qpnp-fg cache starts at -EINVAL. A signed charge can legitimately
        // be -22 µAh, so require a matching sentinel in a nonnegative field in this batch.
        val unset = readings.filter { it.successValue() == "-22" }
        val initializing = this == LEGACY && unset.size > 1 && unset.any { it.path !in signedPaths }
        return readings.map { reading ->
            when {
                reading.availability != OemAvailability.SUCCESS -> reading
                initializing && reading in unset -> reading.copy(availability = OemAvailability.NOT_READY)
                measurement(reading) == null -> reading.copy(availability = OemAvailability.MALFORMED)
                else -> reading
            }
        }
    }

    override fun interpret(raw: List<OemRaw>) = raw.mapNotNull(::measurement)

    private fun measurement(raw: OemRaw): OemMeasurement? = when {
        raw.path !in paths -> null

        this == GEN3 && raw.path == "$BMS/capacity_raw" ->
            raw.successValue()?.toIntOrNull()?.takeIf { it in 0..GEN3_FULL_SOC }?.let {
                OemMeasurement("gauge_raw_soc", raw.path, it.toString(), OemUnit.COUNT, OemKind.ESTIMATE)
            }

        this == GEN3 && raw.path == "$BMS/resistance" ->
            raw.successValue()?.toIntOrNull()?.takeIf { it > 0 }?.let {
                OemMeasurement("resistance", raw.path, it.toString(), OemUnit.MICRO_OHM)
            }

        else -> raw.qpnpMeasurement()
    }
}

internal fun OemRaw.qpnpMeasurement(): OemMeasurement? {
    val number = successValue()?.toIntOrNull()?.takeUnless { it == Int.MIN_VALUE } ?: return null
    return when (path) {
        "$BMS/capacity_raw" -> number.takeIf { it in 0..FULL_SOC_HUNDREDTHS }?.let {
            OemMeasurement(
                "gauge_raw_soc",
                path,
                it.toBigDecimal().movePointLeft(SOC_DECIMAL_PLACES).toPlainString(),
                OemUnit.PERCENT,
                OemKind.ESTIMATE,
            )
        }

        "$BMS/charge_now_raw" -> OemMeasurement(
            "gauge_coulomb_counter",
            path,
            number.toString(),
            OemUnit.UAh,
            OemKind.COUNTER,
        )

        "$BMS/charge_now_error" -> OemMeasurement(
            "gauge_charge_error",
            path,
            number.toString(),
            OemUnit.UAh,
            OemKind.ESTIMATE,
        )

        "$BMS/resistance" -> number.takeIf { it > 0 }?.let {
            OemMeasurement("battery_esr", path, it.toString(), OemUnit.MICRO_OHM)
        }

        "$BMS/voltage_ocv" -> number.takeIf { it > 0 }?.let {
            OemMeasurement("open_circuit_voltage", path, it.toString(), OemUnit.UV)
        }

        "$BMS/esr_count" -> number.takeIf { it >= 0 }?.let {
            OemMeasurement("esr_count", path, it.toString(), OemUnit.COUNT, OemKind.COUNTER)
        }

        else -> null
    }
}
