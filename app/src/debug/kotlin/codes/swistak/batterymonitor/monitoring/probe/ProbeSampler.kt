package codes.swistak.batterymonitor.monitoring.probe

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import codes.swistak.batterymonitor.monitoring.BatteryCurrent
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import codes.swistak.batterymonitor.monitoring.BatteryMeasurementTime
import codes.swistak.batterymonitor.monitoring.CurrentSample
import codes.swistak.batterymonitor.monitoring.charge.ChargeSettings
import codes.swistak.batterymonitor.monitoring.charginglimit.ChargingLimitReading
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.PrintWriter
import kotlin.time.Duration.Companion.milliseconds

private const val SAMPLE_INTERVAL_MS = 5_000L

internal class ProbeSampler(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private val samples = ProbeSamples()
    private var job: Job? = null
    private var broadcast: ProbeFields? = null
    private var broadcastAt: Long? = null
    private var presentation: Presentation? = null

    private class Presentation(val info: BatteryInfo, val limit: ChargingLimitReading, val missing: Set<String>)

    fun battery(intent: Intent?, acquiredAt: BatteryMeasurementTime, delivered: Boolean) {
        val repeated = !delivered && broadcast != null
        if (job == null || intent == null || repeated) return
        broadcast = runCatching { ProbeFields().apply { addBroadcast(intent) } }.getOrNull()
        broadcastAt = acquiredAt.elapsedMillis
    }

    fun resolved(info: BatteryInfo, limit: ChargingLimitReading, missing: Set<String>) {
        if (job != null) presentation = Presentation(info, limit, missing)
    }

    fun start(context: Context, scope: CoroutineScope, settings: SharedPreferences, current: () -> CurrentSample) {
        if (job != null) return
        val startedAt = clock()
        val system = ProbeSystem(context.applicationContext)
        val capacities by lazy { readCapacities() }
        startSampling(scope) { elapsed ->
            val fields = ProbeFields(broadcast)
            broadcastAt?.let { fields.put("broadcastAgeMs", elapsed - it) }
            val state = presentation
            val info = state?.info
            if (state != null) fields.addPresentation(state.info, state.missing, state.limit, elapsed)
            fields.addCurrent(current(), BatteryCurrent.appliedMultiplier, info?.voltage, elapsed, startedAt)
            val remaining = info?.remainingChargeUah
            val source = info?.fieldSources?.get("charge_counter")
            val counterAt = info?.fieldMeasurementTimes?.get("charge_counter")?.elapsedMillis
            withContext(Dispatchers.IO) {
                val live = system.collect(elapsed)
                if (live.isEmpty()) return@withContext null
                fields.include(live)
                if (remaining != null) {
                    fields.addCounter(remaining, source, counterAt?.let { elapsed - it }, ChargeSettings.read(settings))
                }
                fields.put("fullChargeUah", capacities.first)
                fields.put("designChargeUah", capacities.second)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    fields.addMonitors(PowerMonitorHost.get(context).cached(), elapsed)
                }
                ProbeFields.Prepared(fields)
            }
        }
    }

    internal fun startSampling(scope: CoroutineScope, acquire: suspend (Long) -> ProbeFields.Prepared?) {
        if (job != null) return
        job = scope.launch {
            while (isActive) {
                val elapsed = clock()
                try {
                    val fields = acquire(elapsed)
                    ensureActive()
                    if (fields != null) samples.publish(elapsed, fields)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: RuntimeException) {
                }
                delay(SAMPLE_INTERVAL_MS.milliseconds)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        broadcast = null
        broadcastAt = null
        presentation = null
        samples.clear()
    }

    fun dump(writer: PrintWriter, args: Array<out String>?): Boolean {
        val line = samples.response(args, clock()) ?: return false
        writer.println(line)
        return true
    }
}
