package codes.swistak.batterymonitor.monitoring.probe

private val integers = setOf(
    "currentNowUa", "currentAverageUa", "chargeCounterUah", "energyCounterNwh", "capacityPct", "bmStatus",
    "chargeTimeRemainingMs", "dischargeTimeRemainingMs", "stateOfHealthPct", "cycleCount", "levelPct",
    "status", "health", "plugged", "voltageMv", "temperatureDeciC", "maxChargingCurrentUa", "maxChargingVoltageUv",
    "chargingStatus", "chargingPolicy", "selectedCurrentUa", "selectedAverageUa", "powerMw", "remainingUah",
    "fullChargeUah", "designChargeUah", "chargingProfile", "configuredLimitPct", "effectiveLimitPct", "targetPct",
    "predictedChargeMs", "predictedDischargeMs", "thermalStatus", "powerMonitorCount", "powerMonitorEnergyUws",
    "oemChargeType", "oemChargerTechnology", "oemHvCharger", "oemProtocolType", "oemAdapterPowerW",
    "broadcastAgeMs", "selectedCurrentAgeMs", "counterAgeMs", "limitAgeMs",
)
private val booleans = setOf(
    "isCharging", "isPowerSaveMode", "isDeviceIdleMode", "isInteractive", "chargingRestricted", "limitReached",
    "limitPending", "currentInverted", "counterReliable", "powerMonitorsAvailable",
    "oemFastCharge", "oemSuperFastCharge",
)
private val numbers = setOf("thermalHeadroom", "currentScale", "counterScale")
private val sources = setOf(
    "battery_manager", "broadcast", "sysfs", "shizuku", "root", "shell", "oem", "derived", "unknown",
)
private val enums = mapOf(
    "currentSource" to sources,
    "counterSource" to sources,
    "oemSource" to sources,
    "targetSource" to setOf("device", "custom", "default"),
    "limitState" to setOf("fixed", "none", "unavailable", "pending"),
)

internal const val MAX_AGE_MS = 15_000L
private const val MAX_JSON_BYTES = 8192

internal class ProbeFields(previous: ProbeFields? = null) {
    private val values: MutableMap<String, Any> = LinkedHashMap(previous?.values.orEmpty())

    operator fun get(name: String): Any? = values[name]

    fun include(readings: ProbeFields) {
        values.putAll(readings.values)
    }

    fun isEmpty() = values.isEmpty()

    fun put(name: String, value: Any?) {
        val supported = when (value) {
            is Int, is Long -> integer(name, (value as Number).toLong())
            is Boolean -> value.takeIf { name in booleans }
            is Double -> value.takeIf { name in numbers && it.isFinite() }
            is Float -> value.takeIf { name in numbers && it.isFinite() }
            is String -> value.takeIf { enums[name]?.contains(it) == true }
            else -> null
        }
        if (supported != null) values[name] = supported
    }

    private fun integer(name: String, value: Long): Long? {
        if (value == Long.MIN_VALUE || value == Int.MIN_VALUE.toLong()) return null
        return value.takeIf { (name in integers || name in numbers) && (it >= 0 || !name.endsWith("AgeMs")) }
    }

    // Only the fixed ASCII identifiers above and primitive numbers/booleans can reach the wire.
    class Prepared(fields: ProbeFields) {
        val json = fields.values.entries.joinToString(",", "{", "}") { (key, value) ->
            val literal = if (value is String) "\"$value\"" else value.toString()
            "\"$key\":$literal"
        }
    }
}

internal class ProbeSamples {
    private data class Snapshot(val elapsedMs: Long, val header: String, val fields: String)

    private var sequence = 0L
    private var latest: Snapshot? = null

    fun publish(elapsedMs: Long, fields: ProbeFields.Prepared) {
        if (fields.json == "{}" || elapsedMs < 0 || elapsedMs <= (latest?.elapsedMs ?: -1L)) return
        val header = """{"v":1,"seq":$sequence,"elapsedMs":$elapsedMs,"ageMs":"""
        val tail = ",\"fields\":${fields.json}}"
        if (header.length + MAX_AGE_MS.toString().length + tail.length > MAX_JSON_BYTES) return
        latest = Snapshot(elapsedMs, header, tail)
        sequence++
    }

    fun clear() {
        latest = null
    }

    fun response(args: Array<out String>?, now: Long): String? {
        val sample = latest ?: return null
        val age = now - sample.elapsedMs
        return if (args?.singleOrNull() == "bm-probe-v1" && age in 0..MAX_AGE_MS) {
            "BM_PROBE_V1 " + sample.header + age + sample.fields
        } else null
    }
}
