package codes.swistak.batterymonitor.monitoring.probe

import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.advancedstats.AdvancedBatteryStatsCollector
import codes.swistak.batterymonitor.advancedstats.PowerSupplyReadPolicy
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.common.readBoundedSysfsText
import java.io.File

internal fun readCapacities(): Pair<Long?, Long?> {
    val device = OemDevice.current()
    val snapshot = AdvancedBatterySnapshot()
    for (supply in listOf("battery", "bms")) {
        for (key in listOf("charge_full", "charge_full_design")) {
            if (!PowerSupplyReadPolicy.allows(supply, key, device)) continue
            val path = "$supply/$key"
            val value = runCatching {
                val file = File("/sys/class/power_supply", path)
                if (file.canRead()) file.readBoundedSysfsText(128)?.trim()?.toLongOrNull() else null
            }.getOrNull()
            if (value != null) {
                snapshot.sysfsLabels.add(path)
                snapshot.sysfsValues.add(value.toString())
            }
        }
    }
    AdvancedBatteryStatsCollector.projectCollectedFields(snapshot, emptyMap())
    return snapshot.fullChargeUah to snapshot.designChargeUah
}
