/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.devicebackup

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorChannel
import codes.swistak.batterymonitor.monitoring.power.PowerMonitorObservation
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter

internal object PowerMonitorBackup {
    const val MAX_PAYLOAD_CHARS = 192 * 1024
    private const val MAX_COUNT = 512
    private const val MAX_NAME_LENGTH = 1024
    private const val MAX_ID_LENGTH = 128

    private const val TYPE = "type"
    private const val NAME = "name"
    private const val DISCRIMINATOR = "discriminator"
    private const val SEGMENT = "segment"
    private const val ENERGY = "energyMicroJoules"
    private const val ELAPSED = "sourceElapsedMillis"
    private const val TIME = "sourceTimeMillis"
    private const val INTERVAL_TIME = "intervalMillis"
    private const val INTERVAL_ENERGY = "intervalMicroJoules"
    private val fields = setOf(
        TYPE, NAME, DISCRIMINATOR, SEGMENT, ENERGY, ELAPSED, TIME, INTERVAL_TIME, INTERVAL_ENERGY,
    )

    fun encode(readings: List<PowerMonitorObservation>): String {
        val output = StringWriter()
        JsonWriter(output).use { write(it, readings) }
        return output.toString().also {
            require(it.length <= MAX_PAYLOAD_CHARS) { "Component readings are too large" }
        }
    }

    fun decode(payload: String): List<PowerMonitorObservation> {
        require(payload.length <= MAX_PAYLOAD_CHARS) { "Component readings are too large" }
        return try {
            JsonReader(BoundedJsonTokens(StringReader(payload))).use {
                val readings = read(it)
                require(it.peek() == JsonToken.END_DOCUMENT) { "Unexpected content after component readings" }
                readings
            }
        } catch (failure: IOException) {
            throw IllegalArgumentException("Invalid component readings", failure)
        } catch (failure: IllegalStateException) {
            throw IllegalArgumentException("Invalid component readings", failure)
        }
    }

    fun write(writer: JsonWriter, readings: List<PowerMonitorObservation>) {
        require(readings.size <= MAX_COUNT) { "Too many component readings" }
        val channels = mutableSetOf<PowerMonitorChannel>()
        writer.beginArray()
        for (reading in readings) {
            reading.validate()
            val channel = reading.channel
            require(channels.add(channel)) { "Duplicate component reading" }
            writer.beginObject()
            writer.name(TYPE).value(channel.type.toLong())
            writer.name(NAME).value(channel.name)
            channel.discriminator?.let { writer.name(DISCRIMINATOR).value(it) }
            writer.name(SEGMENT).value(reading.segment)
            writer.name(ENERGY).value(reading.energyMicroJoules)
            writer.name(ELAPSED).value(reading.sourceElapsedMillis)
            writer.name(TIME).value(reading.sourceTimeMillis)
            reading.intervalMillis?.let { writer.name(INTERVAL_TIME).value(it) }
            reading.intervalMicroJoules?.let { writer.name(INTERVAL_ENERGY).value(it) }
            writer.endObject()
        }
        writer.endArray()
    }

