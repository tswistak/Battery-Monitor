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

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import codes.swistak.batterymonitor.common.CommandExecutor
import codes.swistak.batterymonitor.monitoring.power.FINE_POWER_MONITOR_PERMISSION
import codes.swistak.batterymonitor.settings.PrivilegedAccessSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PrivilegedAccessGrantsTest {
    @Test
    fun `fine Power Monitor grant alone does not enable privileged battery collection`() {
        val app = RuntimeEnvironment.getApplication()
        val permissions = shadowOf(app)
        val previous = PrivilegedAccess.settings
        PrivilegedAccess.initialize(app)
        try {
            permissions.denyPermissions(Manifest.permission.BATTERY_STATS, Manifest.permission.DUMP)
            permissions.grantPermissions(FINE_POWER_MONITOR_PERMISSION)
            assertEquals(
                PackageManager.PERMISSION_GRANTED,
                app.checkSelfPermission(FINE_POWER_MONITOR_PERMISSION),
            )
            PrivilegedAccess.setEnabled(PrivilegedAccessSettings(adb = true))
            assertFalse(PrivilegedAccess.isEnabled())
            assertFalse(PrivilegedAccess.isMonitoringEnabled())
        } finally {
            PrivilegedAccess.setEnabled(previous)
        }
    }

    @Test
    fun `changing grants invalidates cached readings without authorizing a root command`() {
        val app = RuntimeEnvironment.getApplication()
        val permissions = shadowOf(app)
        val previous = PrivilegedAccess.settings
        PrivilegedAccess.initialize(app)
        try {
            permissions.denyPermissions(Manifest.permission.DUMP)
            permissions.grantPermissions(Manifest.permission.BATTERY_STATS)
            PrivilegedAccess.setEnabled(PrivilegedAccessSettings(adb = true))
            assertTrue(PrivilegedAccess.isEnabled())
            assertFalse(PrivilegedAccess.isMonitoringEnabled())
            val metadataOnly = PrivilegedAccess.accessRevision

            permissions.grantPermissions(Manifest.permission.DUMP)
            val withDump = PrivilegedAccess.accessRevision
            assertNotEquals(metadataOnly, withDump)
            assertTrue(PrivilegedAccess.isMonitoringEnabled())
            assertFalse(PrivilegedAccess.isShellEnabled())
            assertNull(
                PrivilegedAccess.readRootBatterySnapshot(object : CommandExecutor {
                    override fun run(command: String): String = error("Unexpected root probe: $command")
                }),
            )

            permissions.denyPermissions(Manifest.permission.DUMP)
            assertNotEquals(withDump, PrivilegedAccess.accessRevision)
            assertFalse(PrivilegedAccess.isMonitoringEnabled())
            PrivilegedAccess.setEnabled(PrivilegedAccessSettings())
            assertFalse(PrivilegedAccess.isEnabled())
        } finally {
            PrivilegedAccess.setEnabled(previous)
        }
    }
}
