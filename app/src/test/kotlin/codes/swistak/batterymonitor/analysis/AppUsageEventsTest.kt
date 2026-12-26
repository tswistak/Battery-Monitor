package codes.swistak.batterymonitor.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUsageEventsTest {
    @Test
    fun `parallel windows contribute overlapping times but activities within one package count once`() {
        val events = sequenceOf(
            AppEvent(2, "one", activity = 1, resumed = true, uid = 10),
            AppEvent(4, "one", activity = 2, resumed = true, uid = 10),
            AppEvent(5, "two", activity = 1, resumed = true, uid = 20),
            AppEvent(6, "one", activity = 1),
            AppEvent(7, "one", activity = 1),
            AppEvent(8, "one", activity = 2),
            AppEvent(12, "two", activity = 1),
        )
        assertEquals(
            listOf(AppInterval(3, 8, "one", 10), AppInterval(5, 10, "two", 20)),
            appIntervals(events, 3, 10),
        )
    }

    @Test
    fun `a screen off or lost sample closes every open activity without assuming an earlier start`() {
        val events = sequenceOf(
            AppEvent(1, "unknown"),
            AppEvent(2, "one", resumed = true),
            AppEvent(3, "two", resumed = true),
            AppEvent(5),
            AppEvent(7, "two"),
            AppEvent(10, "one", resumed = true),
        )
        assertEquals(
            listOf(AppInterval(2, 5, "one", null), AppInterval(3, 5, "two", null)),
            appIntervals(events, 0, 10),
        )
    }

    @Test
    fun `compact reports keep clones distinct and discard duplicate or out of scope events`() {
        val text = """
            time=10 type=ACTIVITY_RESUMED package=unscoped
            user=0
              Last 24 hour events (beginTime=1 endTime=100 )
                time=5 type=ACTIVITY_RESUMED package=prior
                time=11 type=ACTIVITY_RESUMED package=app instanceId=21
                time=15 type=ACTIVITY_PAUSED package=app instanceId=21
                time=11 type=ACTIVITY_RESUMED package=app instanceId=21
                time=15 type=ACTIVITY_PAUSED package=app instanceId=21
            user=10
              Last 24 hour events (beginTime=1 endTime=100 )
                time=12 type=MOVE_TO_FOREGROUND package=app
                time=18 type=SCREEN_NON_INTERACTIVE package=android
                time=20 type=MOVE_TO_FOREGROUND package=future
            user=11
              time=10 type=ACTIVITY_RESUMED package=locked
        """.trimIndent()
        val events = checkNotNull(shellAppEvents(text, 10, 20))
        assertEquals(4, events.size)
        assertEquals(
            listOf(AppInterval(11, 15, "app", null), AppInterval(12, 18, "app", null, 10)),
            appIntervals(events.asSequence(), 10, 20),
        )
        assertNull(shellAppEvents("Permission denied", 10, 20))
    }
}
