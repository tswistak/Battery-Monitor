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
package codes.swistak.batterymonitor.privileged

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import androidx.annotation.Keep
import codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot
import codes.swistak.batterymonitor.common.PrivilegedShellExecutor
import kotlin.system.exitProcess

@Keep
class PrivilegedCommandUserService : Binder {
    companion object {
        private const val DESCRIPTOR =
            "codes.swistak.batterymonitor.privileged.PrivilegedCommandUserService"
        private const val TRANSACTION_RUN_COMMAND = FIRST_CALL_TRANSACTION
        private const val TRANSACTION_GET_BATTERY_SNAPSHOT = FIRST_CALL_TRANSACTION + 1

        private const val TRANSACTION_DESTROY = 16777115

        @Throws(RemoteException::class)
        fun requestCommand(binder: IBinder, command: String): String? {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()

            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(command)
                binder.transact(TRANSACTION_RUN_COMMAND, data, reply, 0)
                reply.readException()
                return reply.readString()
            } finally {
                reply.recycle()
                data.recycle()
            }
        }

        @Throws(RemoteException::class)
        fun requestBatterySnapshot(binder: IBinder, accessRevision: Long): Bundle? {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeLong(accessRevision)
                if (!binder.transact(TRANSACTION_GET_BATTERY_SNAPSHOT, data, reply, 0)) return null
                reply.readException()
                return reply.readBundle(AdvancedBatterySnapshot::class.java.classLoader)
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }

    private val context: Context?
    private val monitoringBackend = PrivilegedMonitoringBackend(requireRoot = false)

    // Shizuku instantiates this fallback constructor reflectively before API v13.
    @Keep
    @Suppress("unused")
    constructor() {
        context = null
    }

    // Shizuku API v13+ selects this constructor reflectively to supply the package context.
    @Keep
    @Suppress("unused")
    constructor(context: Context?) {
        // Shizuku supplies a package context without an Application instance.
        this.context = context
    }

    private fun runCommand(command: String): String? = PrivilegedShellExecutor().run(command)

    private fun destroy() {
        exitProcess(0)
    }

    @Throws(RemoteException::class)
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val response = reply ?: return false
        if (code == INTERFACE_TRANSACTION) {
            response.writeString(DESCRIPTOR)
            return true
        }
        if (code !in setOf(
                TRANSACTION_RUN_COMMAND,
                TRANSACTION_GET_BATTERY_SNAPSHOT,
                TRANSACTION_DESTROY,
            )
        ) {
            return super.onTransact(code, data, reply, flags)
        }

        data.enforceInterface(DESCRIPTOR)
        if (code == TRANSACTION_DESTROY) {
            destroy()
            return true
        }

        response.writeNoException()
        if (code == TRANSACTION_GET_BATTERY_SNAPSHOT) {
            val accessRevision =
                if (data.dataAvail() >= java.lang.Long.BYTES) data.readLong() else 0L
            val snapshot = runCatching {
                monitoringBackend.read(
                    PrivilegedShellExecutor(),
                    accessRevision,
                    { true },
                    context,
                    getCallingPid(),
                    readBatteryManager = if (context == null) {
                        { collectBatteryManagerWithoutContext(it, forMonitoring = true) }
                    } else null,
                )?.apply {
                    accessMethod = AdvancedBatterySnapshot.ACCESS_SHIZUKU
                    remoteUid = Process.myUid()
                }?.toBundle()
            }.getOrNull()
            response.writeBundle(snapshot)
        } else response.writeString(runCommand(data.readString().orEmpty()))
        return true
    }
}
