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

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import codes.swistak.batterymonitor.advancedstats.MAX_BATTERY_CAPACITY_MAH
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.util.concurrent.atomic.AtomicInteger

internal enum class PowerProfileComponent {
    CPU,
    DISPLAY,
    WIFI,
    BLUETOOTH,
    MODEM,
    GNSS,
    AUDIO,
    VIDEO,
    CAMERA,
    MEMORY,
    OTHER,
}

internal enum class PowerProfileUnit { MILLIAMPS, MILLIVOLTS, KILOHERTZ, COUNT, UNITLESS }

internal enum class PowerProfileSource { FRAMEWORK_RESOURCE, FRAMEWORK_EFFECTIVE }

internal data class PowerProfileParameter(
    val component: PowerProfileComponent,
    val key: String,
    val index: Int?,
    val value: Double,
    val unit: PowerProfileUnit,
)

internal data class PowerProfileRawValue(
    val key: String,
    val index: Int?,
    val value: Double?, // Null is a declared empty array.
    val source: PowerProfileSource,
    val presenceConfirmed: Boolean = true,
    val originKey: String? = null,
    val expectedArraySize: Int? = null,
)

internal data class SystemPowerProfileSnapshot(
    val nominalCapacityMah: Double?,
    val components: List<PowerProfileParameter>,
    val raw: List<PowerProfileRawValue>,
)

internal class SystemPowerProfileCache(
    private val reader: () -> SystemPowerProfileSnapshot,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(context: Context) : this({ readSystemPowerProfile(context.applicationContext) })

    private val mutex = Mutex()
    private val generation = AtomicInteger()
    private var cached: SystemPowerProfileSnapshot? = null
    private var cachedGeneration = -1

    fun invalidate() {
        generation.incrementAndGet()
    }

    suspend fun load(): SystemPowerProfileSnapshot = withContext(dispatcher) {
        mutex.withLock {
            var currentGeneration = generation.get()
            while (cachedGeneration != currentGeneration) {
                val snapshot = reader()
                if (currentGeneration == generation.get()) {
                    cached = snapshot
                    cachedGeneration = currentGeneration
                }
                currentGeneration = generation.get()
            }
            checkNotNull(cached)
        }
    }
}

private const val BATTERY_CAPACITY = "battery.capacity"

private val BLUETOOTH_CONFIG_KEYS = mapOf(
    "bluetooth.controller.idle" to "config_bluetooth_idle_cur_ma",
    "bluetooth.controller.rx" to "config_bluetooth_rx_cur_ma",
    "bluetooth.controller.tx" to "config_bluetooth_tx_cur_ma",
    "bluetooth.controller.voltage" to "config_bluetooth_operating_voltage_mv",
)

private val KNOWN_KEYS = listOf(
    BATTERY_CAPACITY, "cpu.suspend", "cpu.idle", "cpu.active", "cpu.clusters.cores",
    "screen.on", "screen.full", "ambient.on", "wifi.on", "wifi.active", "wifi.scan",
    "wifi.batchedscan", "wifi.controller.idle", "wifi.controller.rx", "wifi.controller.tx",
    "wifi.controller.tx_levels", "wifi.controller.voltage", "bluetooth.on", "bluetooth.active",
    "bluetooth.at", "modem.controller.sleep", "modem.controller.idle", "modem.controller.rx",
    "modem.controller.tx", "modem.controller.voltage", "radio.active", "radio.on",
    "radio.scanning", "gps.on", "gps.signalqualitybased", "gps.voltage", "audio", "video",
    "camera.avg", "camera.flashlight", "memory.bandwidths",
) + BLUETOOTH_CONFIG_KEYS.keys

private fun readSystemPowerProfile(context: Context): SystemPowerProfileSnapshot = collectPowerProfile(
    resource = { readFrameworkPowerProfile(context.resources) },
    reflected = { readEffectivePowerProfile(context, it) },
    config = { readBluetoothConfig(context.resources, it) },
)

