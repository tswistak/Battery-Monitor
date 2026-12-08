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

import codes.swistak.batterymonitor.advancedstats.oem.providers.OtherHuaweiKirin980Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale

class BatteryCurrentTest {
    @Test
    fun `current source identifies the requested Android property and skips fallbacks`() {
        val acquiredAt = BatteryMeasurementTime(1_000, 100)
        for (average in listOf(false, true)) {
            val reading = BatteryCurrent.readWithSource(
                average,
                readAndroid = { requestedAverage ->
                    assertEquals(average, requestedAverage)
                    0L
                },
                readSysfs = { error("Android reading should win") },
                readPrivileged = { error("Android reading should win") },
                readTime = { acquiredAt },
            )
            val property =
                if (average) "BATTERY_PROPERTY_CURRENT_AVERAGE" else "BATTERY_PROPERTY_CURRENT_NOW"
            assertEquals(
                BatteryCurrentReading(0L, "BatteryManager / $property", acquiredAt),
                reading,
            )
        }
    }

    @Test
    fun `sysfs reading retains the exact selected battery file path`() {
        val acquiredAt = BatteryMeasurementTime(2_000, 200)
        withSysfsRoot { root ->
            createSupply(root, "usb-main", "USB", currentNow = "3000000")
            createSupply(root, "vendor-pack", "Battery", currentNow = "-420000")
            val reading = BatteryCurrent.readWithSource(
                false,
                readAndroid = { null },
                readSysfs = { average ->
                    BatteryCurrent.findCurrentFile(root, average)
                        ?.let { BatteryCurrent.readCurrentFile(it, readTime = { acquiredAt }) }
                },
                readPrivileged = { error("Sysfs reading should win") },
                readTime = { BatteryMeasurementTime(1_000, 100) },
            )
            assertEquals(
                BatteryCurrentReading(
                    -420000,
                    File(root, "vendor-pack/current_now").path,
                    acquiredAt,
                ),
                reading,
            )
        }
    }

    @Test
    fun `privileged current source stays paired with instantaneous or average value`() {
        val nowTime = BatteryMeasurementTime(1_000, 100)
        val averageTime = BatteryMeasurementTime(900, 90)
        val privileged = PrivilegedBatteryReading(
            currentNowUa = -420000,
            currentAverageUa = -390000,
            fieldSources = mapOf(
                "current_now" to "/sys/class/power_supply/bms/current_now",
                "current_average" to "cmd battery get current_average",
            ),
            fieldMeasurementTimes = mapOf(
                "current_now" to nowTime,
                "current_average" to averageTime,
            ),
        )
        for (average in listOf(false, true)) {
            val reading = BatteryCurrent.readWithSource(
                average,
                readAndroid = { null },
                readSysfs = { null },
                readPrivileged = { privileged },
                readTime = { BatteryMeasurementTime(5_000, 500) },
            )
            assertEquals(
                if (average) BatteryCurrentReading(
                    -390000,
                    "cmd battery get current_average",
                    averageTime,
                ) else BatteryCurrentReading(
                    -420000,
                    "/sys/class/power_supply/bms/current_now",
                    nowTime,
                ),
                reading,
            )
        }
        assertNull(
            BatteryCurrent.readWithSource(
                true,
                readAndroid = { null },
                readSysfs = { null },
                readPrivileged = { privileged.copy(currentAverageUa = null) },
                readTime = { BatteryMeasurementTime(5_000, 500) },
            ),
        )
        assertEquals(
            BatteryCurrentReading(-420000, null),
            BatteryCurrent.readWithSource(
                false,
                readAndroid = { null },
                readSysfs = { null },
                readPrivileged = {
                    privileged.copy(fieldSources = emptyMap(), fieldMeasurementTimes = emptyMap())
                },
                readTime = { BatteryMeasurementTime(5_000, 500) },
            ),
        )
        assertNull(
            BatteryCurrent.readWithSource(
                false,
                readAndroid = { null },
                readSysfs = { null },
                readPrivileged = { null },
                readTime = { BatteryMeasurementTime(5_000, 500) },
            ),
        )
    }