    fun read(reader: JsonReader, copyTo: JsonWriter? = null): List<PowerMonitorObservation> {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) {
            reader.skipValue()
            throw IllegalArgumentException("Invalid component readings")
        }
        val readings = mutableListOf<PowerMonitorObservation>()
        val channels = mutableSetOf<PowerMonitorChannel>()
        var invalid: IllegalArgumentException? = null
        reader.beginArray()
        copyTo?.beginArray()
        while (reader.hasNext()) {
            if (invalid != null) {
                reader.skipValue()
                continue
            }
            if (readings.size == MAX_COUNT || reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                invalid = IllegalArgumentException("Invalid component reading")
                continue
            }
            try {
                val reading = restore(readReading(reader, copyTo))
                require(channels.add(reading.channel)) { "Duplicate component reading" }
                readings.add(reading)
            } catch (failure: IllegalArgumentException) {
                if (copyTo != null) throw failure
                invalid = failure
            }
        }
        reader.endArray()
        copyTo?.endArray()
        invalid?.let { throw it }
        return readings
    }

    private fun readReading(reader: JsonReader, copyTo: JsonWriter?): Map<String, Any?> {
        val values = mutableMapOf<String, Any?>()
        var duplicate = false
        fun field(name: String) {
            val value = if (copyTo != null) {
                copyTo.name(name)
                reader.copyAppendValue(copyTo)
            } else if (name in fields) {
                when (reader.peek()) {
                    JsonToken.NUMBER -> reader.nextString().toLongOrNull() ?: Unit

                    JsonToken.STRING -> reader.nextString()

                    JsonToken.NULL -> {
                        reader.nextNull()
                        null
                    }

                    else -> reader.skipValue()
                }
            } else {
                reader.skipValue()
            }
            if (name in fields) {
                duplicate = duplicate || values.containsKey(name)
                values[name] = value
            }
        }
        if (copyTo != null) {
            copyTo.beginObject()
            reader.appendObjectFields(::field)
            copyTo.endObject()
        } else {
            reader.beginObject()
            while (reader.hasNext()) field(reader.nextName())
            reader.endObject()
        }
        require(!duplicate) { "Duplicate component reading field" }
        return values
    }

    private fun restore(values: Map<String, Any?>): PowerMonitorObservation {
        fun integer(key: String): Long? = when (val value = values[key]) {
            null -> null
            is Long -> value
            is Int -> value.toLong()
            else -> throw IllegalArgumentException("Invalid component reading field '$key'")
        }

        fun string(key: String): String? = values[key]?.let {
            require(it is String) { "Invalid component reading field '$key'" }
            it
        }

        val type = requireNotNull(integer(TYPE)) { "Missing component type" }
        require(
            type == PowerMonitorChannel.TYPE_MEASUREMENT.toLong() || type == PowerMonitorChannel.TYPE_CONSUMER.toLong(),
        ) {
            "Invalid component type"
        }
        return PowerMonitorObservation(
            channel = PowerMonitorChannel(
                type.toInt(),
                requireNotNull(string(NAME)),
                string(DISCRIMINATOR),
            ),
            segment = requireNotNull(string(SEGMENT)),
            energyMicroJoules = requireNotNull(integer(ENERGY)),
            sourceElapsedMillis = requireNotNull(integer(ELAPSED)),
            sourceTimeMillis = requireNotNull(integer(TIME)),
            intervalMillis = integer(INTERVAL_TIME),
            intervalMicroJoules = integer(INTERVAL_ENERGY),
        ).also { it.validate() }
    }

    private fun PowerMonitorObservation.validate() {
        require(
            channel.type == PowerMonitorChannel.TYPE_MEASUREMENT || channel.type == PowerMonitorChannel.TYPE_CONSUMER,
        ) {
            "Invalid component type"
        }
        require(channel.name.length in 1..MAX_NAME_LENGTH && segment.length in 1..MAX_ID_LENGTH)
        require(channel.discriminator == null || channel.discriminator.length in 1..MAX_ID_LENGTH)
        require(energyMicroJoules >= 0 && sourceElapsedMillis >= 0)
        require((intervalMillis == null) == (intervalMicroJoules == null))
        require(intervalMillis == null || intervalMillis in 1..sourceElapsedMillis)
        require(intervalMicroJoules == null || intervalMicroJoules in 0..energyMicroJoules)
    }

    fun writeStaged(output: DataOutputStream, readings: List<PowerMonitorObservation>) = with(output) {
        writeShort(readings.size)
        for ((
            channel, segment, energyMicroJoules, sourceElapsedMillis,
            sourceTimeMillis, intervalMillis, intervalMicroJoules,
        ) in readings) {
            writeInt(channel.type)
            writeUTF(channel.name)
            writeUTF(channel.discriminator.orEmpty())
            writeUTF(segment)
            writeLong(energyMicroJoules)
            writeLong(sourceElapsedMillis)
            writeLong(sourceTimeMillis)
            writeBoolean(intervalMillis != null)
            intervalMillis?.let {
                writeLong(it)
                writeLong(requireNotNull(intervalMicroJoules))
            }
        }
    }

    fun readStaged(input: DataInputStream): List<PowerMonitorObservation> = with(input) {
        val count = readUnsignedShort()
        check(count <= MAX_COUNT) { "Invalid prepared component readings" }
        List(count) {
            val channel = PowerMonitorChannel(readInt(), readUTF(), readUTF().ifEmpty { null })
            val segment = readUTF()
            val energy = readLong()
            val elapsed = readLong()
            val time = readLong()
            val hasInterval = readBoolean()
            PowerMonitorObservation(
                channel,
                segment,
                energy,
                elapsed,
                time,
                if (hasInterval) readLong() else null,
                if (hasInterval) readLong() else null,
            )
        }
    }
}
