package com.github.libretube.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.time.Duration.Companion.minutes

class FeedCheckTest {
    private val now = 1_800_000_000_000L

    @Test
    fun aCheckIsDueAfterHalfAnHour() {
        assertFalse(FeedCheck.isDue(now, now))
        assertFalse(FeedCheck.isDue(now, now - 30.minutes.inWholeMilliseconds))
        assertTrue(FeedCheck.isDue(now, now - 31.minutes.inWholeMilliseconds))
        assertTrue("never checked", FeedCheck.isDue(now, 0))
        assertTrue("the clock was set back", FeedCheck.isDue(now, now + 1.minutes.inWholeMilliseconds))
    }

    @Test
    fun aCheckWithoutConnectionDoesNotCount() {
        assertTrue(FeedCheck.counts(asked = 10, neverSent = 0))
        assertTrue(FeedCheck.counts(asked = 10, neverSent = 5))
        assertFalse(FeedCheck.counts(asked = 10, neverSent = 6))
        assertFalse("nobody to ask yet", FeedCheck.counts(asked = 0, neverSent = 0))
    }

    @Test
    fun knowsRequestsThatNeverLeftThePhone() {
        assertTrue(FeedCheck.wasNeverSent(RuntimeException(IOException(UnknownHostException()))))
        assertFalse(FeedCheck.wasNeverSent(SocketTimeoutException()))
        assertFalse(FeedCheck.wasNeverSent(IllegalStateException("blocked")))
    }

    @Test
    fun onlyTheAskedChannelsChange() {
        assertEquals(setOf("a", "c"), FeedCheck.merge(setOf("a", "b"), listOf("b", "c"), listOf("c")))
        assertEquals(setOf("a"), FeedCheck.merge(setOf("a", "b"), listOf("b"), emptyList()))
    }
}