    @Test
    fun `same Android value is timestamped at each acquisition before the read despite wall clock rollback`() {
        var wall = 1_000L
        var elapsed = 100L
        fun read() = BatteryCurrent.readWithSource(
            average = false,
            readAndroid = {
                wall += 5
                elapsed += 5
                -420_000L
            },
            readSysfs = { error("Android reading should win") },
            readPrivileged = { error("Android reading should win") },
            readTime = { BatteryMeasurementTime(wall, elapsed) },
        )

        val first = read()
        wall = 500
        elapsed = 200
        val second = read()

        assertEquals(-420_000L, first?.microAmps)
        assertEquals(first?.microAmps, second?.microAmps)
        assertEquals(BatteryMeasurementTime(1_000, 100), first?.acquiredAt)
        assertEquals(BatteryMeasurementTime(500, 200), second?.acquiredAt)
    }

    @Test
    fun `same sysfs value retains a distinct acquisition time on each actual file read`() {
        withSysfsRoot { root ->
            createSupply(root, "battery", "Battery", currentNow = "-420000")
            val file = File(root, "battery/current_now")
            val first = BatteryCurrent.readCurrentFile(file) { BatteryMeasurementTime(1_000, 100) }
            val second = BatteryCurrent.readCurrentFile(file) { BatteryMeasurementTime(1_100, 200) }

            assertEquals(first?.microAmps, second?.microAmps)
            assertEquals(BatteryMeasurementTime(1_000, 100), first?.acquiredAt)
            assertEquals(BatteryMeasurementTime(1_100, 200), second?.acquiredAt)
        }
    }

    @Test
    fun `legacy privileged values keep unknown acquisition time instead of using lookup time`() {
        val privileged = PrivilegedBatteryReading(
            currentNowUa = -420_000,
            fieldSources = mapOf("current_now" to "cmd battery get current_now"),
        )
        val reading = BatteryCurrent.readWithSource(
            average = false,
            readAndroid = { null },
            readSysfs = { null },
            readPrivileged = { privileged },
            readTime = { BatteryMeasurementTime(5_000, 500) },
        )

        assertEquals(-420_000L, reading?.microAmps)
        assertNull(reading?.acquiredAt)
    }

    @Test
    fun `cancelling a native visible read prevents privileged work subsequent reads and publication`() = runBlocking {
        for (preferAverage in listOf(true, false)) {
            val nativeReads = mutableListOf<Boolean>()
            var privilegedCalls = 0
            var published = false
            var cancellationPropagated = false
            lateinit var child: Job
            child = launch(start = CoroutineStart.LAZY) {
                try {
                    BatteryCurrent.readVisibleCurrent(
                        preferAverage = preferAverage,
                        read = { average, guardedPrivileged ->
                            BatteryCurrent.readWithSource(
                                average,
                                readAndroid = { requestedAverage ->
                                    nativeReads += requestedAverage
                                    child.cancel()
                                    null
                                },
                                readSysfs = { null },
                                readPrivileged = guardedPrivileged,
                                readTime = { BatteryMeasurementTime(1_000, 100) },
                            )
                        },
                        readPrivileged = {
                            privilegedCalls++
                            PrivilegedBatteryReading(currentNowUa = -420_000)
                        },
                        privilegedEnabled = { true },
                    )
                    published = true
                } catch (exception: CancellationException) {
                    cancellationPropagated = true
                    throw exception
                }
            }

            child.start()
            child.join()

            assertEquals(listOf(preferAverage), nativeReads)
            assertEquals(0, privilegedCalls)
            assertFalse(published)
            assertTrue(cancellationPropagated)
            assertTrue(child.isCancelled)
        }
    }

    @Test
    fun `visible current keeps average preference and falls back to instantaneous when unavailable`() = runBlocking {
        for (averageAvailable in listOf(true, false)) {
            val nativeReads = mutableListOf<Boolean>()
            val acquiredAt = BatteryMeasurementTime(1_000, 100)
            var privilegedCalls = 0
            val reading = BatteryCurrent.readVisibleCurrent(
                preferAverage = true,
                read = { average, guardedPrivileged ->
                    BatteryCurrent.readWithSource(
                        average,
                        readAndroid = { requestedAverage ->
                            nativeReads += requestedAverage
                            when {
                                requestedAverage && !averageAvailable -> null
                                requestedAverage -> -390_000L
                                else -> -420_000L
                            }
                        },
                        readSysfs = { null },
                        readPrivileged = guardedPrivileged,
                        readTime = { acquiredAt },
                    )
                },
                readPrivileged = {
                    privilegedCalls++
                    null
                },
                privilegedEnabled = { true },
            )

            assertEquals(
                if (averageAvailable) listOf(true) else listOf(true, false),
                nativeReads,
            )
            assertEquals(if (averageAvailable) 0 else 1, privilegedCalls)
            assertEquals(if (averageAvailable) -390_000L else -420_000L, reading?.microAmps)
            assertEquals(acquiredAt, reading?.acquiredAt)
        }
    }

