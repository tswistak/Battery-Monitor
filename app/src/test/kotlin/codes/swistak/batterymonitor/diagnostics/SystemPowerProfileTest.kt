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
    fun onePlus2XmlProjectsBothLegacyClustersWithSourceIndicesAndUnits() {
        val arrays = mapOf(
            "cpu.active.cluster0" to listOf(
                24.14, 27.2, 32.3, 36.94, 41.57, 49.87, 57.84, 79.8, 88.81, 102.4, 110.9,
            ),
            "cpu.active.cluster1" to listOf(
                86.83, 103.24, 129.38, 155.42, 177.99, 195.55, 265.09, 292.77, 322.13, 348.19, 370.18, 405.51,
            ),
            "cpu.speeds.cluster0" to listOf(
                384000.0, 460800.0, 600000.0, 672000.0, 768000.0, 864000.0, 960000.0, 1248000.0, 1344000.0,
                1478400.0, 1555200.0,
            ),
            "cpu.speeds.cluster1" to listOf(
                384000.0, 480000.0, 633600.0, 768000.0, 864000.0, 960000.0, 1248000.0, 1344000.0, 1440000.0,
                1536000.0, 1632000.0, 1766000.0,
            ),
            "cpu.clusters.cores" to listOf(4.0, 4.0),
        )
        val xml = buildString {
            append("""<device><item name="cpu.idle">4.92</item><item name="cpu.suspend">5.58</item>""")
            arrays.forEach { (key, values) ->
                append("""<array name="$key">""")
                values.forEach { append("<value>$it</value>") }
                append("</array>")
            }
            append("</device>")
        }
        val profile = collectPowerProfile({ parseXml(xml) }, { throw IllegalAccessException() })
        val cache = DiagnosticsProjectionCache()
        val format = DiagnosticsFormat(1, false, Locale.US)
        val rows = cache.groups(emptyList(), format, DiagnosticsTab.COMPONENTS, profile).flatMap { it.rows }
        val raw = cache.groups(emptyList(), format, DiagnosticsTab.RAW, profile).flatMap { it.rows }
        arrays.forEach { (key, values) ->
            val unit = when {
                key.startsWith("cpu.speeds.") -> "kHz"
                key.startsWith("cpu.active.") -> "mA"
                else -> ""
            }
            values.forEachIndexed { index, value ->
                val indexedKey = "$key[$index]"
                val row = rows.single { it.rawKey == indexedKey }
                assertEquals(unit, row.unit)
                assertEquals(value.toString(), row.rawValue)
                assertEquals(value.toString(), raw.single { it.rawKey == indexedKey }.rawValue)
            }
        }
        assertEquals("4.92", rows.single { it.rawKey == "cpu.idle" }.rawValue)
        assertEquals("5.58", rows.single { it.rawKey == "cpu.suspend" }.rawValue)
        assertFalse(rows.any { it.unit == "mAh" })
    }

    @Test
    fun effectiveLookupDiscoversLegacyArraysIncludingOneStepAndSparseClusters() {
        val profile = collectPowerProfile(
            { parseXml("""<device><item name="cpu.cluster_power.cluster7">9</item></device>""") },
            { readEffectivePowerProfile(RuntimeEnvironment.getApplication(), it, LegacyProfileMethods::class.java) },
        )
        val parameters = profile.components.associate { (component, key, index, value) ->
            assertEquals(PowerProfileComponent.CPU, component)
            (key to index) to value
        }
        assertEquals(18.0, parameters.getValue("cpu.active" to null), 0.0)
        assertEquals(9.0, parameters.getValue("cpu.cluster_power.cluster7" to null), 0.0)
        assertEquals(384000.0, parameters.getValue("cpu.speeds.cluster0" to 0), 0.0)
        assertEquals(24.14, parameters.getValue("cpu.active.cluster0" to 0), 0.0)
        assertEquals(480000.0, parameters.getValue("cpu.speeds.cluster7" to 1), 0.0)
        assertEquals(103.24, parameters.getValue("cpu.active.cluster7" to 1), 0.0)
    }

    @Suppress("UNUSED_PARAMETER", "unused")
    class LegacyProfileMethods(context: Context) {
        private val entries = mapOf(
            "cpu.active" to listOf(18.0),
            "cpu.speeds.cluster0" to listOf(384000.0),
            "cpu.active.cluster0" to listOf(24.14),
            "cpu.speeds.cluster7" to listOf(384000.0, 480000.0),
            "cpu.active.cluster7" to listOf(86.83, 103.24),
        )

        fun getNumCpuClusters(): Int = entries.keys.count { it.startsWith("cpu.speeds.cluster") }
        fun getNumElements(key: String): Int = entries[key]?.size ?: 0
        fun getAveragePower(key: String): Double = entries[key]?.first() ?: 0.0
        fun getAveragePower(key: String, index: Int): Double = entries[key]?.get(index) ?: 0.0
    }

    @Test
    fun scalarOnlyReflectionKeepsCompleteXmlPairsAndGenuineSingleSteps() {
        verifyPartialProfile(ScalarOnlyProfile::class.java)
    }

    @Test
    fun inaccessibleLaterIndicesDoNotShortenBothArraysToTheSamePrefix() {
        verifyPartialProfile(PartialIndexedProfile::class.java)
    }

    private fun verifyPartialProfile(type: Class<*>) {
        val xml = """
            <device>
                <array name="cpu.core_speeds.cluster0"><value>384000</value><value>460800</value></array>
                <array name="cpu.core_power.cluster0"><value>24.14</value><value>27.2</value></array>
                <array name="cpu.speeds.cluster1"><value>384000</value><value>480000</value></array>
                <array name="cpu.active.cluster1"><value>86.83</value><value>103.24</value></array>
                <array name="cpu.speeds.cluster2"><value>384000</value></array>
                <array name="cpu.active.cluster2"><value>20</value></array>
            </device>
        """.trimIndent()
        val profile = collectPowerProfile(
            { parseXml(xml) },
            { readEffectivePowerProfile(RuntimeEnvironment.getApplication(), it, type) },
        )
        assertEquals(
            mapOf(
                "cpu.core_speeds.cluster0" to listOf(384000.0, 460800.0),
                "cpu.core_power.cluster0" to listOf(24.14, 27.2),
                "cpu.speeds.cluster1" to listOf(384000.0, 480000.0),
                "cpu.active.cluster1" to listOf(86.83, 103.24),
                "cpu.speeds.cluster2" to listOf(500000.0),
                "cpu.active.cluster2" to listOf(22.0),
            ),
            profile.components.groupBy({ it.key }, { it.value }),
        )
        val raw = profile.raw.filter { it.source == PowerProfileSource.FRAMEWORK_EFFECTIVE && it.index == 0 }
            .associate { it.key to it.value }
        assertEquals(400000.0, requireNotNull(raw["cpu.core_speeds.cluster0"]), 0.0)
        assertEquals(25.0, requireNotNull(raw["cpu.core_power.cluster0"]), 0.0)
        assertEquals(410000.0, requireNotNull(raw["cpu.speeds.cluster1"]), 0.0)
        assertEquals(88.0, requireNotNull(raw["cpu.active.cluster1"]), 0.0)
        assertTrue(profile.raw.containsAll(parseXml(xml)))
    }

    open class ScalarOnlyProfile(val context: Context) {
        private val entries = mapOf(
            "cpu.core_speeds.cluster0" to listOf(400000.0, 600000.0),
            "cpu.core_power.cluster0" to listOf(25.0, 32.0),
            "cpu.speeds.cluster1" to listOf(410000.0, 610000.0),
            "cpu.active.cluster1" to listOf(88.0, 104.0),
            "cpu.speeds.cluster2" to listOf(500000.0),
            "cpu.active.cluster2" to listOf(22.0),
        )

        fun getNumElements(key: String): Int {
            if (key.endsWith(".cluster1")) throw IllegalAccessException()
            return entries[key]?.size ?: 0
        }

        fun getAveragePower(key: String): Double = entries[key]?.first() ?: 0.0
    }

    class PartialIndexedProfile(context: Context) : ScalarOnlyProfile(context) {
        fun getAveragePower(key: String, index: Int): Double {
            if (index > 0) throw IllegalAccessException()
            return getAveragePower(key)
        }
    }

    @Test
    fun aliasesAreSelectedPerClusterWithoutSplicingEffectiveAndResourceArrays() {
        val xml = """
            <device>
                <array name="cpu.active"><value>3</value><value>4</value></array>
                <array name="cpu.speeds.cluster0"><value>384000</value></array>
                <array name="cpu.active.cluster0"><value>24.14</value></array>
                <array name="cpu.core_speeds.cluster0"><value>400000</value><value>600000</value></array>
                <array name="cpu.core_power.cluster0"><value>25</value><value>32</value></array>
                <array name="cpu.speeds.cluster5"><value>480000</value></array>
                <array name="cpu.active.cluster5"><value>103.24</value></array>
                <array name="cpu.core_speeds.cluster5"><value>410000</value><value>610000</value></array>
                <array name="cpu.core_power.cluster5"><value>11</value></array>
            </device>
        """.trimIndent()
        val effective = listOf(
            PowerProfileRawValue("cpu.core_speeds.cluster0", 0, 420000.0, PowerProfileSource.FRAMEWORK_EFFECTIVE),
            PowerProfileRawValue("cpu.core_speeds.cluster0", 1, 620000.0, PowerProfileSource.FRAMEWORK_EFFECTIVE),
            PowerProfileRawValue("cpu.core_power.cluster0", 0, 26.0, PowerProfileSource.FRAMEWORK_EFFECTIVE),
        )
        val profile = collectPowerProfile({ parseXml(xml) }, { effective })
        val parameters = profile.components.groupBy({ it.key }, { it.value })
        assertEquals(
            mapOf(
                "cpu.active" to listOf(3.0, 4.0),
                "cpu.core_speeds.cluster0" to listOf(400000.0, 600000.0),
                "cpu.core_power.cluster0" to listOf(25.0, 32.0),
                "cpu.speeds.cluster5" to listOf(480000.0),
                "cpu.active.cluster5" to listOf(103.24),
            ),
            parameters,
        )
        assertTrue(profile.raw.containsAll(parseXml(xml) + effective))
        val cache = DiagnosticsProjectionCache()
        val format = DiagnosticsFormat(1, false, Locale.US)
        val groups = cache.groups(emptyList(), format, DiagnosticsTab.COMPONENTS, profile) +
            cache.groups(emptyList(), format, DiagnosticsTab.RAW, profile)
        val standard = diagnosticReport(groups, Int::toString, includeRaw = false, locale = Locale.US)
        val detailed = diagnosticReport(groups, Int::toString, includeRaw = true, locale = Locale.US)
        assertFalse(standard.contains("cpu.active.cluster0"))
        assertFalse(standard.contains("cpu.core_power.cluster5"))
        assertTrue(detailed.contains("cpu.active.cluster0[0]: 24.14"))
        assertTrue(detailed.contains("cpu.core_power.cluster5[0]: 11.0"))
        assertTrue(detailed.contains("cpu.core_power.cluster0[0]: 26.0"))
    }

    @Test
    fun implausibleNominalCapacityRemainsRawOnly() {
        for (capacity in listOf(-1.0, 0.0, 100001.0, Double.MAX_VALUE)) {
            val xml = """<device><item name="battery.capacity">$capacity</item></device>"""
            val profile = collectPowerProfile({ parseXml(xml) }, { emptyList() })
            assertEquals(null, profile.nominalCapacityMah)
            assertEquals(capacity, requireNotNull(profile.raw.single().value), 0.0)
        }
        val xml = """<device><item name="battery.capacity">4000</item></device>"""
        val profile = collectPowerProfile({ parseXml(xml) }, {
            listOf(PowerProfileRawValue("battery.capacity", null, 0.0, PowerProfileSource.FRAMEWORK_EFFECTIVE))
        })
        assertEquals(4000.0, requireNotNull(profile.nominalCapacityMah), 0.0)
        assertEquals(listOf(4000.0, 0.0), profile.raw.map { it.value })
    }

    private fun parseXml(xml: String): List<PowerProfileRawValue> =
        parsePowerProfile(Xml.newPullParser().apply { setInput(xml.reader()) })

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
