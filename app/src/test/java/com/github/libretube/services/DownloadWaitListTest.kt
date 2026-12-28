package com.github.libretube.services

import com.github.libretube.services.DownloadWaitList.Change
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadWaitListTest {
    private val list = DownloadWaitList()

    @Test
    fun aDownloadPausedByTheUserStaysPaused() {
        list.waitForConnection(1)
        list.hold(1)
        assertFalse(list.isInLine(1))
        assertFalse("Wi-Fi must not start it again", list.hasWaiting())

        list.release(1)
        assertTrue(list.isInLine(1))
    }

    @Test
    fun aDownloadThatWaitsIsNotInLine() {
        list.waitForConnection(1)
        assertFalse(list.isInLine(1))
        assertEquals(listOf(1), list.waiting())
        assertTrue(list.isInLine(2))
    }

    @Test
    fun wifiCarriesOnAndMobileDataDoesNot() {
        assertEquals(Change.NONE, list.onConnection("mobile", metered = true, validated = true))
        assertEquals(Change.CARRY_ON, list.onConnection("wifi", metered = false, validated = false))
        assertEquals(Change.NONE, list.onConnection("wifi", metered = false, validated = false))
        assertEquals(Change.STOP_RUNNING, list.onConnection("mobile", metered = true, validated = true))
        assertEquals(Change.NONE, list.onConnection("mobile", metered = true, validated = true))
    }

    @Test
    fun wifiThatGetsItsInternetBackCarriesOn() {
        list.onConnection("wifi", metered = false, validated = true)
        list.onConnection("wifi", metered = false, validated = false)
        assertEquals(Change.CARRY_ON, list.onConnection("wifi", metered = false, validated = true))
    }

    @Test
    fun aSecondMobileNetworkDoesNotStopWhatWasStartedByHand() {
        list.onConnection("mobile", metered = true, validated = true)
        assertEquals(Change.NONE, list.onConnection("other mobile", metered = true, validated = true))
    }
}