    @Test
    fun `battery power uses volts and amps preserves direction and requires both readings`() {
        assertEquals(4.8, BatteryCurrent.powerWatts(4000, 1200.0)!!, 0.000001)
        assertEquals(-0.9605, BatteryCurrent.powerWatts(4000, -240.125)!!, 0.000001)
        assertEquals(0.0, BatteryCurrent.powerWatts(4000, 0.0)!!, 0.0)
        assertEquals("0", BatteryCurrent.formatMilliAmps(-0.0, Locale.US))
        assertEquals(
            -4.8,
            BatteryCurrent.powerWatts(4000, BatteryCurrent.scaleMicroAmps(1200000, -1))!!,
            0.000001,
        )
        assertNull(BatteryCurrent.powerWatts(null, 1200.0))
        assertNull(BatteryCurrent.powerWatts(4000, null))
        for (voltage in listOf(0, 499, 20001)) {
            assertNull(
                BatteryCurrent.powerWatts(
                    voltage,
                    1200.0,
                ),
            )
        }
        for (current in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertNull(BatteryCurrent.powerWatts(4000, current))
        }
    }

    @Test
    fun `preserves microamp precision when converting to milliamps`() {
        BatteryCurrent.setMultiplier(1)

        assertEquals(420.001, BatteryCurrent.scaleMicroAmps(420001), 0.0)
        assertEquals(-0.001, BatteryCurrent.scaleMicroAmps(-1), 0.0)
    }

    @Test
    fun `current validation preserves zero and signed readings and rejects unsupported sentinels`() {
        assertTrue(BatteryCurrent.isValidMicroAmps(0))
        assertTrue(BatteryCurrent.isValidMicroAmps(-293000))
        assertFalse(BatteryCurrent.isValidMicroAmps(Int.MIN_VALUE.toLong()))
        assertFalse(BatteryCurrent.isValidMicroAmps(Long.MIN_VALUE))
    }

    @Test
    fun `unsupported average files are skipped without substituting instantaneous current`() {
        withSysfsRoot { root ->
            createSupply(
                root,
                "battery",
                "Battery",
                currentNow = "-293000",
                currentAverage = Int.MIN_VALUE.toString(),
            )
            assertNull(BatteryCurrent.findCurrentFile(root, average = true))
            createSupply(root, "vendor-fuelgauge", "Unknown", currentAverage = "-500000")
            assertEquals(
                "vendor-fuelgauge/current_avg",
                BatteryCurrent.findCurrentFile(root, average = true)?.relativeTo(root)?.path,
            )
        }
    }

    @Test
    fun `formats at most six digits with up to three decimal places`() {
        assertEquals("0.123", BatteryCurrent.formatMilliAmps(0.1234, Locale.US))
        assertEquals("123.457", BatteryCurrent.formatMilliAmps(123.4567, Locale.US))
        assertEquals("1234.57", BatteryCurrent.formatMilliAmps(1234.567, Locale.US))
        assertEquals("12345.7", BatteryCurrent.formatMilliAmps(12345.67, Locale.US))
        assertEquals("123456", BatteryCurrent.formatMilliAmps(123456.4, Locale.US))
    }

    @Test
    fun `current formatting omits trailing zeroes and uses locale decimal separator`() {
        assertEquals("420", BatteryCurrent.formatMilliAmps(420.0, Locale.US))
        assertEquals("-420.001", BatteryCurrent.formatMilliAmps(-420.001, Locale.US))
        assertEquals("420,001", BatteryCurrent.formatMilliAmps(420.001, Locale.GERMANY))
    }

    @Test
    fun `discovers an unknown battery supply and ignores USB current`() {
        withSysfsRoot { root ->
            createSupply(root, "usb-main", "USB", currentNow = "3000000")
            createSupply(root, "vendor-pack", "Battery", currentNow = "-420000")

            assertEquals(
                "vendor-pack/current_now",
                BatteryCurrent.findCurrentFile(root, average = false)?.relativeTo(root)?.path,
            )
        }
    }

