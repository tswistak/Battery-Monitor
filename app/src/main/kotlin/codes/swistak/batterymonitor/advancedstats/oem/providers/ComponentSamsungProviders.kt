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
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit

internal object ComponentSamsungPmicProvider : OemDataSource {
    override val id = "samsung.pmic_meter"
    private const val PMIC = "/sys/class/pmic"
    private val regFields = (0..7).map { "adc_reg_$it" }
    private val valueFields = (0..7).map { "adc_val_$it" }
    private val register = Regex("0x[0-9a-fA-F]{2}")
    private val displayMeter = Regex("s2dos05-powermeter@[A-Za-z0-9._:-]{1,12}")
    private val buckMeter = Regex("s2mps2[35]-regulator-powermeter@[A-Za-z0-9._:-]{1,12}")

    override fun matches(device: OemDevice) = true

    override fun collect(access: OemReadAccess): List<OemRaw> = buildList {
        access.entries(PMIC).distinct().take(64).forEach { entry ->
            val base = "$PMIC/$entry"
            val (safe, excluded) = when {
                entry == "s2mps19_adc" || entry == "s2mps22_adc" -> {
                    // The value getters assert ADC_EN and ignore register access failures.
                    (
                        regFields + listOf(
                            "adc_mode",
                            "adc_sync_mode",
                        )
                        ) to (valueFields + listOf("adc_en", "power_val_all", "current_val_all"))
                }

                displayMeter.matches(entry) -> {
                    // The other display getters use register results even when I2C fails.
                    listOf("adc_sync_mode") to (
                        valueFields + listOf(
                            "adc_val_all",
                            "adc_mode",
                            "adc_validity",
                            "adc_en",
                        )
                        )
                }

                buckMeter.matches(entry) -> {
                    // The value getters divide by the sample count without checking for zero.
                    (regFields + "adc_en") to (valueFields + "power_val_all")
                }

                else -> return@forEach
            }
            addAll(access.files(safe.map { "$base/$it" }))
            addAll(excluded.map { OemRaw("$base/$it", availability = OemAvailability.EXCLUDED) })
        }
    }

    override fun interpret(raw: List<OemRaw>): List<OemMeasurement> = raw.mapNotNull { item ->
        if (item.availability != OemAvailability.SUCCESS) return@mapNotNull null
        val value = item.value?.trim() ?: return@mapNotNull null
        val field = item.path.substringAfterLast('/')
        val channel = when (field) {
            "adc_mode" -> {
                if (value !in setOf("CURRENT MODE (1)", "POWER MODE (2)")) return@mapNotNull null
                null
            }

            "adc_sync_mode" -> {
                if (value !in setOf("SYNC_MODE (1)", "ASYNC_MODE (2)")) return@mapNotNull null
                null
            }

            "adc_en" -> {
                // A failed control-register read in these versions falls back to disable (0x00).
                if (!value.matches(Regex("ADC enable\\s?\\(0x[0-9a-fA-F]{2}\\)"))) return@mapNotNull null
                null
            }

            in regFields -> {
                if (!register.matches(value)) return@mapNotNull null
                "CH" + field.substringAfterLast('_')
            }

            else -> return@mapNotNull null
        }
        OemMeasurement(
            metric = if (channel == null) field else "adc_regulator_id",
            path = item.path,
            value = value,
            unit = OemUnit.NONE,
            kind = OemKind.METADATA,
            scope = if (channel == null) OemScope.COMPONENT else OemScope.RAIL,
            channel = channel,
        )
    }
}
