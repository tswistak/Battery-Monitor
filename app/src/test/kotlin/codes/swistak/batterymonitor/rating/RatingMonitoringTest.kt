/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import codes.swistak.batterymonitor.settings.SettingsContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class RatingMonitoringTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private var checkpoints = 0
    private val persistence = Executor {
        checkpoints++
        it.run()
    }

    private fun playSession(): RatingMonitoring {
        shadowOf(context.packageManager).setInstallSourceInfo(context.packageName, "installer", "com.android.vending")
        return checkNotNull(RatingMonitoring.create(context, persistence))
    }

    @Test
    fun `only active sessions count even with history disabled and repeated service commands`() {
        context.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(SettingsContract.KEY_ENABLE_LOGGING, false).apply()
        val monitor = playSession()
        monitor.heartbeat(HOUR)
        monitor.stop(HOUR)
        assertEquals(0, checkpoints)
        monitor.start(HOUR)
        monitor.start(HOUR + 100)
        repeat(100) { monitor.heartbeat(HOUR + 100 + it) }
        assertEquals(0, checkpoints)
        monitor.heartbeat(2 * HOUR)
        assertEquals(HOUR, monitoredMillis(context))
        monitor.stop(2 * HOUR + 200)
        monitor.stop(4 * HOUR)
        monitor.heartbeat(5 * HOUR)
        monitor.start(7 * HOUR)
        monitor.stop(7 * HOUR + 500)
        assertEquals(3, checkpoints)
        assertEquals(HOUR + 700, monitoredMillis(context))
    }

    @Test
    fun `abrupt loss discards the unverified tail and never credits downtime or a reboot`() {
        playSession().apply {
            start(0)
            heartbeat(HOUR)
            heartbeat(2 * HOUR - 1)
        }
        playSession().apply {
            start(10 * HOUR)
            stop(10 * HOUR + 100)
        }
        playSession().apply {
            start(500)
            heartbeat(200)
            stop(250)
        }
        assertEquals(HOUR + 100, monitoredMillis(context))
    }

    @Test
    fun `non Play installs never start tracking and reading absent state creates no files`() {
        val before = context.noBackupFilesDir.list()?.toSet()
        shadowOf(context.packageManager).setInstallSourceInfo(context.packageName, "installer", "org.fdroid.fdroid")
        assertNull(RatingMonitoring.create(context, persistence))
        assertEquals(0L, monitoredMillis(context))
        assertEquals(before, context.noBackupFilesDir.list()?.toSet())
        assertEquals(0, checkpoints)
    }

    @Test
    fun `no additional checkpoints are needed after meeting the threshold`() {
        val target = RatingThresholds.production.monitoringMillis
        val monitor = playSession()
        monitor.start(0)
        monitor.heartbeat(target + HOUR)
        monitor.heartbeat(target + 2 * HOUR)
        monitor.stop(target + 3 * HOUR)
        assertEquals(target, monitoredMillis(context))
        assertEquals(1, checkpoints)
    }

    @Test
    fun `storage and scheduling failures do not escape into monitoring`() {
        playSession()
        val unavailable = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = throw SecurityException()
        }
        checkNotNull(RatingMonitoring.create(unavailable, persistence)).apply {
            start(0)
            heartbeat(HOUR)
            stop(HOUR + 1)
        }
        checkNotNull(RatingMonitoring.create(context) { throw RejectedExecutionException() }).apply {
            start(0)
            stop(HOUR)
        }
        assertEquals(0L, monitoredMillis(unavailable))
        assertEquals(0L, monitoredMillis(context))
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
