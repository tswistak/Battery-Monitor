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

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.common.PrivilegedShellExecutor
import codes.swistak.batterymonitor.common.readBoundedSysfsText
import java.io.File

internal class AndroidSettingReader(
    context: Context,
    private val privilegedAccessEnabled: () -> Boolean,
    private val privilegedCommand: (String) -> String?,
) : SettingReader {
    private val contentResolver = context.applicationContext.contentResolver
    private val packageManager = context.applicationContext.packageManager

    override fun read(namespace: SettingNamespace, key: String): ReadResult<String> =
        readWithFallback(namespace, key) { direct ->
            readSettingWithPrivilegedFallback(direct, privilegedAccessEnabled(), namespace, key, privilegedCommand)
        }

    internal fun readWithFallback(
        namespace: SettingNamespace,
        key: String,
        fallback: (ReadResult<String>) -> ReadResult<String>,
    ): ReadResult<String> {
        if (namespace == SettingNamespace.LINEAGE_SYSTEM) {
            return readTrustedLineageSetting(
                trustedProvider = { DeviceProfileSignals.lineageProvider(packageManager) },
                direct = { readDirect(namespace, key) },
                privileged = fallback,
            )
        }
        val direct = readDirect(namespace, key)
        return direct as? ReadResult.Value ?: fallback(direct)
    }

    private fun readDirect(namespace: SettingNamespace, key: String): ReadResult<String> {
        return try {
            val value = when (namespace) {
                SettingNamespace.SECURE -> Settings.Secure.getString(contentResolver, key)
                SettingNamespace.GLOBAL -> Settings.Global.getString(contentResolver, key)
                SettingNamespace.SYSTEM -> Settings.System.getString(contentResolver, key)
                SettingNamespace.LINEAGE_SYSTEM -> return readLineageSystem(key)
            }
            if (value == null) {
                ReadResult.Absent(ReadSource.CONTENT_RESOLVER)
            } else {
                ReadResult.Value(value, ReadSource.CONTENT_RESOLVER)
            }
        } catch (_: SecurityException) {
            ReadResult.Failed(
                ReadFailureReason.ACCESS_DENIED,
                ReadSource.CONTENT_RESOLVER,
            )
        } catch (_: Throwable) {
            ReadResult.Failed(ReadFailureReason.EXCEPTION, ReadSource.CONTENT_RESOLVER)
        }
    }

    private fun readLineageSystem(key: String): ReadResult<String> {
        val uri = Uri.Builder().scheme("content").authority(DeviceProfileSignals.LINEAGE_PROVIDER)
            .appendPath("system").appendPath(key).build()
        return contentResolver.query(uri, arrayOf(LINEAGE_VALUE_COLUMN), null, null, null)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    ReadResult.Absent(ReadSource.CONTENT_RESOLVER)
                } else {
                    val value = cursor.getString(cursor.getColumnIndexOrThrow(LINEAGE_VALUE_COLUMN))
                    if (value == null) ReadResult.Absent(ReadSource.CONTENT_RESOLVER)
                    else ReadResult.Value(value, ReadSource.CONTENT_RESOLVER)
                }
            } ?: ReadResult.Failed(ReadFailureReason.NO_DATA, ReadSource.CONTENT_RESOLVER)
    }

    private companion object {
        const val LINEAGE_VALUE_COLUMN = "value"
    }
}

internal fun readTrustedLineageSetting(
    trustedProvider: () -> LineageProviderIdentity?,
    direct: () -> ReadResult<String>,
    privileged: (ReadResult<String>) -> ReadResult<String>,
): ReadResult<String> {
    val owner = trustedProvider() ?: return ReadResult.Absent(ReadSource.CONTENT_RESOLVER)
    val untrusted = ReadResult.Failed(ReadFailureReason.ACCESS_DENIED, ReadSource.CONTENT_RESOLVER)
    val directResult = direct()
    if (owner != trustedProvider()) return untrusted
    if (directResult is ReadResult.Value) return directResult
    val result = privileged(directResult)
    return if (owner == trustedProvider()) result else untrusted
}

