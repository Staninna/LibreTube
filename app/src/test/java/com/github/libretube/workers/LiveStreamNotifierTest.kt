package com.github.libretube.workers

import com.github.libretube.api.obj.StreamItem
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

class LiveStreamNotifierTest {
    private val now = 1_700_000_000_000L
    private val hour = TimeUnit.HOURS.toMillis(1)

    private fun stream(
        id: String,
        uploaded: Long,
        duration: Long? = -1,
        channel: String = "UCchannel",
        isShort: Boolean = false
    ) = StreamItem(
        url = "/watch?v=$id",
        uploaderUrl = "/channel/$channel",
        uploaded = uploaded,
        duration = duration,
        isShort = isShort
    )

    private fun candidates(
        feed: List<StreamItem>,
        notified: Set<String> = emptySet(),
        ignored: Set<String> = emptySet()
    ) = LiveStreamNotifier.findCandidates(feed, now, notified, ignored).map { it.url }

    @Test
    fun picksRecentLivestreamsOnly() {
        val feed = listOf(
            stream("live", now - hour),
            stream("video", now - hour, duration = 600),
            stream("short", now - hour, isShort = true),
            stream("upcoming", now + hour),
            stream("old", now - 13 * hour)
        )
        assertEquals(listOf("/watch?v=live"), candidates(feed))
    }

    @Test
    fun skipsAnnouncedStreamsAndMutedChannels() {
        val feed = listOf(
            stream("announced", now - hour),
            stream("muted", now - hour, channel = "UCmuted"),
            stream("new", now - hour)
        )
        assertEquals(
            listOf("/watch?v=new"),
            candidates(feed, notified = setOf("announced"), ignored = setOf("UCmuted"))
        )
    }

    @Test
    fun newestFirstAndCapped() {
        val feed = (1..20).map { stream("s$it", now - it * 60_000L) } + stream("s1", now - 60_000L)
        val result = candidates(feed)
        assertEquals(LiveStreamNotifier.MAX_CHECKS_PER_RUN, result.size)
        assertEquals("/watch?v=s1", result.first())
        assertEquals(result.distinct(), result)
    }
}