internal fun collectPowerProfile(
    resource: () -> List<PowerProfileRawValue>,
    reflected: (List<PowerProfileRawValue>) -> List<PowerProfileRawValue>,
    config: (List<PowerProfileRawValue>) -> List<PowerProfileRawValue> = { emptyList() },
): SystemPowerProfileSnapshot {
    val xml = profileAccess(resource).orEmpty()
    val effective = profileAccess { reflected(xml) }.orEmpty()
    val observations = xml + effective + profileAccess { config(xml + effective) }.orEmpty()
    val known = CpuProfileSteps.select(observations).asSequence().filter { reading ->
        val value = reading.value ?: return@filter false
        val validCapacity = reading.key != BATTERY_CAPACITY || (value > 0 && value <= MAX_BATTERY_CAPACITY_MAH)
        reading.presenceConfirmed && value.isFinite() && validCapacity
    }.associateBy { it.key to it.index }
    val nominalCapacity =
        known[BATTERY_CAPACITY to null]?.value ?: known[BATTERY_CAPACITY to 0]?.value
    val components = known.values.mapNotNull { reading ->
        val key = reading.key
        val value = reading.value ?: return@mapNotNull null
        val component = when (key.substringBefore('.').substringBefore('/')) {
            "cpu" -> PowerProfileComponent.CPU
            "screen", "ambient", "display" -> PowerProfileComponent.DISPLAY
            "wifi" -> PowerProfileComponent.WIFI
            "bluetooth" -> PowerProfileComponent.BLUETOOTH
            "modem", "radio" -> PowerProfileComponent.MODEM
            "gps", "gnss" -> PowerProfileComponent.GNSS
            "audio" -> PowerProfileComponent.AUDIO
            "video" -> PowerProfileComponent.VIDEO
            "camera", "flashlight" -> PowerProfileComponent.CAMERA
            "memory" -> PowerProfileComponent.MEMORY
            "dsp", "sensor", "sensors", "uwb" -> PowerProfileComponent.OTHER
            else -> return@mapNotNull null
        }
        // The framework can expose the same legacy display parameter under its display-0 alias.
        if (key in LEGACY_DISPLAY_KEYS && ("$key.display0" to reading.index) in known) return@mapNotNull null
        PowerProfileParameter(component, key, reading.index, value, powerProfileUnit(key))
    }.sortedWith(compareBy({ it.component }, { it.key }, { it.index }))
    val raw = observations.sortedWith(compareBy({ it.key }, { it.index }, { it.source }))
    return SystemPowerProfileSnapshot(nominalCapacity, components, raw)
}

private val LEGACY_DISPLAY_KEYS = listOf("screen.on", "screen.full", "ambient.on")

private object CpuProfileSteps {
    private val aliases = listOf(
        "cpu.core_speeds" to "cpu.core_power",
        "cpu.speeds" to "cpu.active",
    )

    private fun clusterNumber(key: String): Int? =
        if (key.startsWith("cpu.")) key.substringAfterLast(".cluster", "").toIntOrNull()?.takeIf { it >= 0 } else null

    fun addClusterKeys(keys: MutableSet<String>, ordinals: IntRange) {
        val clusters = keys.mapNotNullTo(mutableSetOf(), ::clusterNumber)
        clusters.addAll(ordinals)
        clusters.forEach { cluster ->
            aliases.forEach { (speeds, power) ->
                keys.add("$speeds.cluster$cluster")
                keys.add("$power.cluster$cluster")
            }
            keys.add("cpu.cluster_power.cluster$cluster")
        }
    }

    fun select(observations: List<PowerProfileRawValue>): List<PowerProfileRawValue> {
        val (arrays, other) = observations.partition { reading ->
            val name = reading.key.substringBeforeLast('.')
            reading.index != null && reading.presenceConfirmed && clusterNumber(reading.key) != null &&
                aliases.any { (speeds, power) -> name == speeds || name == power }
        }
        return other + arrays.groupBy { it.key.substringAfterLast('.') }.flatMap { (cluster, entries) ->
            val bySource = entries.groupBy { it.source }.values.toList().asReversed().map { source ->
                source.groupBy { it.key }.filterValues(::completeArray)
            }
            val candidates = aliases.flatMap { (speedKey, powerKey) ->
                bySource.map { source ->
                    source["$speedKey.$cluster"].orEmpty() to source["$powerKey.$cluster"].orEmpty()
                }
            }
            val (speeds, currents) = candidates.firstOrNull { (speeds, currents) -> matches(speeds, currents) }
                ?: candidates.firstOrNull { (speeds, currents) -> speeds.isNotEmpty() || currents.isNotEmpty() }
                ?: return@flatMap emptyList()
            speeds + currents
        }
    }

    private fun completeArray(values: List<PowerProfileRawValue>): Boolean = values.withIndex().all { (i, row) ->
        row.index == i && (row.expectedArraySize == null || row.expectedArraySize == values.size)
    }

    private fun matches(speeds: List<PowerProfileRawValue>, currents: List<PowerProfileRawValue>): Boolean =
        speeds.isNotEmpty() && speeds.size == currents.size && speeds.indices.all { i ->
            val speed = speeds[i].value ?: return@all false
            val current = currents[i].value ?: return@all false
            speed.isFinite() && speed > 0 && current.isFinite() && current >= 0
        }
}

private val KNOWN_ARRAYS = setOf(
    "wifi.controller.tx_levels",
    "wifi.batchedscan",
    "modem.controller.tx",
    "gps.signalqualitybased",
    "memory.bandwidths",
)

