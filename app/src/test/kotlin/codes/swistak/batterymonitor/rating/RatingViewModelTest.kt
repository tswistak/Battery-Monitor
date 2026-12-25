/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import codes.swistak.batterymonitor.settings.SettingsContract
import codes.swistak.batterymonitor.settings.backup.SettingsBackup
import codes.swistak.batterymonitor.ui.navigation.SectionOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import java.time.Duration
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class RatingViewModelTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val store = RatingStore(app)
    private val day = Duration.ofDays(1).toMillis()
    private val start = System.currentTimeMillis() - 90 * day
    private val main = shadowOf(Looper.getMainLooper())

    private fun controller() = RatingViewModel(app, Dispatchers.Unconfined)

    private fun installPlay() {
        shadowOf(app.packageManager).setInstallSourceInfo(app.packageName, null, "com.android.vending")
    }

    private fun experienced(): RatingViewModel {
        installPlay()
        val monitor = checkNotNull(RatingMonitoring.create(app) { it.run() })
        monitor.start(0)
        monitor.stop(7 * day)
        assertEquals(RatingState(), store.read())
        return controller().apply {
            repeat(5) { foreground(start + it * day) }
        }
    }

    private fun RatingViewModel.visit(section: SectionOwner, ready: Boolean = true) {
        userNavigation(SectionOwner.CURRENT, section, true)
        userNavigation(section, SectionOwner.CURRENT, ready)
    }

    private fun RatingViewModel.schedule(ready: () -> Boolean = { true }) =
        CoroutineScope(Dispatchers.Main.immediate).launch {
            present(checkNotNull(request), start, ready)
        }

    private fun RatingViewModel.show(section: SectionOwner): RatingRequest {
        visit(section)
        schedule()
        main.idleFor(Duration.ofMillis(500))
        return checkNotNull(request).also { assertTrue(it.showing) }
    }

    @Test
    fun `only the visible sheet consumes an appearance after the full Home delay`() {
        val rating = experienced()
        assertTrue(rating.request == null)
        rating.visit(SectionOwner.HISTORY)
        val visit = checkNotNull(rating.request)
        rating.schedule()
        main.idleFor(Duration.ofMillis(499))
        assertFalse(visit.showing)
        main.idleFor(Duration.ofMillis(1))
        assertTrue(visit.showing)
        assertEquals(0, store.read().appearances)
        repeat(3) { rating.presented(visit) }
        assertEquals(1, store.read().appearances)
        repeat(2) { rating.close(visit) }
        assertFalse(store.read().suppressed)
        val restored = controller()
        restored.visit(SectionOwner.ALARMS)
        restored.schedule()
        main.idleFor(Duration.ofMillis(500))
        assertTrue(restored.request == null)
        assertTrue(restored.openListing { true })
    }

    @Test
    fun `leaving Home losing foreground or a competing dialog cancels without a retry on resume`() {
        val rating = experienced()
        for (cause in listOf("navigate", "pause", "dialog", "drawer", "intent")) {
            rating.visit(SectionOwner.HISTORY)
            val visit = checkNotNull(rating.request)
            val pending = rating.schedule { cause != "dialog" }
            main.idleFor(Duration.ofMillis(250))
            when (cause) {
                "navigate" -> rating.userNavigation(SectionOwner.CURRENT, SectionOwner.HELP, true)
                "pause" -> rating.onPause()
                "drawer" -> pending.cancel()
                "intent" -> rating.resetVisit()
            }
            main.idleFor(Duration.ofSeconds(1))
            rating.foreground()
            assertTrue(rating.request == null)
            assertFalse(visit.showing)
            rating.presented(visit)
            assertEquals(0, store.read().appearances)
        }
        assertTrue(rating.show(SectionOwner.ALARMS).showing)
    }

    @Test
    fun `an alarm posted during the delay takes priority without consuming an appearance`() {
        val rating = experienced()
        rating.visit(SectionOwner.ALARMS)
        rating.schedule()
        val notifications = app.getSystemService(NotificationManager::class.java)
        notifications.notify("alarm:low", 7, Notification())
        main.idleFor(Duration.ofMillis(500))
        assertTrue(rating.request == null)
        assertEquals(0, store.read().appearances)
        notifications.cancelAll()
        rating.foreground()
        assertTrue(rating.request == null)
        assertTrue(rating.show(SectionOwner.HISTORY).showing)
    }

    @Test
    fun `rotation preserves a visible second request and old callbacks cannot close it`() {
        val rating = experienced()
        val first = rating.show(SectionOwner.HISTORY)
        rating.presented(first, start + 5 * day)
        rating.close(first)
        val second = rating.show(SectionOwner.ALARMS)
        rating.presented(second)
        rating.onPause()
        rating.foreground()
        rating.close(first)
        rating.presented(second)
        assertEquals(2, store.read().appearances)
        assertEquals(second, rating.request)
        assertTrue(second.showing)
        assertFalse(rating.openListing { false })
        assertFalse(store.read().suppressed)
        rating.close(second)
        rating.visit(SectionOwner.HISTORY)
        assertTrue(rating.request == null)
        assertTrue(controller().request == null)
        assertTrue(rating.openListing { true })
    }

    @Test
    fun `a restored or external section cannot qualify without a fresh user visit`() {
        val rating = experienced()
        for (section in listOf(SectionOwner.HISTORY, SectionOwner.ALARMS)) {
            rating.userNavigation(section, SectionOwner.CURRENT, true)
            assertTrue(rating.request == null)
            rating.userNavigation(SectionOwner.CURRENT, section, true)
            rating.resetVisit()
            rating.userNavigation(section, SectionOwner.CURRENT, true)
            assertTrue(rating.request == null)
            rating.visit(section, ready = false)
            assertTrue(rating.request == null)
        }
        rating.visit(SectionOwner.HELP)
        assertTrue(rating.request == null)
        rating.visit(SectionOwner.SETTINGS)
        assertTrue(rating.request == null)
    }

    @Test
    fun `both explicit decisions survive passive callbacks and About stays repeatable`() {
        val rating = experienced()
        val visit = rating.show(SectionOwner.HISTORY)
        rating.presented(visit)
        assertFalse(rating.openListing { false })
        assertEquals(visit, rating.request)
        assertFalse(store.read().suppressed)
        rating.decline()
        repeat(2) { rating.close(visit) }
        val restarted = controller()
        assertTrue(store.read().suppressed)
        restarted.visit(SectionOwner.ALARMS)
        assertTrue(restarted.request == null)
        var launches = 0
        repeat(2) { assertTrue(restarted.openListing { ++launches > 0 }) }
        assertEquals(2, launches)
    }

    @Test
    fun `a successful sheet action suppresses all future requests`() {
        val rating = experienced()
        val visit = rating.show(SectionOwner.ALARMS)
        rating.presented(visit)
        assertTrue(rating.openListing { true })
        rating.close(visit)
        assertTrue(store.read().suppressed)
        rating.visit(SectionOwner.HISTORY)
        assertTrue(rating.request == null)
    }

    @Test
    fun `manual listing visit is immediate and suppresses future sheets even after an update`() {
        installPlay()
        val rating = controller()
        assertTrue(rating.openListing { true })
        assertTrue(store.read().suppressed)
        assertEquals(0, store.read().appearances)
        val afterUpdate = controller()
        afterUpdate.foreground()
        assertTrue(afterUpdate.fromPlay)
        assertTrue(store.read().suppressed)
        assertTrue(afterUpdate.openListing { true })
    }

    @Test
    fun `changing distribution stops UI tracking and both actions`() {
        installPlay()
        controller().foreground(start)
        val previous = store.read()
        shadowOf(app.packageManager).setInstallSourceInfo(app.packageName, null, "org.fdroid.fdroid")
        val alternate = controller()
        assertFalse(alternate.fromPlay)
        repeat(7) { alternate.foreground(start + (it + 1) * day) }
        alternate.visit(SectionOwner.HISTORY)
        assertTrue(alternate.request == null)
        assertFalse(alternate.openListing { error("Unexpected listing request") })
        assertEquals(previous, store.read())
    }

    @Test
    fun `Android cloud and device transfers cannot carry local preferences`() {
        val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        val manifest = parser.parse(main.resolve("AndroidManifest.xml"))
        val application = manifest.getElementsByTagName("application").item(0) as Element
        assertEquals("false", application.getAttribute("android:allowBackup"))
        assertEquals("false", application.getAttribute("android:fullBackupContent"))
        val resource = application.getAttribute("android:dataExtractionRules").removePrefix("@")
        val rules = parser.parse(main.resolve("res/$resource.xml"))
        for (transfer in listOf("cloud-backup", "device-transfer")) {
            val section = rules.getElementsByTagName(transfer).item(0) as Element
            val exclusions = section.getElementsByTagName("exclude")
            assertTrue(
                (0 until exclusions.length).any {
                    val rule = exclusions.item(it) as Element
                    rule.getAttribute("domain") == "sharedpref" && rule.getAttribute("path") == "."
                },
            )
        }
    }

    @Test
    fun `portable settings export and restore leave installation counters and dismissal alone`() {
        val settings = app.getSharedPreferences(SettingsContract.SETTINGS_FILE, Context.MODE_PRIVATE)
        val before = SettingsBackup.exportToJson(settings)
        val rating = experienced()
        val visit = rating.show(SectionOwner.HISTORY)
        rating.presented(visit)
        rating.decline()
        val after = store.read()
        assertEquals(before.toString(), SettingsBackup.exportToJson(settings).toString())
        val editor = settings.edit().clear()
        SettingsBackup.restore(editor, SettingsBackup.parsedSettings(before))
        editor.apply()
        assertEquals(after, RatingStore(app).read())
        assertEquals(7 * day, monitoredMillis(app))
    }
}
