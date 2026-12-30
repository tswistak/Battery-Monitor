package codes.swistak.batterymonitor.monitoring

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitReading
import kotlinx.coroutines.CoroutineScope
import java.io.PrintWriter

internal class ServiceDiagnostics {
    fun start(context: Context, scope: CoroutineScope, settings: SharedPreferences, current: () -> CurrentSample) = Unit

    fun battery(intent: Intent?, acquiredAt: BatteryMeasurementTime, delivered: Boolean) = Unit

    fun resolved(info: BatteryInfo, limit: ChargingLimitReading, missing: Set<String>) = Unit

    fun stop() = Unit

    @Suppress("FunctionOnlyReturningConstant")
    fun dump(writer: PrintWriter, args: Array<out String>?): Boolean = false
}
