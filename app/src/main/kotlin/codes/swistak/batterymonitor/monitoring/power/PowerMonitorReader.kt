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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val FINE_POWER_MONITOR_PERMISSION = "android.permission.ACCESS_FINE_POWER_MONITORS"
internal const val POWER_MONITOR_DISCOVER = "discover"
internal const val POWER_MONITOR_READ = "read"

internal class PowerMonitorReader private constructor(private val context: Context) {
    suspend fun discover(retry: Boolean = false): PowerMonitorDiscovery {
        val result = call(POWER_MONITOR_DISCOVER, retry) ?: return PowerMonitorDiscovery()
        return PowerMonitorDiscovery(
            result.powerMonitorChannels(),
            result.getBoolean("available")
        )
    }

    suspend fun read(): PowerMonitorBatch? {
        val result = call(POWER_MONITOR_READ) ?: return null
        val samples = BundleCompat.getParcelableArrayList(result, "samples", Bundle::class.java)
            ?: return null
        return PowerMonitorBatch.fromRaw(
            samples.map { sample ->
                PowerMonitorSample(
                    sample.powerMonitorChannel(),
                    sample.getLong("energy"),
                    sample.getLong("source"),
                    sample.getString("identity")
                )
            },
            result.getLong("elapsed"),
            result.getLong("time"),
            result.powerMonitorChannels()
        )
    }

    private suspend fun call(method: String, retry: Boolean = false): Bundle? {
        if (Build.VERSION.SDK_INT < 35) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.call(
                    "content://${context.packageName}.power-monitors".toUri(), method,
                    null, Bundle().apply { putBoolean("retry", retry) }
                )
            }.getOrNull()
        }
    }

    companion object {
        fun get(context: Context) = PowerMonitorReader(context.applicationContext)

        fun finePermissionDefined(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 35 && runCatching {
                context.packageManager.getPermissionInfo(FINE_POWER_MONITOR_PERMISSION, 0)
                    .packageName == "android"
            }.getOrDefault(false)

        fun finePermissionGranted(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 35 &&
                    ContextCompat.checkSelfPermission(context, FINE_POWER_MONITOR_PERMISSION) ==
                    PackageManager.PERMISSION_GRANTED

        // History already runs in the process that owns the provider and platform connection.
        suspend fun readForHistory(context: Context): PowerMonitorBatch? =
            if (Build.VERSION.SDK_INT < 35) null
            else PowerMonitorHost.get(context).read(reuseFreshMillis = 1_500)
    }
}

@RequiresApi(35)
internal object PowerMonitorHost {
    private var collector: PowerMonitorCollector<PowerMonitor>? = null

    @Synchronized
    fun get(context: Context): PowerMonitorCollector<PowerMonitor> =
        collector ?: PowerMonitorCollector(
            platform = AndroidPowerMonitorPlatform(context.applicationContext),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            elapsedNow = SystemClock::elapsedRealtime,
            wallNow = System::currentTimeMillis
        ).also { collector = it }
}

@RequiresApi(35)
private class AndroidPowerMonitorPlatform(private val context: Context) :
    PowerMonitorPlatform<PowerMonitor> {
    private val manager: SystemHealthManager
        get() = checkNotNull(context.getSystemService(SystemHealthManager::class.java))

    private val callbackExecutor = Executor(Runnable::run)

    override suspend fun discover(): List<PowerMonitor> =
        suspendCancellableCoroutine { continuation ->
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
                                    result.getTimestampMillis(monitor)
                                )
                            }
                        }
                        continuation.resumeWith(readings)
                    }

                    override fun onError(error: RuntimeException) {
                        continuation.resumeWithException(error)
                    }
                }
            )
        }
}

internal fun PowerMonitorChannel.toBundle() = Bundle().apply {
    putInt("type", type)
    putString("name", name)
    putString("discriminator", discriminator)
}

private fun Bundle.powerMonitorChannel() =
    PowerMonitorChannel(
        getInt("type"),
        requireNotNull(getString("name")),
        getString("discriminator")
    )

private fun Bundle.powerMonitorChannels(): List<PowerMonitorChannel> =
    BundleCompat.getParcelableArrayList(this, "channels", Bundle::class.java)
        .orEmpty().map(Bundle::powerMonitorChannel)
