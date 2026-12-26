package codes.swistak.batterymonitor.analysis

import android.app.AppOpsManager
import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], application = Application::class)
@Suppress("DEPRECATION")
class AppUsageTest {
    private val app = RuntimeEnvironment.getApplication()
    private val events = shadowOf(checkNotNull(app.getSystemService(UsageStatsManager::class.java)))

    private fun access(mode: Int) {
        shadowOf(checkNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            app.applicationInfo.uid,
            app.packageName,
            mode,
        )
    }

    private var now = System.currentTimeMillis()

    private fun advance(): Long {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        now = maxOf(now, System.currentTimeMillis()) + 5_000
        return now
    }

    @Test
    fun `permission alone cannot record and disabling closes the last confirmed activity without clearing history`() {
        access(AppOpsManager.MODE_ALLOWED)
        events.addEvent("prior", System.currentTimeMillis(), UsageEvents.Event.MOVE_TO_FOREGROUND)
        val beforeConsent = advance()
        AppUsage.collect(app, beforeConsent)
        assertFalse(AppUsage.enabled(app))
        assertTrue(AppUsage.intervals(app, 0, beforeConsent).isEmpty())

        assertTrue(AppUsage.setEnabled(app, true))
        val start = AppUsage.consentEpoch(app)
        events.addEvent("after", start + 1, UsageEvents.Event.MOVE_TO_FOREGROUND)
        val sample = advance()
        AppUsage.collect(app, sample)
        val expected = listOf(AppInterval(start + 1, sample, "after", null, localProfile))
        assertEquals(expected, AppUsage.intervals(app, 0, sample))
        assertTrue(AppUsage.partial(app, start - 1, sample))
        assertFalse(AppUsage.partial(app, start, sample))
        assertTrue(AppUsage.setEnabled(app, false))
        val later = advance()
        AppUsage.collect(app, later)
        assertEquals(expected, AppUsage.intervals(app, 0, later))
        assertTrue(AppUsage.partial(app, start, later))
        assertTrue(AppUsage.clear(app))
        assertFalse(AppUsage.enabled(app))
        assertTrue(AppUsage.intervals(app, 0, later).isEmpty())
        assertTrue(AppUsage.partial(app, start, sample))
    }

    @Test
    fun `an activity spans consecutive reads and closes at a pause on the shared boundary`() {
        access(AppOpsManager.MODE_ALLOWED)
        assertTrue(AppUsage.setEnabled(app, true))
        val start = AppUsage.consentEpoch(app)
        events.addEvent("first", start + 1, UsageEvents.Event.MOVE_TO_FOREGROUND)
        val middle = advance()
        events.addEvent("first", middle, UsageEvents.Event.MOVE_TO_BACKGROUND)
        AppUsage.collect(app, middle)
        val end = advance()
        AppUsage.collect(app, end)
        AppUsage.collect(app, end)
        assertEquals(
            listOf(AppInterval(start + 2, middle, "first", null, localProfile)),
            AppUsage.intervals(app, start + 2, end),
        )
        assertFalse(AppUsage.partial(app, start, end))
    }

    @Test
    fun `revocation creates a gap and clearing cannot replay old events or stale privileged results`() {
        access(AppOpsManager.MODE_ALLOWED)
        assertTrue(AppUsage.setEnabled(app, true))
        val epoch = AppUsage.consentEpoch(app)
        events.addEvent("first", epoch + 10, UsageEvents.Event.MOVE_TO_FOREGROUND)
        val firstEnd = advance()
        AppUsage.collect(app, firstEnd)

        access(AppOpsManager.MODE_IGNORED)
        assertFalse(AppUsage.hasAccess(app))
        AppUsage.collect(app, advance())
        assertEquals(0L, AppUsage.consentEpoch(app))
        access(AppOpsManager.MODE_ALLOWED)
        val now = advance()
        AppUsage.collect(app, now)
        assertEquals(firstEnd, AppUsage.intervals(app, 0, now).single().end)
        assertTrue(AppUsage.partial(app, epoch, now))

        assertTrue(AppUsage.clear(app))
        assertTrue(AppUsage.enabled(app))
        AppUsage.withConsent(app, epoch) { error("Late privileged data was accepted") }
        val later = advance()
        AppUsage.collect(app, later)
        assertTrue(AppUsage.intervals(app, 0, later).isEmpty())
    }
}
