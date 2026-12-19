/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeSettingsTest {
    @Test
    fun `battery colors switch at 30 and 60 for both light and dark backgrounds`() {
        for (scheme in listOf(lightColorScheme(), darkColorScheme())) {
            val red = scheme.batteryLevelColor(0, true)
            val yellow = scheme.batteryLevelColor(30, true)
            val green = scheme.batteryLevelColor(60, true)
            assertEquals(4, setOf(red, yellow, green, scheme.onPrimaryContainer).size)
            assertEquals(red, scheme.batteryLevelColor(29, true))
            assertEquals(yellow, scheme.batteryLevelColor(59, true))
            assertEquals(green, scheme.batteryLevelColor(100, true))
        }
    }

    @Test
    fun `disabled colors and unavailable levels keep the theme foreground`() {
        val scheme = lightColorScheme()
        for (level in listOf(null, -1, 101)) {
            assertEquals(scheme.onPrimaryContainer, scheme.batteryLevelColor(level, true))
        }
        for (level in listOf(0, 30, 60)) {
            assertEquals(scheme.onPrimaryContainer, scheme.batteryLevelColor(level, false))
        }
    }

    @Test
    fun `every saved color source and brightness retains its chosen value`() {
        ColorSource.entries.forEach { assertEquals(it, colorSource(it.name)) }
        Brightness.entries.forEach { assertEquals(it, brightness(it.name)) }
    }

    @Test
    fun `missing and unknown appearance values fall back to dynamic system appearance`() {
        for (value in listOf(null, "", "unknown", "dynamic", " dark ")) {
            assertEquals(value, ColorSource.Dynamic, colorSource(value))
            assertEquals(value, Brightness.System, brightness(value))
        }
    }
}
