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

internal abstract class SystemSettingChargingLimitAdapter(
    override val id: String,
    private val key: String,
    private val fixed: Map<String, Int>,
    private val adaptiveMode: String? = null,
) : ChargingLimitAdapter {
    protected open fun hasKnownTarget(profile: DeviceProfile): Boolean = true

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

            mode.value == adaptiveMode -> ChargingLimitState.NoFixedLimit(NoFixedLimitKind.ADAPTIVE, evidence)

            percent == null -> unavailableSettingRead(id, mode)

            hasKnownTarget(profile) -> ChargingLimitState.Fixed(percent, evidence = evidence)

            else -> ChargingLimitState.Unavailable(
                ChargingLimitUnavailableReason.UNKNOWN_VALUE,
                id,
                protectionEnabled = true,
            )
        }
    }
}

private val nothingLevels = mapOf("2" to 70, "3" to 80, "4" to 90)
private val lenovoLevels = mapOf("1" to 60)

internal object NothingChargingLimitAdapter : SystemSettingChargingLimitAdapter(
    "nothing",
    "nt_battery_health",
    nothingLevels,
    adaptiveMode = "1",
) {
    const val VERSION_PROPERTY = "ro.nothing.version.id"

    fun systemFeatureFor(manufacturer: String): String? =
        "com.nothing.feature".takeIf { manufacturer.equals("Nothing", ignoreCase = true) }

    override fun supports(profile: DeviceProfile) = systemFeatureFor(profile.manufacturer) != null &&
        (profile.hasNothingFeature == true || profile.hasNothingVersion)
}

internal object LenovoChargingLimitAdapter : SystemSettingChargingLimitAdapter(
    "lenovo",
    "battery_protected_charge",
    lenovoLevels,
) {
    override fun supports(profile: DeviceProfile) = profile.manufacturer.equals("Lenovo", true)

    override fun hasKnownTarget(profile: DeviceProfile) = profile.device.equals("PB-6505M", true) &&
        profile.model.equals("Lenovo PB-6505M", true)
}