internal fun readSettingWithPrivilegedFallback(
    direct: ReadResult<String>,
    privilegedAccessEnabled: Boolean,
    namespace: SettingNamespace,
    key: String,
    privilegedCommand: (String) -> String?,
): ReadResult<String> {
    if (direct is ReadResult.Value || !privilegedAccessEnabled) return direct
    val command = when (namespace) {
        SettingNamespace.LINEAGE_SYSTEM ->
            "content query --uri content://${DeviceProfileSignals.LINEAGE_PROVIDER}/system/$key --projection value"

        else -> "settings get ${namespace.commandName} $key"
    }
    return parsePrivilegedSettingOutput(privilegedCommand(command), namespace)
}

internal fun parsePrivilegedSettingOutput(output: String?, namespace: SettingNamespace? = null): ReadResult<String> {
    output ?: return ReadResult.Failed(
        ReadFailureReason.COMMAND_FAILED,
        ReadSource.PRIVILEGED_SHELL,
    )
    val value = output.trim()
    if (value.contains("permission denial", true) || value.contains("permission denied", true) ||
        value.contains("SecurityException", true)
    ) return ReadResult.Failed(ReadFailureReason.ACCESS_DENIED, ReadSource.PRIVILEGED_SHELL)
    if ('\n' in value || '\r' in value) {
        return ReadResult.Failed(ReadFailureReason.INVALID_OUTPUT, ReadSource.PRIVILEGED_SHELL)
    }
    if (namespace == SettingNamespace.LINEAGE_SYSTEM) {
        if (value == "No result found.") {
            return ReadResult.Absent(ReadSource.PRIVILEGED_SHELL)
        }
        val marker = "value="
        val markerIndex = value.lastIndexOf(marker)
        if (markerIndex < 0) {
            return ReadResult.Failed(
                ReadFailureReason.INVALID_OUTPUT,
                ReadSource.PRIVILEGED_SHELL,
            )
        }
        val lineageValue = value.substring(markerIndex + marker.length).trim()
        return if (lineageValue.isEmpty()) {
            ReadResult.Absent(ReadSource.PRIVILEGED_SHELL)
        } else {
            ReadResult.Value(lineageValue, ReadSource.PRIVILEGED_SHELL)
        }
    }
    return when {
        value.equals("null", ignoreCase = true) -> ReadResult.Absent(ReadSource.PRIVILEGED_SHELL)

        value.isEmpty() -> ReadResult.Failed(
            ReadFailureReason.INVALID_OUTPUT,
            ReadSource.PRIVILEGED_SHELL,
        )

        else -> ReadResult.Value(value, ReadSource.PRIVILEGED_SHELL)
    }
}

private const val ONE_UI_MAJOR_SCALE = 10_000

internal fun parseOneUiMajor(raw: String?): Int? = raw?.trim()?.takeIf {
    it.matches(Regex("[1-9][0-9]{4,5}"))
}?.toIntOrNull()?.div(ONE_UI_MAJOR_SCALE)

internal fun parseOplusMajor(raw: String?): Int? = raw?.trim()?.takeIf {
    it.matches(Regex("[Vv]?[1-9][0-9]?(?:[.][0-9]{1,3}){0,3}"))
}?.trimStart('V', 'v')?.substringBefore('.')?.toIntOrNull()

// Accept version identifiers without pinning a generation. Reject placeholders and shell errors.
private val NOTHING_VERSION = Regex("[Vv]?[0-9]+(?:[.][0-9]+)*(?:[-_+ ][A-Za-z0-9][A-Za-z0-9._-]*)?")

internal fun DeviceProfile.withRomVersion(read: (String) -> String?): DeviceProfile = when {
    manufacturer.equals("Samsung", true) && oneUiMajor == null ->
        copy(oneUiMajor = parseOneUiMajor(read("ro.build.version.oneui")))

    manufacturer.lowercase() in OplusChargingLimitAdapter.manufacturers && oplusMajor == null ->
        copy(oplusMajor = parseOplusMajor(read("ro.build.version.oplusrom")))

    XiaomiChargingLimitAdapter.supports(this) && hyperOsMajor == null -> {
        val code = read("ro.mi.os.version.code")?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        copy(hyperOsMajor = code)
    }

    NothingChargingLimitAdapter.systemFeatureFor(manufacturer) != null &&
        hasNothingFeature != true && !hasNothingVersion -> {
        val version = read(NothingChargingLimitAdapter.VERSION_PROPERTY)?.trim()
        copy(hasNothingVersion = version != null && NOTHING_VERSION.matches(version))
    }

    else -> this
}

