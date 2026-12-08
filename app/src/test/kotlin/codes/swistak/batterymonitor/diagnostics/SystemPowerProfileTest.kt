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

    You should have received a copy of the GNU General Public License
    along with this program. If not, see <https://www.gnu.org/licenses/>.
*/
package codes.swistak.batterymonitor.diagnostics

import android.app.Application
import android.content.Context
import android.util.Xml
import codes.swistak.batterymonitor.devicebackup.DeviceDataBackup
import codes.swistak.batterymonitor.logs.LogExport
import codes.swistak.batterymonitor.logs.LogRecord
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsFormat
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsProjectionCache
import codes.swistak.batterymonitor.ui.diagnostics.DiagnosticsTab
import codes.swistak.batterymonitor.ui.diagnostics.diagnosticReport
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SystemPowerProfileTest {
    @Test
    fun profileResourceSurvivesRestrictedReflectionAndRetainsIndicesAndUnits() {
        val snapshot = collectPowerProfile(::resourceFixture, { throw IllegalAccessException() })

        assertEquals(4111.0, requireNotNull(snapshot.nominalCapacityMah), 0.0)
        val parameters = snapshot.components.associateBy { it.key to it.index }
        assertEquals(0.0, parameters.getValue("cpu.idle" to null).value, 0.0)
        assertFalse(("cpu.suspend" to null) in parameters)
        assertEquals(PowerProfileUnit.COUNT, parameters.getValue("cpu.clusters.cores" to 1).unit)
        assertEquals(620_000.0, parameters.getValue("cpu.core_speeds.cluster2" to 1).value, 0.0)
        assertEquals(
            PowerProfileUnit.KILOHERTZ,
            parameters.getValue("cpu.core_speeds.cluster2" to 1).unit,
        )
        assertEquals(
            PowerProfileUnit.MILLIVOLTS,
            parameters.getValue("bluetooth.controller.voltage" to null).unit,
        )
        assertEquals(
            PowerProfileComponent.DISPLAY,
            parameters.getValue("screen.on.display2" to null).component,
        )
        val transmit = parameters.getValue("modem/active[rat=NR,nrFrequency=MMWAVE]/transmit" to 4)
        assertEquals(PowerProfileComponent.MODEM, transmit.component)
        assertEquals(88.25, transmit.value, 0.0)
        assertTrue(snapshot.raw.all { it.source == PowerProfileSource.FRAMEWORK_RESOURCE })
        assertTrue(snapshot.raw.any { it.key == "vendor.unknown" && it.value == 9.0 })
        assertTrue(
            snapshot.raw.any {
                it.key == "wifi.controller.tx_levels" && it.value == null && it.presenceConfirmed
            },
        )
    }

    @Test
    fun resourceZeroAndDifferentFrameworkValueRemainInRawWhileMissingZeroStaysUninterpreted() {
        val snapshot = collectPowerProfile(::resourceFixture, {
            readEffectivePowerProfile(
                RuntimeEnvironment.getApplication(),
                it,
                ProfileMethods::class.java,
            )
        })

        val voltage = snapshot.components.single { it.key == "bluetooth.controller.voltage" }
        assertEquals(3600.0, voltage.value, 0.0)
        assertEquals(
            setOf(0.0, 3600.0),
            snapshot.raw.filter { it.key == voltage.key }.map { it.value }.toSet(),
        )
        assertTrue(snapshot.raw.any { it.key == "cpu.suspend" && it.value == 0.0 && !it.presenceConfirmed })
        assertFalse(snapshot.components.any { it.key == "cpu.suspend" })
        val indexed =
            snapshot.raw.filter {
                it.key == "cpu.core_speeds.cluster2" &&
                    it.source == PowerProfileSource.FRAMEWORK_EFFECTIVE
            }
        assertEquals(listOf(0 to 310_000.0, 1 to 650_000.0), indexed.map { it.index to it.value })
        assertTrue(snapshot.raw.any { it.key == "cpu.idle" && it.value == 0.0 && it.presenceConfirmed })
    }

    @Suppress("UNUSED_PARAMETER", "unused")
    class ProfileMethods(context: Context) {
        private val entries = mapOf(
            "battery.capacity" to listOf(4111.0),
            "cpu.idle" to listOf(0.0),
            "cpu.core_speeds.cluster2" to listOf(310_000.0, 650_000.0),
            "bluetooth.controller.voltage" to listOf(3600.0),
        )

        fun getNumElements(key: String): Int = entries[key]?.size ?: 0
        fun getAveragePower(key: String): Double = entries[key]?.first() ?: 0.0
        fun getAveragePower(key: String, index: Int): Double =
            entries[key]?.let { it[index.coerceAtMost(it.lastIndex)] } ?: 0.0
    }

    @Test
    fun concurrentTabLoadsShareOneResultAndRefreshRepeatsFailedAccess() = runBlocking {
        val loads = AtomicInteger()
        val empty = SystemPowerProfileSnapshot(null, emptyList(), emptyList())
        val cache = SystemPowerProfileCache(reader = {
            if (loads.incrementAndGet() == 1) empty else collectPowerProfile(::resourceFixture, { emptyList() })
        })

        val rawFirst = async { cache.load() }
        val battery = async { cache.load() }
        assertSame(empty, rawFirst.await())
        assertSame(empty, battery.await())
        assertEquals(1, loads.get())

        cache.invalidate()
        val refreshed = cache.load()
        assertEquals(4111.0, requireNotNull(refreshed.nominalCapacityMah), 0.0)
        assertSame(refreshed, cache.load())
        assertEquals(2, loads.get())
    }

    @Test
    fun profileIsExportedWithDiagnosticsAndDoesNotAlterHistoryFiles() {
        val context = RuntimeEnvironment.getApplication()
        val records = listOf(
            LogRecord(
                status = 0,
                charge = 65,
                time = 1000,
                temperature = 220,
                voltage = 4000,
            ),
        )

        fun historyJson() = ByteArrayOutputStream().apply {
            DeviceDataBackup.writeHistory(context, this, records.asSequence())
        }.toString(Charsets.UTF_8.name())

        fun historyCsv() = ByteArrayOutputStream().apply {
            LogExport.writeCsv(context, this, records, includeHeader = true)
        }.toString(Charsets.UTF_8.name())

        val previousJson = historyJson()
        val previousCsv = historyCsv()

        val profile = collectPowerProfile(::resourceFixture, { emptyList() })
        val cache = DiagnosticsProjectionCache()
        val format = DiagnosticsFormat(1, false, Locale.US)
        val raw = cache.groups(emptyList(), format, DiagnosticsTab.RAW, profile)
        val battery = cache.groups(emptyList(), format, DiagnosticsTab.BATTERY, profile)
        val components = cache.groups(emptyList(), format, DiagnosticsTab.COMPONENTS, profile)
        assertTrue(raw.flatMap { it.rows }.any { it.rawKey == "cpu.idle" && it.rawValue == "0.0" })
        assertEquals(
            "mAh",
            battery.flatMap { it.rows }.single { it.rawKey == "battery.capacity" }.unit,
        )
        assertEquals(
            "mV",
            components.flatMap { it.rows }
                .single { it.rawKey == "bluetooth.controller.voltage" }.unit,
        )

        val groups = battery + components + raw
        val standard =
            diagnosticReport(groups, Int::toString, includeRaw = false, locale = Locale.US)
        val detailed =
            diagnosticReport(groups, Int::toString, includeRaw = true, locale = Locale.US)
        assertEquals(1, standard.lineSequence().count { it.startsWith("battery.capacity:") })
        assertEquals(1, standard.lineSequence().count { it.startsWith("cpu.core_speeds.cluster2[1]:") })
        assertFalse(standard.contains("vendor.unknown"))
        assertFalse(standard.contains("android:xml/power_profile"))
        assertTrue(detailed.contains("vendor.unknown: 9.0"))
        assertTrue(detailed.contains("wifi.controller.tx_levels: []"))
        assertTrue(detailed.contains("android:xml/power_profile"))
        assertEquals(previousJson, historyJson())
        assertEquals(previousCsv, historyCsv())
    }

    private fun resourceFixture(): List<PowerProfileRawValue> {
        val xml = """
            <device>
                <item name="battery.capacity">4111</item>
                <item name="cpu.idle">0</item>
                <array name="cpu.clusters.cores"><value>4</value><value>2</value></array>
                <array name="cpu.core_speeds.cluster2"><value>310000</value><value>620000</value></array>
                <item name="bluetooth.controller.voltage">0</item>
                <array name="wifi.controller.tx_levels" />
                <item name="screen.on.display2">19.5</item>
                <item name="vendor.unknown">9</item>
                <modem>
                    <sleep>0</sleep>
                    <active rat="NR" nrFrequency="MMWAVE">
                        <receive>13</receive>
                        <transmit level="4">88.25</transmit>
                    </active>
                </modem>
            </device>
        """.trimIndent()
        return parsePowerProfile(Xml.newPullParser().apply { setInput(xml.reader()) })
    }
}
