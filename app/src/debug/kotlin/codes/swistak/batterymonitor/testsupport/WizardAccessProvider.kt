/*
    Copyright (c) 2026 Tomasz Świstak
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.testsupport

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.util.Base64
import androidx.core.net.toUri
import codes.swistak.batterymonitor.common.RootExecutor
import codes.swistak.batterymonitor.monitoring.BackgroundServiceWatchdog
import codes.swistak.batterymonitor.monitoring.BatteryInfoService
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.monitoringSettings
import rikka.shizuku.Shizuku
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

private const val APP = "codes.swistak.batterymonitor.debug"
private const val SHELL_UID = 2000
private const val JOURNAL = "__debug_wizard_lease_v1"
private const val COMMIT_TIMEOUT_SECONDS = 3L
private val accessKeys = listOf(
    SettingsContract.KEY_USE_ADB_PERMISSIONS,
    SettingsContract.KEY_USE_SHIZUKU,
    SettingsContract.KEY_USE_ROOT,
)
private val profiles = mapOf("plain" to "000", "dump" to "100", "shizuku" to "010", "root" to "001")
private val tokenPattern = Regex("[0-9a-f]{32}")
private val journalPattern = Regex("([A-Za-z0-9_-]{43}):([01-]{3}):([01-]{3})")

private fun bit(enabled: Boolean) = if (enabled) "1" else "0"

private fun Context.isWizardBuild() = packageName == APP &&
    applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
    Process.myUserHandle() == UserHandle.getUserHandleForUid(SHELL_UID)

private fun Context.grants() = listOf(
    Manifest.permission.DUMP,
    Manifest.permission.BATTERY_STATS,
    "android.permission.ACCESS_FINE_POWER_MONITORS",
).joinToString("") { bit(checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED) }

private fun shizukuState(): String = runCatching {
    when {
        !Shizuku.pingBinder() -> "off"

        Shizuku.isPreV11() -> "unknown"

        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> "denied"

        else -> when (Shizuku.getUid()) {
            SHELL_UID -> "adb"
            0 -> "root"
            else -> "unknown"
        }
    }
}.getOrDefault("unknown")

private fun ownerId(token: String): String = Base64.encodeToString(
    MessageDigest.getInstance("SHA-256").digest(token.toByteArray()),
    Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE,
)

private data class Lease(val owner: String, val original: String, val expected: String)
private data class State(val raw: String, val lease: Lease?) {
    fun ownership(owner: String) = when (lease?.owner) {
        null -> "idle"
        owner -> "mine"
        else -> "other"
    }
}

private fun SharedPreferences.state(): State {
    val snapshot = all
    val raw = accessKeys.joinToString("") { key ->
        when (val value = snapshot[key]) {
            null -> "-"
            is Boolean -> bit(value)
            else -> error("Invalid access preference")
        }
    }
    val lease = snapshot[JOURNAL]?.let {
        val (owner, original, expected) = checkNotNull(journalPattern.matchEntire(it as String)).destructured
        Lease(owner, original, expected)
    }
    return State(raw, lease)
}

@SuppressLint("UseKtx")
private fun SharedPreferences.replace(before: State, after: State): String {
    val transaction = FutureTask {
        if (state() != before) return@FutureTask "conflict"
        val editor = edit()
        for ((i, key) in accessKeys.withIndex()) {
            if (after.raw[i] == '-') editor.remove(key) else editor.putBoolean(key, after.raw[i] == '1')
        }
        val lease = after.lease
        if (lease == null) editor.remove(JOURNAL)
        else editor.putString(JOURNAL, "${lease.owner}:${lease.original}:${lease.expected}")
        if (editor.commit()) "ok" else "failed"
    }
    check(Handler(Looper.getMainLooper()).post(transaction))
    return try {
        transaction.get(COMMIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } finally {
        transaction.cancel(false)
    }
}

internal abstract class WizardProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor = throw UnsupportedOperationException()

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}

@Suppress("DEPRECATION")
private fun Context.monitorPid(): Int? =
    (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getRunningServices(Int.MAX_VALUE)
        .firstOrNull {
            it.uid == Process.myUid() && it.foreground && it.service.packageName == APP &&
                it.service.className == BatteryInfoService::class.java.name && it.pid > 0
        }?.pid

internal class WizardMonitorProvider : WizardProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val app = requireNotNull(context)
        check(Binder.getCallingUid() == Process.myUid() && app.isWizardBuild())
        check(app.packageManager.getPackagesForUid(Process.myUid())?.singleOrNull() == APP)
        require(method == "read" && arg == Process.myPid().toString() && extras?.isEmpty != false)
        val active = PrivilegedAccess.settings
        val mirror = PrivilegedAccessSettings.read(app.monitoringSettings())
        check(active == mirror && active == PrivilegedAccess.settings)
        return Bundle().apply {
            putString("bis", bit(active.adb) + bit(active.shizuku) + bit(active.root))
        }
    }
}

private fun Context.monitorBits(): String = runCatching {
    val pid = monitorPid() ?: return@runCatching "unknown"
    val uri = "content://$APP.wizard-monitor".toUri()
    contentResolver.call(uri, "read", pid.toString(), null)?.getString("bis")
}.getOrNull() ?: "unknown"

private fun answer(
    code: String,
    lease: String = "idle",
    prefs: String = "000",
    grants: String = "000",
    shizuku: String = "unknown",
    root: String = "unknown",
    bis: String = "unknown",
) = Bundle().apply {
    putString("bm", "BM_CTRL_V1:$code:$lease:$prefs:$grants:$shizuku:$root:$bis")
}

internal class WizardAccessProvider : WizardProvider() {
    @Synchronized
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val app = requireNotNull(context).applicationContext
        if (Binder.getCallingUid() != SHELL_UID || !app.isWizardBuild() ||
            app.checkCallingPermission(Manifest.permission.DUMP) != PackageManager.PERMISSION_GRANTED
        ) return answer("denied")
        val token = arg.orEmpty().substringBefore('.')
        val profile = arg.orEmpty().substringAfter('.', "")
        val validArgument = when (method) {
            "status", "restore" -> arg == token
            "apply" -> profile in profiles
            else -> false
        }
        return if (!validArgument || !tokenPattern.matches(token) || extras?.isEmpty == false) {
            answer("invalid")
        } else {
            callAsApp(app, method, token, profile)
        }
    }

    private fun callAsApp(app: Context, method: String, token: String, profile: String): Bundle {
        val identity = Binder.clearCallingIdentity()
        return try {
            if (app.packageManager.getPackagesForUid(Process.myUid())?.singleOrNull() != APP) {
                answer("shared")
            } else {
                control(app, method, ownerId(token), profile)
            }
        } catch (_: Exception) {
            answer("failed")
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun State.preflight(app: Context, method: String, owner: String, profile: String): String? = when {
        method == "status" -> "ok"
        lease != null && lease.owner != owner -> "busy"
        lease != null && raw != lease.expected -> "conflict"
        method == "restore" && lease == null -> "ok"
        method == "apply" && !BackgroundServiceWatchdog.isServiceDesired(app) -> "off"
        profile == "shizuku" && shizukuState() != "adb" -> "shizuku"
        else -> null
    }

    private fun control(app: Context, method: String, owner: String, profile: String): Bundle {
        val prefs = app.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
        val before = prefs.state()
        val preflight = before.preflight(app, method, owner, profile)
        val root = when {
            preflight != null || profile != "root" -> "unknown"
            RootExecutor.requestAccess() -> "yes"
            else -> "no"
        }
        val code = when {
            preflight != null -> preflight
            root == "no" -> "root"
            method == "restore" -> changeAccess(app, prefs, before, owner, null)
            else -> changeAccess(app, prefs, before, owner, profiles.getValue(profile))
        }
        val state = prefs.state()
        return answer(
            code,
            state.ownership(owner),
            state.raw.replace('-', '0'),
            app.grants(),
            shizukuState(),
            root,
            app.monitorBits(),
        )
    }

    private fun changeAccess(
        app: Context,
        prefs: SharedPreferences,
        before: State,
        owner: String,
        requested: String?,
    ): String {
        val original = before.lease?.original ?: before.raw
        val raw = requested ?: original
        val pending = State(raw, Lease(owner, original, raw))
        val write = prefs.replace(before, pending)
        if (write != "ok") return write
        PrivilegedAccess.initialize(app)
        PrivilegedAccess.setEnabled(PrivilegedAccessSettings.read(prefs))
        val restoring = requested == null
        return when {
            !refreshMonitor(app, prefs, restoring) -> "failed"
            restoring -> prefs.replace(pending, State(original, null))
            prefs.state() == pending -> "ok"
            else -> "conflict"
        }
    }

    private fun refreshMonitor(app: Context, prefs: SharedPreferences, restoring: Boolean): Boolean {
        if (restoring && (!BackgroundServiceWatchdog.isServiceDesired(app) || app.monitorPid() == null)) {
            codes.swistak.batterymonitor.widgets.WidgetSettingsReceiver.synchronize(app, prefs)
            return true
        }
        return when (BatteryInfoService.startForegroundServiceSafely(app, Bundle.EMPTY)) {
            BatteryInfoService.ServiceStartResult.START_REQUESTED,
            BatteryInfoService.ServiceStartResult.FALLBACK_REQUESTED,
            -> true

            BatteryInfoService.ServiceStartResult.NOT_ALLOWED,
            BatteryInfoService.ServiceStartResult.FAILED,
            -> false
        }
    }
}