private fun expectsIndexedProfileValues(key: String): Boolean =
    key in KNOWN_ARRAYS || key.startsWith("cpu.core_speeds.") || key.startsWith("cpu.speeds.") ||
        key.startsWith("cpu.core_power.") || key.startsWith("cpu.active.cluster") ||
        key.startsWith("cpu.scaling_step_power.") || key.startsWith("cpu.power_brackets.")

private fun powerProfileUnit(key: String): PowerProfileUnit = when {
    key.endsWith(".voltage") || key.endsWith(".voltage_mv") -> PowerProfileUnit.MILLIVOLTS

    key == "cpu.clusters.cores" || key.endsWith(".count") -> PowerProfileUnit.COUNT

    key.startsWith(
        "cpu.core_speeds.",
    ) || key.startsWith("cpu.speeds.") || key.endsWith("_khz") -> PowerProfileUnit.KILOHERTZ

    key.startsWith("cpu.power_brackets.") -> PowerProfileUnit.UNITLESS

    else -> PowerProfileUnit.MILLIAMPS
}

@SuppressLint("DiscouragedApi")
internal fun powerProfileResourceId(resources: Resources): Int =
    resources.getIdentifier("power_profile", "xml", "android")

private fun readFrameworkPowerProfile(resources: Resources): List<PowerProfileRawValue> {
    val id = powerProfileResourceId(resources)
    if (id == 0) return emptyList()
    return resources.getXml(id).use(::parsePowerProfile)
}

internal fun parsePowerProfile(parser: XmlPullParser): List<PowerProfileRawValue> = buildList {
    if (parser.nextTag() != XmlPullParser.START_TAG || parser.name != "device") return@buildList

    fun readValue(key: String?, index: Int? = null) {
        val value = parser.nextText().trim().toDoubleOrNull()
        if (!key.isNullOrEmpty() && value != null) {
            add(PowerProfileRawValue(key, index, value, PowerProfileSource.FRAMEWORK_RESOURCE))
        }
    }

    var array: String? = null
    var arrayIndex = 0
    var inModem = false
    var modemActivePath: String? = null
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        val depth = parser.depth
        if (parser.eventType == XmlPullParser.END_TAG) {
            if (depth == 2) {
                if (array != null && arrayIndex == 0) {
                    add(
                        PowerProfileRawValue(
                            array,
                            null,
                            null,
                            PowerProfileSource.FRAMEWORK_RESOURCE,
                        ),
                    )
                }
                array = null
                inModem = false
            }
            if (depth == 3) modemActivePath = null
            continue
        }
        if (parser.eventType != XmlPullParser.START_TAG) continue
        val tag = parser.name
        when (depth) {
            2 -> when (tag) {
                "item" -> readValue(parser.getAttributeValue(null, "name"))

                "array" -> {
                    array = parser.getAttributeValue(null, "name")
                    arrayIndex = 0
                }

                "modem" -> inModem = true
            }

            3 -> when {
                array != null && tag == "value" -> readValue(array, arrayIndex++)

                inModem && tag in listOf("sleep", "idle") -> readValue("modem/$tag")

                inModem && tag == "active" -> {
                    val qualifiers = listOfNotNull(
                        parser.getAttributeValue(null, "rat")?.let { "rat=$it" },
                        parser.getAttributeValue(null, "nrFrequency")?.let { "nrFrequency=$it" },
                    )
                    modemActivePath = if (qualifiers.isEmpty()) "modem/active" else "modem/active${
                        qualifiers.joinToString(
                            ",",
                            "[",
                            "]",
                        )
                    }"
                }
            }

            4 -> modemActivePath?.let { path ->
                when (tag) {
                    "receive" -> readValue("$path/receive")

                    "transmit" -> readValue(
                        "$path/transmit",
                        parser.getAttributeValue(null, "level")?.toIntOrNull(),
                    )

                    else -> Unit
                }
            }
        }
    }
}