    @Test
    fun `prefers the canonical battery supply over another battery node`() {
        withSysfsRoot { root ->
            createSupply(root, "z-fuel-gauge", "Battery", currentNow = "-410000")
            createSupply(root, "battery", "Battery", currentNow = "-420000")

            assertEquals(
                "battery/current_now",
                BatteryCurrent.findCurrentFile(root, average = false)?.relativeTo(root)?.path,
            )
        }
    }

    @Test
    fun `selects only the requested current measurement`() {
        withSysfsRoot { root ->
            createSupply(
                root,
                "battery",
                "Battery",
                currentNow = "-420000",
                currentAverage = "-390000",
            )

            assertEquals(
                "current_now",
                BatteryCurrent.findCurrentFile(root, average = false)?.name,
            )
            assertEquals(
                "current_avg",
                BatteryCurrent.findCurrentFile(root, average = true)?.name,
            )
        }
    }

    @Test
    fun `does not use charger current when no battery supply exists`() {
        withSysfsRoot { root ->
            createSupply(root, "wireless", "Wireless", currentNow = "1500000")
            createSupply(root, "main", "Mains", currentNow = "2000000")

            assertNull(BatteryCurrent.findCurrentFile(root, average = false))
        }
    }

    @Test
    fun `skips an unreadable value and uses the next battery candidate`() {
        withSysfsRoot { root ->
            createSupply(root, "battery", "Battery", currentNow = "not-a-number")
            createSupply(root, "vendor-pack", "Battery", currentNow = "-420000")

            assertEquals(
                "vendor-pack/current_now",
                BatteryCurrent.findCurrentFile(root, average = false)?.relativeTo(root)?.path,
            )
        }
    }

    @Test
    fun `accepts a named BMS node with a fuel gauge type`() {
        withSysfsRoot { root ->
            createSupply(root, "bms", "BMS", currentNow = "-420000")

            assertEquals(
                "bms/current_now",
                BatteryCurrent.findCurrentFile(root, average = false)?.relativeTo(root)?.path,
            )
        }
    }

    @Test
    fun `uses known battery names without opening aggregate uevent files`() {
        withSysfsRoot { root ->
            val directory = File(root, "oem-pack").apply { check(mkdirs()) }
            File(directory, "uevent").writeText(
                "POWER_SUPPLY_NAME=oem-pack\nPOWER_SUPPLY_TYPE=Battery\n",
            )
            File(directory, "current_now").writeText("-420000")

            assertNull(BatteryCurrent.findCurrentFile(root, average = false))

            val battery = File(root, "battery").apply { check(mkdirs()) }
            File(battery, "current_now").writeText("-410000")
            assertEquals(
                "battery/current_now",
                BatteryCurrent.findCurrentFile(root, average = false)?.relativeTo(root)?.path,
            )
        }
    }

    @Test
    fun `retries another battery when a current attribute exceeds the read limit`() {
        withSysfsRoot { root ->
            createSupply(root, "battery", "Battery", currentNow = " ".repeat(512) + "0")
            createSupply(root, "bms", "BMS", currentNow = "0")

            val selected = BatteryCurrent.findCurrentFile(root, average = false)
            assertEquals("bms/current_now", selected?.relativeTo(root)?.path)
            assertEquals(0L, selected?.let { BatteryCurrent.readCurrentFile(it) }?.microAmps)
        }
    }

    @Test
    fun `source normalization precedes user calibration of legacy Huawei current`() {
        val microAmps = requireNotNull(OtherHuaweiKirin980Source.currentMicroAmps(-420))
        assertEquals(-420000L, microAmps)
        assertEquals(840.0, BatteryCurrent.scaleMicroAmps(microAmps, appliedMultiplier = -2), 0.0)
    }

    private fun withSysfsRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("battery-current-test").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun createSupply(
        root: File,
        name: String,
        type: String,
        currentNow: String? = null,
        currentAverage: String? = null,
    ) {
        val directory = File(root, name).apply { check(mkdirs()) }
        File(directory, "type").writeText(type)
        currentNow?.let { File(directory, "current_now").writeText(it) }
        currentAverage?.let { File(directory, "current_avg").writeText(it) }
    }
}
