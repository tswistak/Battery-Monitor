package codes.swistak.batterymonitor.monitoring.probe

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PrintWriter
import java.io.StringWriter

class ProbeProtocolTest {
    private val request = arrayOf("bm-probe-v1")
    private val readings = ProbeFields().apply {
        put("currentNowUa", -32_300)
        put("chargeCounterUah", 0L)
        put("energyCounterNwh", Long.MAX_VALUE)
        put("isPowerSaveMode", false)
        put("currentSource", "battery_manager")
        put("thermalHeadroom", 0.125)
    }

    @Test
    fun exactWireLineAndFrozenSnapshot() {
        val samples = ProbeSamples()
        samples.publish(10, ProbeFields.Prepared(readings))
        readings.put("currentNowUa", 42)
        val expected = """BM_PROBE_V1 {"v":1,"seq":0,"elapsedMs":10,"ageMs":50,"fields":""" +
            """{"currentNowUa":-32300,"chargeCounterUah":0,"energyCounterNwh":9223372036854775807,""" +
            """"isPowerSaveMode":false,"currentSource":"battery_manager","thermalHeadroom":0.125}}"""
        assertEquals(expected, samples.response(request, 60))
        assertTrue(expected.substringAfter(' ').toByteArray().size <= 8192)
    }

    @Test
    fun onlyKnownEnumValuesAreAdmitted() {
        val sources =
            listOf("battery_manager", "broadcast", "sysfs", "shizuku", "root", "shell", "oem", "derived", "unknown")
        val enums = mapOf(
            "currentSource" to sources,
            "counterSource" to sources,
            "oemSource" to sources,
            "targetSource" to listOf("device", "custom", "default"),
            "limitState" to listOf("fixed", "none", "unavailable", "pending"),
        )
        for ((key, choices) in enums) {
            for (value in choices) {
                val fields = ProbeFields().apply { put(key, value) }
                assertEquals("""{"$key":"$value"}""", ProbeFields.Prepared(fields).json)
            }
        }
    }

    @Test
    fun noIdentifiersFreeTextStructuredDataOrWrongTypes() {
        val fields = ProbeFields().apply {
            put("serial", 123L)
            put("androidId", true)
            put("settings", 50)
            put("currentSource", "/sys/class/power_supply/battery/current_now")
            put("counterSource", "device")
            put("oemSource", "unknown\"\n")
            put("targetSource", "sysfs")
            put("limitState", "default")
            put("status", "1")
            put("health", 2.0)
            put("isCharging", 1)
            put("counterReliable", "false")
            put("selectedCurrentUa", Int.MIN_VALUE)
            put("energyCounterNwh", Long.MIN_VALUE)
            put("levelPct", listOf(1))
            put("plugged", mapOf("type" to 0))
            put("broadcastAgeMs", -1)
            put("counterAgeMs", null)
            put("thermalHeadroom", Float.NaN)
            put("currentScale", Double.POSITIVE_INFINITY)
            put("counterScale", Float.NEGATIVE_INFINITY)
        }
        val samples = ProbeSamples()
        samples.publish(0, ProbeFields.Prepared(fields))
        assertNull(samples.response(request, 0))
        fields.put("levelPct", 55)
        fields.put("levelPct", 0)
        assertEquals("""{"levelPct":0}""", ProbeFields.Prepared(fields).json)
    }

    @Test
    fun onlyNewAcquisitionsAdvanceSequenceAndRenewFreshness() {
        val samples = ProbeSamples()
        val prepared = ProbeFields.Prepared(readings)
        assertNull(samples.response(request, 0))
        samples.publish(5000, prepared)
        samples.publish(5000, prepared)
        samples.publish(4999, prepared)
        samples.publish(6000, ProbeFields.Prepared(ProbeFields()))
        assertNull(samples.response(request, 4999))
        assertTrue(samples.response(request, 5000)!!.contains(""""seq":0,"elapsedMs":5000,"ageMs":0"""))
        assertTrue(samples.response(request, 20000)!!.contains(""""seq":0,"elapsedMs":5000,"ageMs":15000"""))
        assertNull(samples.response(request, 20001))
        samples.publish(20002, prepared)
        assertTrue(samples.response(request, 20003)!!.contains(""""seq":1,"elapsedMs":20002,"ageMs":1"""))
    }

    @Test
    fun ordinaryIncorrectOrAdditionalArgumentsLeaveWriterUntouched() {
        val sampler = ProbeSampler { 1L }
        sampler.startSampling(CoroutineScope(Dispatchers.Unconfined)) { ProbeFields.Prepared(readings) }
        val output = StringWriter()
        val writer = PrintWriter(output)
        for (args in listOf(
            null,
            emptyArray(),
            arrayOf(""),
            arrayOf("BM-PROBE-V1"),
            request + "",
            arrayOf("x", request[0]),
        )) {
            assertFalse(sampler.dump(writer, args))
        }
        assertEquals("", output.toString())
        assertTrue(sampler.dump(writer, request))
        assertEquals(1, output.toString().lines().count { it.isNotBlank() })
        assertTrue(output.toString().endsWith("}}\n"))
        sampler.stop()
    }

    @Test
    fun failedReadCannotPublishOrConsumeASequenceNumber() {
        val sampler = ProbeSampler { 1L }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val output = StringWriter()
        val writer = PrintWriter(output)
        sampler.startSampling(scope) { null }
        assertFalse(sampler.dump(writer, request))
        sampler.stop()
        sampler.startSampling(scope) { throw IllegalStateException("Read unavailable") }
        assertFalse(sampler.dump(writer, request))
        sampler.stop()
        sampler.startSampling(scope) { ProbeFields.Prepared(readings) }
        assertTrue(sampler.dump(writer, request))
        assertTrue(output.toString().startsWith("""BM_PROBE_V1 {"v":1,"seq":0,"""))
        sampler.stop()
    }

    @Test
    fun boundInstanceStopsImmediatelyAndIgnoresLateResultsAcrossRestart() {
        val sampler = ProbeSampler { 200L }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val output = StringWriter()
        val writer = PrintWriter(output)
        val late = CompletableDeferred<ProbeFields.Prepared>()
        sampler.startSampling(scope) { late.await() }
        sampler.stop()
        late.complete(ProbeFields.Prepared(readings))
        assertFalse(sampler.dump(writer, request))
        sampler.startSampling(scope) { ProbeFields.Prepared(readings) }
        sampler.startSampling(scope) { throw AssertionError("Repeated start created another sampler") }
        assertTrue(sampler.dump(writer, request))
        sampler.stop()
        sampler.stop()
        assertFalse(sampler.dump(writer, request))
        sampler.startSampling(scope) { ProbeFields.Prepared(readings) }
        assertTrue(sampler.dump(writer, request))
        assertTrue(output.toString().contains(""""seq":1,"elapsedMs":200"""))
        sampler.stop()
    }
}