@SuppressLint("PrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi")
internal fun readEffectivePowerProfile(
    context: Context,
    resource: List<PowerProfileRawValue>,
    type: Class<*> = Class.forName("com.android.internal.os.PowerProfile"),
): List<PowerProfileRawValue> {
    val profile = type.getConstructor(Context::class.java).newInstance(context)
    val getScalar = profileAccess { type.getMethod("getAveragePower", String::class.java) }
    val getIndexed = profileAccess {
        type.getMethod(
            "getAveragePower",
            String::class.java,
            Int::class.javaPrimitiveType,
        )
    }
    val getCount = profileAccess { type.getMethod("getNumElements", String::class.java) }
    val getOrDefault = profileAccess {
        type.getMethod(
            "getAveragePowerOrDefault",
            String::class.java,
            Double::class.javaPrimitiveType,
        )
    }

    fun readMap(name: String): Map<*, *>? = profileAccess {
        type.getDeclaredField(name).apply { isAccessible = true }.get(null) as? Map<*, *>
    }

    fun ordinals(method: String): IntRange {
        val count = profileAccess { type.getMethod(method).invoke(profile) as? Int } ?: 0
        return 0 until count.coerceIn(0, 64)
    }

    val resourceByKey = resource.filterNot { '/' in it.key }.groupBy { it.key }
    val scalars = readMap("sPowerItemMap")
    val arrays = readMap("sPowerArrayMap")
    val keys = buildSet {
        addAll(resourceByKey.keys)
        addAll(scalars?.keys.orEmpty().filterIsInstance<String>())
        addAll(arrays?.keys.orEmpty().filterIsInstance<String>())
        addAll(KNOWN_KEYS)
        CpuProfileSteps.addClusterKeys(this, ordinals("getNumCpuClusters"))
        ordinals("getNumDisplays").forEach { display ->
            LEGACY_DISPLAY_KEYS.forEach { add("$it.display$display") }
        }
    }
    return buildList {
        for (key in keys) {
            fun addReading(index: Int?, value: Number?, confirmed: Boolean, expectedArraySize: Int? = null) {
                if (value != null) {
                    add(
                        PowerProfileRawValue(
                            key,
                            index,
                            value.toDouble(),
                            PowerProfileSource.FRAMEWORK_EFFECTIVE,
                            confirmed,
                            expectedArraySize = expectedArraySize,
                        ),
                    )
                }
            }

            val mapScalar = scalars?.get(key) as? Number
            val mapArray = arrays?.get(key) as? Array<*>
            val xmlIndexes = resourceByKey[key].orEmpty().mapNotNull { it.index }
            val count =
                profileAccess { getCount?.invoke(profile, key) as? Int }?.takeIf { it in 0..4096 }
            val knownArray = expectsIndexedProfileValues(key)
            when {
                mapScalar != null -> addReading(null, mapScalar, true)

                mapArray?.isEmpty() == true -> add(
                    PowerProfileRawValue(
                        key,
                        null,
                        null,
                        PowerProfileSource.FRAMEWORK_EFFECTIVE,
                    ),
                )

                mapArray != null -> mapArray.forEachIndexed { index, value ->
                    addReading(index, value as? Number, true, mapArray.size)
                }

                (count ?: 0) > 1 || xmlIndexes.isNotEmpty() || (count == 1 && knownArray) -> {
                    val indices = count?.let { 0 until it } ?: xmlIndexes
                    // A scalar getter may expose only the first element of a longer array.
                    val expectedSize = count ?: xmlIndexes.maxOrNull()?.plus(1)
                    if (getIndexed == null && indices.any()) {
                        addReading(
                            0,
                            profileAccess { getScalar?.invoke(profile, key) as? Number },
                            true,
                            expectedSize,
                        )
                    } else {
                        for (index in indices) {
                            addReading(
                                index,
                                profileAccess {
                                    getIndexed?.invoke(
                                        profile,
                                        key,
                                        index,
                                    ) as? Number
                                },
                                true,
                                expectedSize,
                            )
                        }
                    }
                }

                else -> {
                    val explicit = profileAccess {
                        getOrDefault?.invoke(
                            profile,
                            key,
                            Double.NaN,
                        ) as? Double
                    }?.takeIf { it.isFinite() }
                    val value =
                        explicit ?: profileAccess { getScalar?.invoke(profile, key) as? Double }
                    val arrayWithoutShape = knownArray && count == null
                    val confirmed =
                        explicit != null || count == 1 || (value != null && value != 0.0)
                    addReading(
                        if (arrayWithoutShape) 0 else null,
                        value,
                        confirmed && !arrayWithoutShape,
                    )
                }
            }
        }
    }
}

@SuppressLint("DiscouragedApi")
private fun readBluetoothConfig(resources: Resources, known: List<PowerProfileRawValue>): List<PowerProfileRawValue> =
    BLUETOOTH_CONFIG_KEYS.mapNotNull { (key, name) ->
        if (known.any {
                it.key == key && it.presenceConfirmed && (
                    it.source == PowerProfileSource.FRAMEWORK_EFFECTIVE || (
                        it.value
                            ?: 0.0
                        ) > 0
                    )
            }
        ) return@mapNotNull null
        val id = resources.getIdentifier(name, "integer", "android")
        if (id == 0) return@mapNotNull null
        val value =
            profileAccess { resources.getInteger(id) }?.takeIf { it > 0 } ?: return@mapNotNull null
        PowerProfileRawValue(
            key,
            null,
            value.toDouble(),
            PowerProfileSource.FRAMEWORK_EFFECTIVE,
            originKey = "android:integer/$name",
        )
    }

private inline fun <T> profileAccess(read: () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
} catch (_: LinkageError) {
    null
}
