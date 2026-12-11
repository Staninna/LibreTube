package com.github.libretube.helpers

import com.github.libretube.api.JsonHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.TimeUnit

class LiveStreamRemindersTest {
    private val start = 1_700_000_000_000L
    private val minute = TimeUnit.MINUTES.toMillis(1)

    @Test
    fun waitsUntilTheScheduledStart() {
        assertEquals(30 * minute, LiveStreamReminders.nextCheckDelay(start - 30 * minute, start))
    }

    @Test
    fun pollsOnceTheScheduledStartHasPassed() {
        assertEquals(
            LiveStreamReminders.POLL_INTERVAL_MILLIS,
            LiveStreamReminders.nextCheckDelay(start, start)
        )
        assertEquals(
            LiveStreamReminders.POLL_INTERVAL_MILLIS,
            LiveStreamReminders.nextCheckDelay(start + 3 * 60 * minute, start)
        )
    }

    @Test
    fun givesUpOnStreamsThatNeverStart() {
        val late = start + LiveStreamReminders.GIVE_UP_AFTER_MILLIS + 1
        assertNull(LiveStreamReminders.nextCheckDelay(late, start))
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
