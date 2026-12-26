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

internal object PixelChargingLimitAdapter : ChargingLimitAdapter {
    override val id: String = "pixel"

    const val MODE_KEY = "charge_optimization_mode"
    const val ADAPTIVE_KEY = "adaptive_charging_enabled"
    private const val CHARGING_STATE_LONG_LIFE = 4
    private const val CHARGING_STATE_ADAPTIVE = 5

    override fun supports(profile: DeviceProfile): Boolean =
        profile.manufacturer.equals("Google", ignoreCase = true) && !isGoogleEmulator(profile)

    fun isGoogleEmulator(profile: DeviceProfile): Boolean = profile.model.startsWith("sdk_gphone", ignoreCase = true) ||
        profile.model.startsWith("Android SDK built for", ignoreCase = true) ||
        profile.device.startsWith("generic", ignoreCase = true) ||
        profile.device.startsWith("emu", ignoreCase = true)

    enum class HardwareSignal(val considered: Boolean) {
        UNAVAILABLE(false),
        IGNORED_UNPLUGGED(false),
        UNKNOWN(false),
        NORMAL(true),
        LONG_LIFE(true),
        ADAPTIVE(true),
    }

    fun hardwareSignal(read: ReadResult<BatteryChargingSnapshot>): HardwareSignal {
        val snapshot = (read as? ReadResult.Value)?.value ?: return HardwareSignal.UNAVAILABLE
        return when {
            snapshot.chargingState == 0 -> HardwareSignal.UNAVAILABLE
            !snapshot.plugged -> HardwareSignal.IGNORED_UNPLUGGED
            snapshot.chargingState == CHARGING_STATE_LONG_LIFE -> HardwareSignal.LONG_LIFE
            snapshot.chargingState == CHARGING_STATE_ADAPTIVE -> HardwareSignal.ADAPTIVE
            snapshot.chargingState == 1 -> HardwareSignal.NORMAL
            else -> HardwareSignal.UNKNOWN
        }
    }

    override fun readState(
        profile: DeviceProfile,
        settings: SettingReader,
        battery: BatteryChargingStateReader,
        powerSupply: PowerSupplyReader,
    ): ChargingLimitState {
        val batteryRead = battery.read()
        val mode = settings.read(SettingNamespace.SECURE, MODE_KEY)
        val adaptive = settings.read(SettingNamespace.SECURE, ADAPTIVE_KEY)
        val hardware = hardwareSignal(batteryRead)

        if (hardware == HardwareSignal.LONG_LIFE) {
            if (mode is ReadResult.Value && mode.value == "0") {
                return unavailableConflict()
            }
            return longLifeLimit(batteryRead, mode)
        }

        if (hardware == HardwareSignal.ADAPTIVE) {
            if (mode is ReadResult.Value && mode.value == "1") {
                return unavailableConflict()
            }
            return ChargingLimitState.NoFixedLimit(
                NoFixedLimitKind.ADAPTIVE,
                hardwareEvidence(batteryRead, adaptive),
            )
        }

        return when (mode) {
            is ReadResult.Value -> when (mode.value) {
                "1" -> ChargingLimitState.Fixed(
                    80,
                    evidence = chargingLimitEvidence(
                        ChargingLimitEvidenceKind.CONFIG_SETTING,
                        mode,
                    ),
                )

                "0" -> readNonFixedMode(mode, adaptive)

                else -> unknownValue(mode.value)
            }

            else -> unavailableSettingRead(id, mode)
        }
    }

    fun longLifeLimit(
        battery: ReadResult<BatteryChargingSnapshot>,
        setting: ReadResult<String>,
    ): ChargingLimitState.Fixed = ChargingLimitState.Fixed(
        configuredPercent = 80,
        evidence = hardwareEvidence(battery, setting),
    )

    private fun hardwareEvidence(
        battery: ReadResult<BatteryChargingSnapshot>,
        setting: ReadResult<String>,
    ): ChargingLimitEvidence = if (setting is ReadResult.Value && setting.value == "1") {
        chargingLimitEvidence(ChargingLimitEvidenceKind.SETTING_AND_HARDWARE, battery, setting)
    } else {
        chargingLimitEvidence(ChargingLimitEvidenceKind.HARDWARE_STATE, battery)
    }

    private fun readNonFixedMode(mode: ReadResult.Value<String>, adaptive: ReadResult<String>): ChargingLimitState {
        return when (adaptive) {
            is ReadResult.Value -> when (adaptive.value) {
                "1" -> ChargingLimitState.NoFixedLimit(
                    NoFixedLimitKind.ADAPTIVE,
                    chargingLimitEvidence(
                        ChargingLimitEvidenceKind.CONFIG_SETTING,
                        mode,
                        adaptive,
                    ),
                )

                "0" -> disabled(mode, adaptive)

                else -> unknownValue(adaptive.value)
            }

            is ReadResult.Absent -> disabled(mode, adaptive)

            is ReadResult.Failed -> unavailableSettingRead(id, adaptive)
        }
    }

    private fun disabled(vararg reads: ReadResult<*>): ChargingLimitState.NoFixedLimit =
        ChargingLimitState.NoFixedLimit(
            NoFixedLimitKind.DISABLED,
            chargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, *reads),
        )

    private fun unavailableConflict(): ChargingLimitState.Unavailable = ChargingLimitState.Unavailable(
        ChargingLimitUnavailableReason.CONFLICTING_SIGNALS,
        id,
    )

    private fun unknownValue(value: String): ChargingLimitState.Unavailable = ChargingLimitState.Unavailable(
        ChargingLimitUnavailableReason.UNKNOWN_VALUE,
        id,
        value,
    )
}
