/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.widgets

import codes.swistak.batterymonitor.monitoring.AndroidChargingProfile
import codes.swistak.batterymonitor.monitoring.BatteryInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class WidgetSnapshotTest {
    private val reading =
        WidgetSnapshot(72, 2, 316, 4080, -420_000, 3_020_000, 580, 80, false, 1_000_000)

    @Test
    fun `a version two observation remains readable without a charging profile`() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(2)
            output.writeInt(80)
            output.writeInt(BatteryInfo.STATUS_NOT_CHARGING)
            output.writeInt(220)
            repeat(4) { output.writeBoolean(false) }
            output.writeBoolean(true)
            output.writeInt(80)
            output.writeBoolean(true)
            output.writeLong(1_000_000)
            output.writeBoolean(true)
            output.writeInt(BatteryInfo.PLUGGED_USB)
            output.writeInt(BatteryInfo.HEALTH_GOOD)
            output.writeBoolean(true)
        }
        val old = requireNotNull(WidgetSnapshotCodec.decode(bytes.toByteArray()))
        assertTrue(old.deviceLimitReached)
        assertEquals(AndroidChargingProfile.UNKNOWN, old.chargingProfile)
        assertNull(old.chargingRestriction)
        val invalid = old.copy(chargingProfile = AndroidChargingProfile.TOO_COLD)
        assertNull(WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(invalid)))
    }

    @Test
    fun `a version one prediction cannot establish a device limit`() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(1)
            output.writeInt(80)
            output.writeInt(BatteryInfo.STATUS_CHARGING)
            output.writeInt(316)
            repeat(4) { output.writeBoolean(false) } // No voltage, current, remaining charge or ETA.
            output.writeBoolean(true)
            output.writeInt(80)
            output.writeBoolean(true)
            output.writeLong(1_000_000)
            output.writeBoolean(true)
        }
        val old = requireNotNull(WidgetSnapshotCodec.decode(bytes.toByteArray()))
        assertTrue(old.targetReached)
        assertFalse(old.deviceLimitReached)
        val policy = WidgetUpdatePolicy()
        assertTrue(policy.shouldPublish(old, 0))
        assertTrue(policy.shouldPublish(old.copy(status = BatteryInfo.STATUS_NOT_CHARGING), 1))
    }

    @Test
    fun `Cached snapshot preserves raw current nullable readings and stopped state`() {
        for (snapshot in listOf(
            reading,
            reading.copy(
                currentMicroAmps = null,
                voltageMillivolts = null,
                remainingChargeMicroampHours = null,
                predictionMinutes = null,
                predictionTarget = null,
                monitoringEnabled = false,
            ),
        )) {
            assertEquals(snapshot, WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(snapshot)))
        }
    }

    @Test
    fun `Partial unsupported oversized or invalid snapshot is ignored`() {
        val bytes = WidgetSnapshotCodec.encode(reading)
        assertNull(WidgetSnapshotCodec.decode(bytes.copyOf(bytes.size - 1)))
        assertNull(WidgetSnapshotCodec.decode(bytes + byteArrayOf(0)))
        assertNull(WidgetSnapshotCodec.decode(ByteArray(1024)))
        assertNull(WidgetSnapshotCodec.decode(bytes.copyOf().apply { this[3] = 9 }))
        assertNull(WidgetSnapshotCodec.decode(WidgetSnapshotCodec.encode(reading.copy(levelPercent = 101))))
    }

    @Test
    fun `Snapshot age handles clock changes and the stale boundary`() {
        assertFalse(reading.isStale(reading.observedAtMillis + 900_000))
        assertTrue(reading.isStale(reading.observedAtMillis + 900_001))
        assertTrue(reading.isStale(reading.observedAtMillis - 1))
    }

    @Test
    fun `Measurement ticks are limited while important changes publish immediately`() {
        val policy = WidgetUpdatePolicy()
        assertTrue(policy.shouldPublish(reading, 1_000))
        assertFalse(policy.shouldPublish(reading.copy(currentMicroAmps = -900_000), 2_000))
        assertFalse(policy.shouldPublish(reading, 60_999))
        assertTrue(policy.shouldPublish(reading, 61_000))
        assertTrue(policy.shouldPublish(reading.copy(levelPercent = 71), 61_001))
        assertTrue(
            policy.shouldPublish(
                reading.copy(levelPercent = 71, monitoringEnabled = false),
                61_002,
            ),
        )
        assertTrue(policy.shouldPublish(reading, 61_003, force = true))
    }
}
