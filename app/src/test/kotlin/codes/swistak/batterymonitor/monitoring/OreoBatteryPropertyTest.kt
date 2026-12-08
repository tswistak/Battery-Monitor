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
package codes.swistak.batterymonitor.monitoring

import android.app.Application
import android.os.BatteryManager
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], application = Application::class)
class OreoBatteryPropertyTest {
    @Test
    fun `unsupported Android current uses sysfs then privileged fallback while real zero wins`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = shadowOf(context.getSystemService(BatteryManager::class.java))
        BatteryCurrent.setContext(context)
        val acquiredAt = BatteryMeasurementTime(1_000, 100)

        withOreoSdkLevels {
            for (average in listOf(false, true)) {
                val property = if (average) BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE
                else BatteryManager.BATTERY_PROPERTY_CURRENT_NOW
                // Oreo narrows the unsupported long sentinel to 0 in getIntProperty.
                manager.setIntProperty(property, 0)
                manager.setLongProperty(property, Long.MIN_VALUE)
                val sysfs = BatteryCurrentReading(-420_000, "sysfs", acquiredAt)
                assertEquals(
                    sysfs,
                    BatteryCurrent.readWithSource(
                        average,
                        readSysfs = { sysfs },
                        readPrivileged = { error("Sysfs reading should win") },
                    ),
                )

                val privileged = PrivilegedBatteryReading(
                    currentNowUa = -350_000,
                    currentAverageUa = -370_000,
                )
                assertEquals(
                    if (average) -370_000L else -350_000L,
                    BatteryCurrent.readWithSource(
                        average,
                        readSysfs = { null },
                        readPrivileged = { privileged },
                    )?.microAmps,
                )

                manager.setLongProperty(property, 0)
                val name = if (average) "BATTERY_PROPERTY_CURRENT_AVERAGE"
                else "BATTERY_PROPERTY_CURRENT_NOW"
                assertEquals(
                    BatteryCurrentReading(0L, "BatteryManager / $name", acquiredAt),
                    BatteryCurrent.readWithSource(
                        average,
                        readSysfs = { error("Zero is a valid Android reading") },
                        readPrivileged = { error("Zero is a valid Android reading") },
                        readTime = { acquiredAt },
                    ),
                )
            }
        }
    }

    @Test
    fun `unsupported Android charge counter uses fallback while real zero wins`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = shadowOf(context.getSystemService(BatteryManager::class.java))
        val property = BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER
        val reader = RemainingChargeReader(context)

        withOreoSdkLevels {
            manager.setIntProperty(property, 0)
            manager.setLongProperty(property, Long.MIN_VALUE)
            assertEquals(2_500_000L, reader.readMicroAmpHours { 2_500_000L })

            manager.setLongProperty(property, 0)
            assertEquals(0L, reader.readMicroAmpHours { error("Zero is a valid Android reading") })
        }
    }

    private fun withOreoSdkLevels(test: () -> Unit) {
        val original = Build.VERSION.SDK_INT
        assertEquals(26, original)
        test()

        // Exercise the API 27 gate using the API 26 sandbox and the same Oreo property behavior.
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 27)
        try {
            assertEquals(27, Build.VERSION.SDK_INT)
            test()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", original)
        }
    }
}
