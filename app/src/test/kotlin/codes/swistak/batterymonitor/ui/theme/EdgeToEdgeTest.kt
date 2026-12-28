/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.theme

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager.LayoutParams
import codes.swistak.batterymonitor.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class EdgeToEdgeTest {
    @Test
    @Config(sdk = [26, 28])
    @Suppress("DEPRECATION") // Android 8 and 9 expose layout and transparency through the legacy window APIs.
    fun `content extends behind both bars with legacy cutouts left to Android`() = forEachWindow { window ->
        val layout = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        assertEquals(layout, window.decorView.systemUiVisibility and layout)
        assertEquals(0, Color.alpha(window.statusBarColor))
        assertEquals(0, Color.alpha(window.navigationBarColor))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            assertEquals(
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT,
                window.attributes.layoutInDisplayCutoutMode,
            )
        }
    }

    @Test
    @Config(sdk = [30, 35])
    fun `modern windows draw on every edge and retain navigation button contrast`() = forEachWindow { window ->
        assertEquals(LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, window.attributes.layoutInDisplayCutoutMode)
        assertTrue(window.isNavigationBarContrastEnforced)
    }

    private fun forEachWindow(check: (Window) -> Unit) {
        for (theme in listOf(R.style.bi_compose_theme, R.style.bi_settings_theme)) {
            Robolectric.buildActivity(Activity::class.java).use { controller ->
                val activity = controller.get()
                activity.setTheme(theme)
                controller.create()
                activity.configureEdgeToEdge()
                activity.setContentView(View(activity))
                check(activity.window)
            }
        }
    }
}
