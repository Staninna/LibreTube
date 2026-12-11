package com.github.libretube.helpers

import com.github.libretube.api.JsonHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.TimeUnit

class LiveStreamRemindersTest {
    private val start = 1_700_000_000_000L
    private val minute = TimeUnit.MINUTES.toMillis(1)
    private val hour = TimeUnit.HOURS.toMillis(1)

    private fun next(now: Long) = LiveStreamReminders.nextCheckTime(now, start)

    @Test
    fun firstCheckIsRightAwayOrTenMinutesBeforeTheStart() {
        assertEquals(start - 10 * minute, LiveStreamReminders.firstCheckTime(start - 2 * hour, start))
        assertEquals(start - 5 * minute, LiveStreamReminders.firstCheckTime(start - 5 * minute, start))
        assertEquals(start + hour, LiveStreamReminders.firstCheckTime(start + hour, start))
    }

    @Test
    fun waitsUntilTenMinutesBeforeTheStart() {
        assertEquals(start - 10 * minute, next(start - 3 * hour))
    }

    @Test
    fun checksEveryMinuteAroundTheStart() {
        assertEquals(start - 9 * minute, next(start - 10 * minute))
        assertEquals(start + minute, next(start))
        assertEquals(start + 15 * minute, next(start + 14 * minute))
    }

    @Test
    fun checksLessOftenLater() {
        assertEquals(start + 18 * minute, next(start + 15 * minute))
        assertEquals(start + 62 * minute, next(start + 59 * minute))
        assertEquals(start + 70 * minute, next(start + 60 * minute))
        assertEquals(start + 11 * hour + 10 * minute, next(start + 11 * hour))
    }

    @Test
    fun givesUpOnStreamsThatNeverStart() {
        assertNull(next(start + LiveStreamReminders.GIVE_UP_AFTER_MILLIS + 1))
    }

    @Test
    fun storedFormatRoundTrips() {
        val reminders = listOf(
            LiveStreamReminder("abc", "Title, with comma", "Channel", null, start)
        )
        val stored = JsonHelper.json.encodeToString(reminders)
        assertEquals(reminders, JsonHelper.json.decodeFromString<List<LiveStreamReminder>>(stored))
    }
}
