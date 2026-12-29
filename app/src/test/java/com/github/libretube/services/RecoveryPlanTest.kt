package com.github.libretube.services

import com.github.libretube.services.RecoveryPlan.Cause
import com.github.libretube.services.RecoveryPlan.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ParsingException
import java.io.IOException

class RecoveryPlanTest {
    private val plan = RecoveryPlan()

    private fun fail(id: String = "a", next: String? = null, otherWay: Boolean = false, cause: Cause = Cause.FAILED) =
        plan.next(cause, id, otherWay, next)

    @Test
    fun `reloads once, tries the other way, then gives up`() {
        assertEquals(Step.RELOAD, fail(otherWay = true))
        assertEquals(Step.OTHER_WAY, fail(otherWay = true))
        assertEquals(Step.STOP, fail(otherWay = false))
    }

    @Test
    fun `a video that fails for good makes place for the next one`() {
        fail(next = "b")
        assertEquals(Step.SKIP, fail(next = "b"))
        plan.onNewVideo()
        assertEquals(Step.RELOAD, fail("b"))
        assertEquals(Step.STOP, fail("b"))
    }

    @Test
    fun `a lost connection never costs a try or a video of the queue`() {
        repeat(20) { assertEquals(Step.WAIT, fail(next = "b", cause = Cause.NO_CONNECTION)) }
        assertEquals(Step.RELOAD, fail(next = "b"))
    }

    @Test
    fun `a blocked phone keeps the queue`() {
        assertEquals(Step.STOP, fail(next = "b", cause = Cause.BLOCKED))
    }

    @Test
    fun `a web page instead of an answer is a block`() {
        val page = ParsingException(
            "Got HTML document, expected JSON response (latest url was: " +
                "\"https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false\")"
        )
        assertTrue(isBlockPage(page))
        assertTrue(isBlockPage(IOException("wrapped", page)))
    }

    @Test
    fun `other errors are not a block page`() {
        assertFalse(isBlockPage(ParsingException("JSON response is too short")))
        assertFalse(isBlockPage(ParsingException("Could not get name", IOException("timeout"))))
        assertFalse(isBlockPage(ContentNotAvailableException("Video unavailable")))
        assertFalse(isBlockPage(IOException("Got HTML document")))
    }

    @Test
    fun `an unavailable video is skipped without another try`() {
        assertEquals(Step.SKIP, fail(next = "b", cause = Cause.UNAVAILABLE))
    }

    @Test
    fun `stops after a row of failing videos`() {
        val steps = (0..RecoveryPlan.MAX_SKIPS).map {
            fail("$it", next = "${it + 1}", cause = Cause.UNAVAILABLE).also { plan.onNewVideo() }
        }
        assertEquals(List(RecoveryPlan.MAX_SKIPS) { Step.SKIP } + Step.STOP, steps)
    }

    @Test
    fun `a repeating queue in which everything fails ends`() {
        assertEquals(Step.SKIP, fail("a", next = "b", cause = Cause.UNAVAILABLE))
        assertEquals(Step.STOP, fail("b", next = "a", cause = Cause.UNAVAILABLE))
    }

    @Test
    fun `playing well gives the video its tries back`() {
        fail()
        plan.onPlayedWell()
        assertEquals(Step.RELOAD, fail())
    }
}
