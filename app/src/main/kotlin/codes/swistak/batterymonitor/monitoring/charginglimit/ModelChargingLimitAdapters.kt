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

internal abstract class ModelChargingLimitAdapter(
    override val id: String,
    private val key: String,
    private val fixed: Map<String, Int>,
) : ChargingLimitAdapter {
    override fun readState(
        profile: DeviceProfile,
        settings: SettingReader,
        battery: BatteryChargingStateReader,
        powerSupply: PowerSupplyReader,
    ): ChargingLimitState {
        val mode = settings.read(SettingNamespace.SYSTEM, key)
        if (mode !is ReadResult.Value) return unavailableSettingRead(id, mode)
        val evidence = chargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, mode)
        val percent = fixed[mode.value]
        return when {
            mode.value == "0" -> ChargingLimitState.NoFixedLimit(NoFixedLimitKind.DISABLED, evidence)
            percent != null -> ChargingLimitState.Fixed(percent, evidence = evidence)
            else -> unavailableSettingRead(id, mode)
        }
    }
}

private const val NOTHING_SDK = 36
private const val LENOVO_SDK = 28
private val nothingLevels = mapOf("2" to 70, "3" to 80)
private val lenovoLevels = mapOf("1" to 60)

internal object NothingChargingLimitAdapter : ModelChargingLimitAdapter(
    "nothing",
    "nt_battery_health",
    nothingLevels,
) {
    fun systemFeatureFor(manufacturer: String): String? =
        "com.nothing.feature".takeIf { manufacturer.equals("Nothing", ignoreCase = true) }

    override fun supports(profile: DeviceProfile) = systemFeatureFor(profile.manufacturer) != null &&
        profile.sdkInt == NOTHING_SDK && profile.hasNothingFeature &&
        profile.device.equals("Asteroids", true) && profile.model.equals("A059P", true)
}

internal object LenovoChargingLimitAdapter : ModelChargingLimitAdapter(
    "lenovo",
    "battery_protected_charge",
    lenovoLevels,
) {
    override fun supports(profile: DeviceProfile) = profile.manufacturer.equals("Lenovo", true) &&
        profile.sdkInt == LENOVO_SDK && profile.device.equals("PB-6505M", true) &&
        profile.model.equals("Lenovo PB-6505M", true)
}
