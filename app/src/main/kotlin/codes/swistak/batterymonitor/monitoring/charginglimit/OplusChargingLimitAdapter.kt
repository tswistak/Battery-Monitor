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

internal object OplusChargingLimitAdapter : ChargingLimitAdapter {
    override val id: String = "oplus"

    private const val REGULAR_KEY = "regular_charge_protection_switch_state"
    private const val SMART_KEY = "smart_charge_protection_switch_state"

    private const val LEVEL_KEY = "regular_charge_protection_open_power_level"
    val manufacturers = setOf("oneplus", "oppo", "realme")

    override fun supports(profile: DeviceProfile): Boolean = profile.manufacturer.lowercase() in manufacturers

    override fun readState(
        profile: DeviceProfile,
        settings: SettingReader,
        battery: BatteryChargingStateReader,
        powerSupply: PowerSupplyReader,
    ): ChargingLimitState {
        val regularRead = settings.read(SettingNamespace.SYSTEM, REGULAR_KEY)
        val smartRead = settings.read(SettingNamespace.SYSTEM, SMART_KEY)
        if (regularRead is ReadResult.Failed) return unavailableSettingRead(id, regularRead)
        if (smartRead is ReadResult.Failed) return unavailableSettingRead(id, smartRead)

        if (regularRead !is ReadResult.Value) return unavailableSettingRead(id, regularRead)
        if (smartRead !is ReadResult.Value) return unavailableSettingRead(id, smartRead)
        val regular = regularRead.value
        val smart = smartRead.value
        if (regular != "0" && regular != "1") return unknownValue(regular)
        if (smart != "0" && smart != "1") return unknownValue(smart)

        val evidence = chargingLimitEvidence(
            ChargingLimitEvidenceKind.CONFIG_SETTING,
            regularRead,
            smartRead,
        )
        return when {
            regular == "1" && smart == "1" -> ChargingLimitState.Unavailable(
                ChargingLimitUnavailableReason.CONFLICTING_SIGNALS,
                id,
            )

            regular == "1" -> regularLimit(profile, settings, regularRead, smartRead)

            smart == "1" -> ChargingLimitState.NoFixedLimit(
                NoFixedLimitKind.ADAPTIVE,
                evidence,
            )

            else -> ChargingLimitState.NoFixedLimit(NoFixedLimitKind.DISABLED, evidence)
        }
    }

    private const val FIXED_ROM = 15
    private const val ADJUSTABLE_ROM = 16
    private const val FIXED_LIMIT = 80
    private val sliderLevels = setOf("80", "85", "90", "95", "100")

    private fun regularLimit(
        profile: DeviceProfile,
        settings: SettingReader,
        regular: ReadResult.Value<String>,
        smart: ReadResult.Value<String>,
    ): ChargingLimitState {
        val level = settings.read(SettingNamespace.SYSTEM, LEVEL_KEY)
        val evidence = chargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, regular, smart, level)
        val legacy = profile.oplusMajor == FIXED_ROM
        val adjustable = profile.oplusMajor == ADJUSTABLE_ROM && profile.manufacturer.equals("realme", true) &&
            profile.model.equals("RMX5000", true)
        fun unknown(reason: ChargingLimitUnavailableReason) =
            ChargingLimitState.Unavailable(reason, id, LEVEL_KEY, protectionEnabled = true)
        return when {
            legacy && level is ReadResult.Absent -> ChargingLimitState.Fixed(FIXED_LIMIT, evidence = evidence)

            level !is ReadResult.Value -> unavailableSettingRead(id, level).copy(protectionEnabled = true)

            level.value !in sliderLevels -> unknown(ChargingLimitUnavailableReason.INVALID_PERCENT)

            legacy && level.value != FIXED_LIMIT.toString() -> unknown(
                ChargingLimitUnavailableReason.CONFLICTING_SIGNALS,
            )

            legacy || adjustable -> ChargingLimitState.Fixed(level.value.toInt(), evidence = evidence)

            else -> unknown(ChargingLimitUnavailableReason.UNKNOWN_VALUE)
        }
    }

    private fun unknownValue(value: String): ChargingLimitState.Unavailable = ChargingLimitState.Unavailable(
        ChargingLimitUnavailableReason.UNKNOWN_VALUE,
        id,
        value,
    )
}
