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
package codes.swistak.batterymonitor.advancedstats.oem.providers

import android.app.Application
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import codes.swistak.batterymonitor.advancedstats.oem.OemAvailability
import codes.swistak.batterymonitor.advancedstats.oem.OemScope
import codes.swistak.batterymonitor.advancedstats.oem.OemUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OtherLenovoSourceTest {
    @Test
    fun refusesOtherDescriptorsAndDoesNotCallGettersOnOtherVersionsOrHashes() {
        val wrongDescriptor = FakeLenovoBinder("other.iface")
        val wrongVersion = FakeLenovoBinder(version = 4)
        val wrongHash = FakeLenovoBinder(hash = "unknown")
        assertTrue(
            listOf(wrongDescriptor, wrongVersion, wrongHash).all {
                readLenovoService(it).last().availability == OemAvailability.UNSUPPORTED
            },
        )
        assertTrue(wrongDescriptor.transactions.isEmpty())
        assertEquals(listOf(IBinder.LAST_CALL_TRANSACTION), wrongVersion.transactions.map { it.first })
        assertEquals(2, wrongHash.transactions.size)
    }

    @Test
    fun fixedGettersHaveTypedRepliesAndIndependentPackAndPortIndexes() {
        val service = FakeLenovoBinder()
        val raw = readLenovoService(service)
        assertTrue(service.transactions.containsAll(listOf(36 to 1, 36 to 2, 20 to 1, 20 to 2)))
        assertFalse(
            service.transactions.any {
                it.first in setOf(
                    4, 5, 6, 7, 8, 9, 12, 14, 16, 25, 30, 40, 42, 45, 46, 47,
                )
            },
        )
        assertEquals(
            OemAvailability.INACCESSIBLE,
            raw.single { it.path.endsWith("getBatteryChargeFullDesign") }.availability,
        )
        assertEquals(
            OemAvailability.UNSUPPORTED,
            raw.single { it.path.endsWith("getBatteryTimeToEmptyNow") }.availability,
        )
        val values = OtherLenovoSource.interpret(raw)
        assertFalse(values.any { it.metric == "getBatterySOH" })
        assertEquals("-125000", values.single { it.metric == "current_now" }.value)
        assertEquals("25.3", values.single { it.metric == "temperature" }.value)
        assertEquals(
            "Pack #2",
            values.single { it.metric == "pack_manufacturer" && it.channel == "2" }.value,
        )
        assertEquals(
            listOf("1", "2"),
            values.filter { it.metric == "pack_voltage" }.map { it.channel },
        )
        assertTrue(
            values.filter { it.metric == "pack_voltage" }
                .all { it.unit == OemUnit.UNKNOWN && it.scope == OemScope.PACK },
        )
        assertEquals("0", values.single { it.metric == "input_voltage" && it.channel == "2" }.value)
        assertEquals("1800", values.single { it.metric == "time_to_full" }.value)
    }
}

private class FakeLenovoBinder(
    descriptor: String = "vendor.lenovo.hardware.battery.IBattery",
    private val version: Int = 5,
    private val hash: String = "7ecc7f65d867ea475e72a3598c065dd7e5c303dc",
) : Binder() {
    private val expectedDescriptor = descriptor
    val transactions = mutableListOf<Pair<Int, Int?>>()

    init {
        attachInterface(null, descriptor)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (reply == null) return false
        data.enforceInterface(expectedDescriptor)
        val index = if (code in 31..39 || code in 20..21) data.readInt() else null
        transactions.add(code to index)
        if (code == 23) return false
        if (code == 51) {
            reply.writeException(SecurityException("Denied by synthetic vendor service"))
            return true
        }
        reply.writeNoException()
        when (code) {
            LAST_CALL_TRANSACTION -> reply.writeInt(version)
            LAST_CALL_TRANSACTION - 1 -> reply.writeString(hash)
            18, 33 -> reply.writeInt(100)
            22 -> reply.writeLong(1800)
            26 -> reply.writeInt(253)
            29 -> reply.writeInt(-125000)
            20 -> reply.writeInt(if (index == 1) 5000000 else 0)
            31, 32 -> reply.writeString("2026-01-01")
            39 -> reply.writeString("Pack #$index")
            else -> reply.writeInt(index ?: 1)
        }
        return true
    }
}
