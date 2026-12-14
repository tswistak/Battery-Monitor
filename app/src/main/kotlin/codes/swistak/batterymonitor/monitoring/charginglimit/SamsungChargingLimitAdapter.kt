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

internal object SamsungChargingLimitAdapter : ChargingLimitAdapter {
    override val id: String = "samsung"

    private const val PROTECTION_KEY = "protect_battery"
    private const val THRESHOLD_KEY = "battery_protection_threshold"

    override fun supports(profile: DeviceProfile): Boolean = profile.manufacturer.equals("Samsung", ignoreCase = true)

    override fun readState(
        profile: DeviceProfile,
        settings: SettingReader,
        battery: BatteryChargingStateReader,
        powerSupply: PowerSupplyReader,
    ): ChargingLimitState {
        val protect = settings.read(SettingNamespace.GLOBAL, PROTECTION_KEY)
        if (protect !is ReadResult.Value) return unavailableSettingRead(id, protect)

        return when (protect.value) {
            "0" -> noFixedLimit(NoFixedLimitKind.DISABLED, protect)

            "3" -> noFixedLimit(NoFixedLimitKind.PAUSE_AT_FULL, protect)

            "1" -> readEnabledState(profile, settings, protect)

            "2" -> if (profile.oneUiMajor == SLIDER_GENERATION) readEnabledState(profile, settings, protect)
            else unknownValue(protect.value)

            else -> unknownValue(protect.value)
        }
    }

    private const val SLIDER_GENERATION = 8
    private const val LEGACY_LIMIT = 85
    private val legacy = setOf(4, 5)
    private val sliderLevels = listOf(80, 85, 90, 95)

    private val validPercentages = MIN_PLAUSIBLE_OEM_PERCENT..100

    private fun defaultLimit(generation: Int?) = when (generation) {
        in legacy -> LEGACY_LIMIT
        SLIDER_GENERATION -> sliderLevels.first()
        else -> null
    }

    private fun readEnabledState(
        profile: DeviceProfile,
        settings: SettingReader,
        protect: ReadResult.Value<String>,
    ): ChargingLimitState {
        val threshold = settings.read(SettingNamespace.GLOBAL, THRESHOLD_KEY)
        val generation = profile.oneUiMajor
        val percent = when (threshold) {
            is ReadResult.Failed -> null
            is ReadResult.Absent -> defaultLimit(generation)
            is ReadResult.Value -> threshold.value.toIntOrNull()?.takeIf { it.toString() == threshold.value }
        } ?: return unavailableSettingRead(id, threshold).copy(protectionEnabled = true)
        fun unknown(reason: ChargingLimitUnavailableReason) =
            ChargingLimitState.Unavailable(reason, id, THRESHOLD_KEY, protectionEnabled = true)
        return when {
            percent !in validPercentages -> unknown(ChargingLimitUnavailableReason.INVALID_PERCENT)

            generation == SLIDER_GENERATION && percent !in sliderLevels ->
                unknown(ChargingLimitUnavailableReason.INVALID_PERCENT)

            generation in legacy && percent != LEGACY_LIMIT ->
                unknown(ChargingLimitUnavailableReason.CONFLICTING_SIGNALS)

            else -> ChargingLimitState.Fixed(
                percent,
                evidence = chargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, protect, threshold),
                systemManaged = protect.value == "2",
            )
        }
    }

    private fun noFixedLimit(kind: NoFixedLimitKind, vararg reads: ReadResult<*>): ChargingLimitState.NoFixedLimit =
        ChargingLimitState.NoFixedLimit(
            kind,
            chargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, *reads),
        )

    private fun unknownValue(value: String): ChargingLimitState.Unavailable = ChargingLimitState.Unavailable(
        ChargingLimitUnavailableReason.UNKNOWN_VALUE,
        id,
        value,
    )
}
