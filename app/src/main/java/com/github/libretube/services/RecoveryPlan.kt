package com.github.libretube.services

import org.schabi.newpipe.extractor.exceptions.ParsingException

/**
 * fork: whether Google sent its "Sorry..." page instead of an answer, as it does to an address
 * that asked too much. NewPipe only says that it got a web page.
 */
fun isBlockPage(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8)
    .any { it is ParsingException && it.message.orEmpty().startsWith("Got HTML document") }

/**
 * fork: what to do about a video that doesn't play, or stopped playing.
 *
 * It is loaded again once, then tried another way of streaming, and only then given up. A video
 * that is given up makes place for the next one in the queue. A lost connection is not the video's
 * fault, so that never costs a try.
 */
class RecoveryPlan {
    enum class Cause {
        NO_CONNECTION,

        /** YouTube refuses this phone, so every other video fails too. */
        BLOCKED,

        /** Private, deleted or not out yet: trying again doesn't help. */
        UNAVAILABLE,

        FAILED
    }

    enum class Step { WAIT, RELOAD, OTHER_WAY, SKIP, STOP }

    private var tries = 0
    private val skipped = mutableSetOf<String>()

    fun next(cause: Cause, videoId: String, hasOtherWay: Boolean, nextVideoId: String?): Step = when (cause) {
        Cause.NO_CONNECTION -> Step.WAIT
        Cause.BLOCKED -> stop()
        Cause.UNAVAILABLE -> giveUp(videoId, nextVideoId)
        Cause.FAILED -> when {
            tries == 0 -> Step.RELOAD.also { tries = 1 }
            // each way is used up after its turn, so this ends
            hasOtherWay -> Step.OTHER_WAY
            else -> giveUp(videoId, nextVideoId)
        }
    }

    private fun giveUp(videoId: String, nextVideoId: String?): Step {
        skipped.add(videoId)
        // a whole row of failing videos means that something else is wrong: keep the rest of the queue
        val maySkip = nextVideoId != null && nextVideoId !in skipped && skipped.size <= MAX_SKIPS
        return if (maySkip) Step.SKIP else stop()
    }

    private fun stop(): Step {
        skipped.clear()
        return Step.STOP
    }

    fun onNewVideo() {
        tries = 0
    }

    /** It played long enough to say that the last try worked. */
    fun onPlayedWell() {
        tries = 0
        skipped.clear()
    }

    companion object {
        const val MAX_SKIPS = 5
    }
}
