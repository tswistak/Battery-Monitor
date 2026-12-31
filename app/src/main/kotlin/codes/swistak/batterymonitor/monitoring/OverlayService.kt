/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.monitoring

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.processSettings

private const val DRAW_WAKE_LOCK = 0x00000080
private const val UNIMPORTANT_FOR_LOGGING = 0x40000000

/**
 * Draws the notification content
 */
class OverlayService : AccessibilityService() {

    // magic default numbers (detekt doesn't like this)
    private companion object {
        const val DEFAULT_TEXT_COLOR: Int = -1 // 0xFFFFFFFF
        const val DEFAULT_TEXT_SIZE_SP_INT = 32
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var dm: DisplayManager
    private lateinit var pm: PowerManager

    private var view: AodTextView? = null
    private var enabled = false
    private var textColor = DEFAULT_TEXT_COLOR
    private var textSizeSp = DEFAULT_TEXT_SIZE_SP_INT.toFloat()
    private var showTop = true
    private var showChip = true

    private lateinit var prefs: SharedPreferences

    private var lastDisplayState: Int = Display.STATE_UNKNOWN

    // Filled by BatteryInfoService
    private var topLine: String = ""
    private var bottomLine: String = ""
    private var chipText: String = ""

    private var serviceMessenger: Messenger? = null
    private var binding: ServiceConnection? = null

    private lateinit var cpuWake: PowerManager.WakeLock
    private var drawWake: PowerManager.WakeLock? = null

    private fun pokePanel(ms: Long = 500) {
        Log.d(
            "BatteryManagerAOD",
            "pokePanel cpuInit=${::cpuWake.isInitialized} draw=${drawWake != null}",
        )
        cpuWake.acquire(ms)
        drawWake?.acquire(ms)
    }

    // display state

    private val displayListener = object : DisplayManager.DisplayListener {
        // Unit types for detekt
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                val state = dm.getDisplay(displayId)?.state ?: return
                if (state != lastDisplayState) {
                    lastDisplayState = state
                    evaluate()
                }
                if (state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND) {
                    updateView()
                }
            }
        }
    }

    // screen broadcasts

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            evaluate()
        }
    }

    private val aodPrefKeys = setOf(
        SettingsContract.KEY_AOD_TEXT_ENABLED,
        SettingsContract.KEY_AOD_TEXT_COLOR,
        SettingsContract.KEY_AOD_TEXT_SIZE_SP,
        SettingsContract.KEY_AOD_TEXT_SHOW_TOP,
        SettingsContract.KEY_AOD_TEXT_SHOW_CHIP,
    )

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        Log.d("BatteryManagerAOD", "pref changed: key='$key'")
        if (key == null || key !in aodPrefKeys) return@OnSharedPreferenceChangeListener
        handler.post {
            loadConfig()
            updateView()
            evaluate()
        }
    }

    // binding to BatteryInfoService

    private inner class ClientMessageHandler : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                BatteryInfoService.RemoteConnection.CLIENT_SERVICE_CONNECTED -> {
                    // Register so BIS starts pushing monitoring bundles to us
                    val out = Message.obtain(
                        null,
                        BatteryInfoService.RemoteConnection.SERVICE_REGISTER_CLIENT,
                    )
                    out.arg1 = msg.arg1 // echo to BIS
                    out.replyTo = this@OverlayService.clientMessenger
                    runCatching { serviceMessenger?.send(out) }
                }

                BatteryInfoService.RemoteConnection.CLIENT_BATTERY_INFO_UPDATED -> {
                    val data = msg.data
                    topLine = data.getString("aod_top_line") ?: ""
                    bottomLine = data.getString("aod_bottom_line") ?: ""
                    chipText = data.getString("aod_chip_text") ?: ""
                    loadConfig()
                    updateView()
                    evaluate()
                }
            }
        }
    }

    private val clientMessenger: Messenger = Messenger(ClientMessageHandler())

    private fun bindBatteryInfoService() {
        if (!BackgroundServiceWatchdog.isServiceDesired(this)) return
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                serviceMessenger = Messenger(service)
                // kick off handshake, without this BIS never answers.
                val hello = Message.obtain(
                    null,
                    BatteryInfoService.RemoteConnection.SERVICE_CLIENT_CONNECTED,
                )
                hello.replyTo = clientMessenger
                runCatching { serviceMessenger?.send(hello) }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceMessenger = null
            }
        }
        binding = conn
        runCatching {
            bindService(
                Intent(this, BatteryInfoService::class.java),
                conn,
                Context.BIND_AUTO_CREATE,
            )
        }
    }

    // lifecycle

    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        dm = getSystemService(DisplayManager::class.java)
        pm = getSystemService(PowerManager::class.java)

        cpuWake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bis:aod:cpu")
            .apply { setReferenceCounted(false) }

        drawWake = try {
            pm.newWakeLock(DRAW_WAKE_LOCK or UNIMPORTANT_FOR_LOGGING, "bis:aod:draw")
                .apply { setReferenceCounted(false) }
        } catch (e: IllegalArgumentException) {
            Log.w("BatteryManagerAOD", "DRAW_WAKE_LOCK unavailable", e)
            null
        }

        loadConfig()

        dm.registerDisplayListener(displayListener, handler)

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_DREAMING_STARTED)
            addAction(Intent.ACTION_DREAMING_STOPPED)
        }
        if (Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.TIRAMISU
        ) registerReceiver(screenReceiver, filter, RECEIVER_EXPORTED)
        else registerReceiver(screenReceiver, filter)

        prefs = processSettings()
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        Log.d(
            "BatteryManagerAOD",
            "prefs class=${prefs.javaClass.name} " +
                "instanceHash=${System.identityHashCode(prefs)} " +
                "enabled=${prefs.getBoolean(SettingsContract.KEY_AOD_TEXT_ENABLED, false)}",
        )
        Log.d("BatteryManagerAOD", "onServiceConnected, calling bind")
        bindBatteryInfoService()

        lastDisplayState = dm.getDisplay(Display.DEFAULT_DISPLAY)?.state ?: Display.STATE_UNKNOWN
        evaluate()
    }

    override fun onDestroy() {
        dm.unregisterDisplayListener(displayListener)
        runCatching { unregisterReceiver(screenReceiver) }
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)

        serviceMessenger?.let {
            val msg = Message.obtain(
                null,
                BatteryInfoService.RemoteConnection.SERVICE_UNREGISTER_CLIENT,
            )
            msg.replyTo = clientMessenger
            runCatching { it.send(msg) }
        }
        binding?.let { runCatching { unbindService(it) } }

        view?.let { runCatching { wm.removeView(it) } }
        view = null
        if (cpuWake.isHeld) cpuWake.release()
        val dw = drawWake
        if (dw?.isHeld == true) dw.release()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    private fun loadConfig() {
        val sp = processSettings()
        enabled = sp.getBoolean(SettingsContract.KEY_AOD_TEXT_ENABLED, false)
        textColor = colorFromName(sp.getString(SettingsContract.KEY_AOD_TEXT_COLOR, null))
        textSizeSp = sp.getInt(SettingsContract.KEY_AOD_TEXT_SIZE_SP, DEFAULT_TEXT_SIZE_SP_INT).toFloat()
        showTop = sp.getBoolean(SettingsContract.KEY_AOD_TEXT_SHOW_TOP, true)
        showChip = sp.getBoolean(SettingsContract.KEY_AOD_TEXT_SHOW_CHIP, true)
    }

    private fun colorFromName(name: String?): Int = when (name) {
        "amber" -> 0xFFFFC107.toInt()
        "green" -> 0xFF4CAF50.toInt()
        "cyan" -> 0xFF00BCD4.toInt()
        "blue" -> 0xFF2196F3.toInt()
        "magenta" -> 0xFFE91E63.toInt()
        else -> DEFAULT_TEXT_COLOR // white
    }

    private fun evaluate() {
        // show the overlay when the device is not interactive (i.e. it's dozing with AOD)
        // and the feature is enabled.
        val interactive = pm.isInteractive || !enabled
        val shouldShow = !interactive

        Log.d(
            "BatteryManagerAOD",
            "evaluate isInteractive=${pm.isInteractive} enabled=$enabled " +
                "shouldShow=$shouldShow view=${view != null} " +
                "top='$topLine' bottom='$bottomLine' chip='$chipText'",
        )

        if (shouldShow && view == null) {
            try {
                view = AodTextView(this).also {
                    it.background = null
                    wm.addView(it, layoutParams())
                }
                updateView()
            } catch (e: WindowManager.BadTokenException) {
                Log.e("BatteryManagerAOD", "addView failed: invalid window token", e)
            } catch (e: WindowManager.InvalidDisplayException) {
                Log.e("BatteryManagerAOD", "addView failed: invalid display", e)
            } catch (e: IllegalStateException) {
                Log.e("BatteryManagerAOD", "addView failed: invalid state", e)
            }
        } else if (!shouldShow) {
            view?.let { runCatching { wm.removeView(it) } }
            view = null
        }
    }

    private data class RenderSnapshot(
        val top: String,
        val bottom: String,
        val chip: String,
        val color: Int,
        val size: Float,
    )

    private var lastRender: RenderSnapshot? = null

    private fun updateView() {
        val v = view ?: return
        val newTop = if (showTop) topLine else ""
        val newBottom = bottomLine
        val newChip = if (showChip) chipText else ""

        // dont update if nothing changed
        val snapshot = RenderSnapshot(newTop, newBottom, newChip, textColor, textSizeSp)
        if (snapshot == lastRender) {
            return
        }
        lastRender = snapshot

        v.textColor = textColor
        v.textSizeSp = textSizeSp
        pokePanel()
        v.invalidate()
    }

    private fun layoutParams(): WindowManager.LayoutParams {
        @Suppress("DEPRECATION")
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            title = "AODText"
        }
    }
}