internal fun DeviceProfile.readRomVersion(
    privileged: Boolean,
    fallback: (String) -> String?,
    direct: (String) -> String? = PrivilegedShellExecutor()::run,
): DeviceProfile = withRomVersion { key ->
    val command = "getprop $key"
    direct(command)?.takeIf(String::isNotBlank) ?: if (privileged) fallback(command) else null
}

internal object AndroidDeviceProfile {
    fun current(context: Context): DeviceProfile {
        val appContext = context.applicationContext
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val nothingFeature = NothingChargingLimitAdapter.systemFeatureFor(manufacturer)
        return DeviceProfile(
            manufacturer = manufacturer,
            hasNothingFeature = nothingFeature?.let {
                runCatching { appContext.packageManager.hasSystemFeature(it) }.getOrNull()
            },
            model = Build.MODEL.orEmpty(),
            device = Build.DEVICE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            hasLineageSettingsProvider = DeviceProfileSignals.lineageProvider(appContext.packageManager) != null,
            hasGrapheneOsSystemPackage = DeviceProfileSignals.hasGrapheneSystemPackage(appContext),
        )
    }
}

internal class AndroidPowerSupplyReader(
    private val privilegedAccessEnabled: () -> Boolean,
    private val privilegedCommand: (String) -> String?,
) : PowerSupplyReader {
    private val device by lazy { OemDevice.current() }

    override fun read(relativePath: String): ReadResult<String> {
        if (!isReviewedChargingReportNode(
                relativePath,
                sony = device.isBrand("Sony"),
                device = device,
            )
        ) {
            return ReadResult.Failed(ReadFailureReason.INVALID_OUTPUT, ReadSource.APP_FILE)
        }
        val path = File(POWER_SUPPLY_ROOT, relativePath)
        val direct = try {
            if (!path.isFile) ReadResult.Absent(ReadSource.APP_FILE)
            else {
                val value = path.readBoundedSysfsText(MAX_VALUE_LENGTH)
                if (value == null) ReadResult.Failed(
                    ReadFailureReason.INVALID_OUTPUT,
                    ReadSource.APP_FILE,
                )
                else ReadResult.Value(value.trim(), ReadSource.APP_FILE)
            }
        } catch (_: SecurityException) {
            ReadResult.Failed(ReadFailureReason.ACCESS_DENIED, ReadSource.APP_FILE)
        } catch (_: Throwable) {
            ReadResult.Failed(ReadFailureReason.EXCEPTION, ReadSource.APP_FILE)
        }
        if (direct is ReadResult.Value || !privilegedAccessEnabled()) return direct
        val output = privilegedCommand("head -c ${MAX_VALUE_LENGTH + 1} ${path.absolutePath}")
            ?: return direct as? ReadResult.Absent ?: ReadResult.Failed(
                ReadFailureReason.COMMAND_FAILED,
                ReadSource.PRIVILEGED_SHELL,
            )
        if (output.length > MAX_VALUE_LENGTH) {
            return ReadResult.Failed(ReadFailureReason.INVALID_OUTPUT, ReadSource.PRIVILEGED_SHELL)
        }
        return ReadResult.Value(output.trim(), ReadSource.PRIVILEGED_SHELL)
    }

    private companion object {
        const val POWER_SUPPLY_ROOT = "/sys/class/power_supply"
        const val MAX_VALUE_LENGTH = 512
    }
}

internal class AndroidBatteryChargingStateReader(context: Context) : BatteryChargingStateReader {
    private val appContext = context.applicationContext

    override fun read(): ReadResult<BatteryChargingSnapshot> = read(null)

    internal fun read(onBattery: ((Intent) -> Unit)?): ReadResult<BatteryChargingSnapshot> {
        return try {
            val battery = appContext.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ) ?: return ReadResult.Failed(ReadFailureReason.NO_DATA, ReadSource.SYSTEM_API)
            onBattery?.invoke(battery)
            ReadResult.Value(
                BatteryChargingSnapshot(
                    plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
                    chargingState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        readChargingState(battery)
                    } else {
                        0
                    },
                ),
                ReadSource.SYSTEM_API,
            )
        } catch (_: SecurityException) {
            ReadResult.Failed(ReadFailureReason.ACCESS_DENIED, ReadSource.SYSTEM_API)
        } catch (_: Throwable) {
            ReadResult.Failed(ReadFailureReason.EXCEPTION, ReadSource.SYSTEM_API)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun readChargingState(battery: Intent): Int = battery.getIntExtra(BatteryManager.EXTRA_CHARGING_STATUS, 0)
}
