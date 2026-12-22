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
package codes.swistak.batterymonitor.monitoring.power

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.OutcomeReceiver
import android.os.PowerMonitor
import android.os.PowerMonitorReadings
import android.os.SystemClock
import android.os.health.SystemHealthManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.seconds

internal const val FINE_POWER_MONITOR_PERMISSION = "android.permission.ACCESS_FINE_POWER_MONITORS"
internal const val POWER_MONITOR_DISCOVER = "discover"
internal const val POWER_MONITOR_READ = "read"

private fun powerMonitorScope(dispatcher: CoroutineDispatcher = Dispatchers.IO) =
    CoroutineScope(SupervisorJob() + dispatcher)

internal class PowerMonitorReader(private val sdk: Int, private val transport: (String, Boolean) -> Bundle?) {
    suspend fun discover(retry: Boolean = false): PowerMonitorDiscovery = call(POWER_MONITOR_DISCOVER, retry).discovery

    suspend fun read(): PowerMonitorBatch? = readWithStatus().batch

    suspend fun readWithStatus(): PowerMonitorReadResult = call(POWER_MONITOR_READ)

    private suspend fun call(method: String, retry: Boolean = false): PowerMonitorReadResult {
        fun unavailable(status: PowerMonitorStatus) = PowerMonitorReadResult(PowerMonitorDiscovery(status = status))
        if (sdk < 35) return unavailable(PowerMonitorStatus.UNSUPPORTED)
        // A blocked Binder call keeps the lock until it actually returns, even if the UI leaves.
        val work = transportScope.async {
            transportLock.withLock {
                transport(method, retry)?.decodeResult() ?: unavailable(PowerMonitorStatus.PROVIDER_FAILED)
            }
        }
        val timeout = if (method == POWER_MONITOR_READ) PowerMonitorStatus.READ_TIMEOUT else PowerMonitorStatus.TIMEOUT
        return try {
            withTimeoutOrNull(3.seconds) { work.await() } ?: unavailable(timeout)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            unavailable(PowerMonitorStatus.PROVIDER_FAILED)
        } finally {
            // Drop expired waiters so they cannot issue stale requests when the lock becomes free.
            work.cancel()
        }
    }

    private fun Bundle.decodeResult(): PowerMonitorReadResult {
        val counts = requireNotNull(getBundle("counts"))
        val discovery = PowerMonitorDiscovery(
            channels = powerMonitorChannels(),
            available = getBoolean("available"),
            status = PowerMonitorStatus.valueOf(requireNotNull(getString("status"))),
            typeCounts = counts.keySet().associate { it.toInt() to counts.getInt(it) },
            detectionMillis = getLong("detection").takeIf { containsKey("detection") },
            lastDataElapsedMillis = getLong("lastData").takeIf { containsKey("lastData") },
        )
        val samples = BundleCompat.getParcelableArrayList(this, "samples", Bundle::class.java)
            ?: return PowerMonitorReadResult(discovery)
        val batch = PowerMonitorBatch.fromRaw(
            samples.map { sample ->
                PowerMonitorSample(
                    sample.powerMonitorChannel(),
                    sample.getLong("energy"),
                    sample.getLong("source"),
                    sample.getString("identity"),
                )
            },
            getLong("elapsed"),
            getLong("time"),
            discovery.channels,
        )
        return PowerMonitorReadResult(discovery, batch)
    }

    companion object {
        // Diagnostics and Help can create separate readers in the same process.
        private val transportScope = powerMonitorScope()
        private val transportLock = Mutex()

        fun get(context: Context): PowerMonitorReader {
            val app = context.applicationContext
            return PowerMonitorReader(Build.VERSION.SDK_INT) { method, retry ->
                app.contentResolver.call(
                    "content://${app.packageName}.power-monitors".toUri(),
                    method,
                    null,
                    Bundle().apply { putBoolean("retry", retry) },
                )
            }
        }

        fun finePermissionDefined(context: Context): Boolean = Build.VERSION.SDK_INT >= 35 && runCatching {
            context.packageManager.getPermissionInfo(FINE_POWER_MONITOR_PERMISSION, 0)
                .packageName == "android"
        }.getOrDefault(false)

        fun finePermissionGranted(context: Context): Boolean = Build.VERSION.SDK_INT >= 35 &&
            ContextCompat.checkSelfPermission(context, FINE_POWER_MONITOR_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED

        // History already runs in the process that owns the provider and platform connection.
        suspend fun readForHistory(context: Context): PowerMonitorBatch? = if (Build.VERSION.SDK_INT < 35) null
        else PowerMonitorHost.get(context).read(reuseFreshMillis = 1_500)
    }
}

@RequiresApi(35)
internal object PowerMonitorHost {
    private var collector: PowerMonitorCollector<PowerMonitor>? = null

    @Synchronized
    fun get(context: Context): PowerMonitorCollector<PowerMonitor> = collector ?: PowerMonitorCollector(
        platform = AndroidPowerMonitorPlatform(context.applicationContext),
        scope = powerMonitorScope(),
        elapsedNow = SystemClock::elapsedRealtime,
        wallNow = System::currentTimeMillis,
    ).also { collector = it }
}

@RequiresApi(35)
private class AndroidPowerMonitorPlatform(private val context: Context) : PowerMonitorPlatform<PowerMonitor> {
    private val manager: SystemHealthManager
        get() = checkNotNull(context.getSystemService(SystemHealthManager::class.java))

    private val callbackExecutor = Executor(Runnable::run)

    override suspend fun discover(): List<PowerMonitor> = suspendCancellableCoroutine { continuation ->
        manager.getSupportedPowerMonitors(callbackExecutor) { monitors ->
            continuation.resume(monitors)
        }
    }

    override fun channel(monitor: PowerMonitor) = PowerMonitorChannel(monitor.type, monitor.name)

    override suspend fun read(monitors: List<PowerMonitor>): List<PowerMonitorCounter?> =
        suspendCancellableCoroutine { continuation ->
            manager.getPowerMonitorReadings(
                monitors,
                callbackExecutor,
                object : OutcomeReceiver<PowerMonitorReadings, RuntimeException> {
                    override fun onResult(result: PowerMonitorReadings) {
                        val readings = runCatching {
                            monitors.map { monitor ->
                                PowerMonitorCounter(
                                    result.getConsumedEnergy(monitor),
                                    result.getTimestampMillis(monitor),
                                )
                            }
                        }
                        continuation.resumeWith(readings)
                    }

                    override fun onError(error: RuntimeException) {
                        continuation.resumeWithException(error)
                    }
                },
            )
        }
}

internal fun PowerMonitorChannel.toBundle() = Bundle().apply {
    putInt("type", type)
    putString("name", name)
    putString("discriminator", discriminator)
}

private fun Bundle.powerMonitorChannel() = PowerMonitorChannel(
    getInt("type"),
    requireNotNull(getString("name")),
    getString("discriminator"),
)

private fun Bundle.powerMonitorChannels(): List<PowerMonitorChannel> =
    BundleCompat.getParcelableArrayList(this, "channels", Bundle::class.java)
        .orEmpty().map(Bundle::powerMonitorChannel)
