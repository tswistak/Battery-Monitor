/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import codes.swistak.batterymonitor.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class GooglePlayTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun `only the exact installing package counts even when Play initiated the install`() {
        val running = object : ContextWrapper(context) {
            override fun getPackageName() = "test.build.debug"
        }
        val packages = shadowOf(context.packageManager)
        packages.setInstallSourceInfo(running.packageName, "other.initiator", PLAY)
        assertTrue(isGooglePlayInstall(running))

        for (installer in listOf("org.fdroid.fdroid", "alternative.store", "com.android.shell", "$PLAY.beta", null)) {
            packages.setInstallSourceInfo(running.packageName, PLAY, installer)
            assertFalse(isGooglePlayInstall(running))
        }
    }

    @Test
    @Config(sdk = [26, 28])
    fun `legacy Android uses the installer of the running package`() {
        assertFalse(isGooglePlayInstall(context))
        context.packageManager.setInstallerPackageName(context.packageName, PLAY)
        assertTrue(isGooglePlayInstall(context))
        context.packageManager.setInstallerPackageName(context.packageName, "org.fdroid.fdroid")
        assertFalse(isGooglePlayInstall(context))
    }

    @Test
    fun `missing packages and denied package manager access fail closed`() {
        val missing = object : ContextWrapper(context) {
            override fun getPackageName() = "missing.package"
        }
        val denied = object : ContextWrapper(context) {
            override fun getPackageManager(): PackageManager = throw SecurityException()
        }
        assertFalse(isGooglePlayInstall(missing))
        assertFalse(isGooglePlayInstall(denied))
    }

    @Test
    fun `even debug builds target the public listing and stop after Play opens`() {
        val launcher = RecordingContext()
        assertTrue(openPlayListing(launcher))
        assertEquals(PLAY, launcher.attempts.single().`package`)
        launcher.assertListingUrls()
    }

    @Test
    fun `an unavailable or blocked Play Store falls back to the same unscoped HTTPS link`() {
        for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
            val launcher = RecordingContext(failure)
            assertTrue(openPlayListing(launcher))
            assertEquals(listOf(PLAY, null), launcher.attempts.map { it.`package` })
            launcher.assertListingUrls()
        }
    }

    @Test
    fun `failure of both attempts is reported to the calling screen`() {
        val launcher = RecordingContext(SecurityException(), ActivityNotFoundException())
        assertFalse(openPlayListing(launcher))
        assertEquals(listOf(PLAY, null), launcher.attempts.map { it.`package` })
    }

    private class RecordingContext(private vararg val failures: RuntimeException) :
        ContextWrapper(RuntimeEnvironment.getApplication()) {
        val attempts = mutableListOf<Intent>()

        override fun getPackageName(): String = "${BuildConfig.PLAY_APPLICATION_ID}.debug"

        override fun startActivity(intent: Intent) {
            attempts += intent
            failures.getOrNull(attempts.lastIndex)?.let { throw it }
        }

        fun assertListingUrls() {
            for (intent in attempts) {
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(
                    "https://play.google.com/store/apps/details?id=codes.swistak.batterymonitor",
                    intent.dataString,
                )
            }
        }
    }

    private companion object {
        const val PLAY = "com.android.vending"
    }
}
