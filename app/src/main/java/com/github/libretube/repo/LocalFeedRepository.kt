package com.github.libretube.repo

import android.util.Log
import com.github.libretube.LibreTubeApp
import com.github.libretube.api.SubscriptionHelper
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.api.obj.Subscription
import com.github.libretube.api.toStreamItem
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.db.DatabaseHolder
import com.github.libretube.db.obj.SubscriptionsFeedItem
import com.github.libretube.enums.ContentFilter
import com.github.libretube.extensions.parallelMap
import com.github.libretube.extensions.toID
import com.github.libretube.helpers.NetworkHelper
import com.github.libretube.helpers.NewPipeExtractorInstance
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.ui.dialogs.ShareDialog.Companion.YOUTUBE_FRONTEND_URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.feed.FeedInfo
import org.schabi.newpipe.extractor.stream.ContentAvailability
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class LocalFeedRepository : FeedRepository {
    private val relevantTabs =
        listOf(
            ContentFilter.LIVESTREAMS to ChannelTabs.LIVESTREAMS,
            ContentFilter.VIDEOS to ChannelTabs.VIDEOS,
            ContentFilter.SHORTS to ChannelTabs.SHORTS
        ).mapNotNull { (filter, tab) ->
            if (filter.isEnabled) tab else null
        }.toTypedArray()

    override suspend fun submitFeedItemChange(feedItem: SubscriptionsFeedItem) {
        DatabaseHolder.Database.feedDao().update(feedItem)
    }

    override suspend fun removeChannel(channelId: String) {
        DatabaseHolder.Database.feedDao().delete(channelId)
        FeedCheck.store(listOf(channelId), emptyList(), everyChannel = false)
    }

    // fork: one refresh at a time, and when to do one by itself, see [FeedCheck]
    override suspend fun getFeed(
        refresh: FeedRefresh,
        onProgressUpdate: (FeedProgress) -> Unit
    ): List<StreamItem> {
        if (refresh is FeedRefresh.Stored) return storedFeed()
        if (refresh is FeedRefresh.Automatically) {
            if (!mayRefreshByItself()) return storedFeed()
            // what is stored is worth showing while the refresh waits for its turn
            onProgressUpdate(FeedProgress(0, 0, storedFeed().ifEmpty { null }))
        }

        return refreshLock.withLock {
            // the background check may just have done it
            if (refresh is FeedRefresh.Automatically && !mayRefreshByItself()) storedFeed()
            else refreshAndGetFeed(refresh, onProgressUpdate)
        }
    }

    private suspend fun storedFeed() =
        DatabaseHolder.Database.feedDao().getAll().map(SubscriptionsFeedItem::toStreamItem)

    private fun mayRefreshByItself(): Boolean {
        val lastCheck =
            PreferenceHelper.getLong(PreferenceKeys.LAST_LOCAL_FEED_REFRESH_TIMESTAMP_MILLIS, 0)
        return FeedCheck.isDue(System.currentTimeMillis(), lastCheck) &&
            NetworkHelper.isNetworkAvailable(LibreTubeApp.instance)
    }

    private suspend fun refreshAndGetFeed(
        refresh: FeedRefresh,
        onProgressUpdate: (FeedProgress) -> Unit
    ): List<StreamItem> {
        val nowMillis = Instant.now().toEpochMilli()
        val minimumDateMillis = nowMillis - Duration.ofDays(MAX_FEED_AGE_DAYS).toMillis()

        val channelIdsToRefresh = when (refresh) {
            is FeedRefresh.All -> {
                val channelIds = SubscriptionHelper.getSubscriptionChannelIds()
                // remove all channels that are no longer subscribed to, e.g. when the user switched
                // the account
                DatabaseHolder.Database.feedDao().deleteAllExcept(channelIds)
                channelIds
            }
            is FeedRefresh.Automatically, FeedRefresh.Stored ->
                SubscriptionHelper.getSubscriptionChannelIds()
            is FeedRefresh.OnlySome -> refresh.channelIds
        }

        DatabaseHolder.Database.feedDao().cleanUpOlderThan(minimumDateMillis)
        val failures = refreshFeed(channelIdsToRefresh, minimumDateMillis, onProgressUpdate)

        val everyChannel = refresh !is FeedRefresh.OnlySome
        FeedCheck.store(channelIdsToRefresh, failures.keys, everyChannel)
        val neverSent = failures.values.count(FeedCheck::wasNeverSent)
        // a refresh of one channel group says nothing about the other channels
        if (everyChannel && FeedCheck.counts(channelIdsToRefresh.size, neverSent)) {
            PreferenceHelper.putLong(PreferenceKeys.LAST_LOCAL_FEED_REFRESH_TIMESTAMP_MILLIS, nowMillis)
        }

        return storedFeed()
    }

    private suspend fun refreshFeed(
        channelIds: List<String>,
        minimumDateMillis: Long,
        onProgressUpdate: (FeedProgress) -> Unit
    ): Map<String, Exception> {
        // fork: the channels that could not be reached, with the reason
        val failures = ConcurrentHashMap<String, Exception>()
        if (channelIds.isEmpty()) return failures

        val totalExtractionCount = AtomicInteger()
        val channelExtractionCount = AtomicInteger()
        // show what is already stored right away, the refresh fills in the rest as it goes
        val storedFeed = DatabaseHolder.Database.feedDao().getAll().map(SubscriptionsFeedItem::toStreamItem)
        withContext(Dispatchers.Main) {
            // an empty list would show the "no videos" screen instead of the loading spinner
            onProgressUpdate(FeedProgress(0, channelIds.size, storedFeed.ifEmpty { null }))
        }

        for (channelIdChunk in channelIds.chunked(CHANNEL_CHUNK_SIZE)) {
            val count = channelExtractionCount.get()
            if (count >= CHANNEL_BATCH_SIZE) {
                // add a delay after each BATCH_SIZE amount of fully-fetched channels
                delay(CHANNEL_BATCH_DELAY.random().milliseconds)
                channelExtractionCount.set(0)
            }

            val (channels, collectedFeedItems) = channelIdChunk.parallelMap { channelId ->
                try {
                    getRelatedStreams(channelId, minimumDateMillis).also {
                        if (it.second.isNotEmpty())
                            // increase counter if we had to fully fetch the channel
                            channelExtractionCount.incrementAndGet()
                    }
                } catch (e: CancellationException) {
                    throw e // fork: a stopped refresh is no failed channel
                } catch (e: Exception) {
                    Log.e(channelId, e.stackTraceToString())
                    failures[channelId] = e
                    null
                } finally {
                    withContext(Dispatchers.Main) {
                        onProgressUpdate(FeedProgress(totalExtractionCount.incrementAndGet(), channelIds.size))
                    }
                }
            }.filterNotNull().unzip()

            // update subscriptions channels in case they've changed (e.g. different avatar or name)
            SubscriptionHelper.submitSubscriptionChannelInfosChanged(channels.filterNotNull())
            val newItems = collectedFeedItems.flatten()
            DatabaseHolder.Database.feedDao().insertAll(newItems.map(StreamItem::toFeedItem))

            if (newItems.isNotEmpty()) {
                val feed = DatabaseHolder.Database.feedDao().getAll().map(SubscriptionsFeedItem::toStreamItem)
                withContext(Dispatchers.Main) {
                    onProgressUpdate(FeedProgress(totalExtractionCount.get(), channelIds.size, feed))
                }
            }
        }
        return failures
    }

    private suspend fun getRelatedStreams(
        channelId: String,
        minimumDateMillis: Long
    ): Pair<Subscription?, List<StreamItem>> {
        val channelUrl = "$YOUTUBE_FRONTEND_URL/channel/${channelId}"
        val feedInfo = FeedInfo.getInfo(channelUrl)
        val feedInfoItems = feedInfo.relatedItems.associateBy { it.url.toID() }

        // fork: maxBy threw for a channel without videos, which then counted as unreachable
        val mostRecentChannelVideo = feedInfo.relatedItems.maxByOrNull {
            it.uploadDate?.offsetDateTime()?.toInstant()?.toEpochMilli() ?: 0
        } ?: return Pair(null, emptyList())

        // check if the channel has at least one video whose upload time is newer than the maximum
        // feed ago and which is not yet stored in the database
        val mostRecentUploadTime =
            mostRecentChannelVideo.uploadDate?.offsetDateTime()?.toInstant()?.toEpochMilli() ?: 0
        val hasNewerUploads =
            mostRecentUploadTime > minimumDateMillis && !DatabaseHolder.Database.feedDao()
                .contains(mostRecentChannelVideo.url.toID())
        if (!hasNewerUploads) return Pair(null, emptyList())

        val channelInfo = ChannelInfo.getInfo(channelUrl)
        val channelAvatar = channelInfo.avatars.maxByOrNull { it.height }?.url
        val subscription =
            Subscription(channelId, channelInfo.name, channelAvatar, channelInfo.isVerified)

        val relevantInfoTabs = channelInfo.tabs.filter { tab ->
            relevantTabs.any { tab.contentFilters.contains(it) }
        }

        val tabResults = relevantInfoTabs.parallelMap { tab ->
            runCatching {
                ChannelTabInfo.getInfo(NewPipeExtractorInstance.extractor, tab).relatedItems
            }
        }
        // fork: there is a new video, but no tab could be loaded to get it
        if (tabResults.isNotEmpty() && tabResults.all { it.isFailure }) tabResults.first().getOrThrow()

        val related = tabResults.map { it.getOrElse { emptyList() } }.flatten().filterIsInstance<StreamInfoItem>()
            .filter {
                it.contentAvailability in arrayOf(
                    ContentAvailability.AVAILABLE,
                    ContentAvailability.UPCOMING,
                    ContentAvailability.UNKNOWN
                )
            }

        val streamItems = related.map { item ->
            // avatar is not always included in these info items, thus must be taken from channel info response
            item.toStreamItem(
                channelAvatar,
                // shorts fetched via the shorts tab don't have upload dates so we fall back to the feedInfo
                feedInfoItems[item.url.toID()]
            )
        }.filter { it.uploaded > minimumDateMillis }
        return Pair(subscription, streamItems)
    }

    companion object {
        /**
         * Amount of feeds that are fetched concurrently.
         *
         * Should ideally be a factor of `BATCH_SIZE` to be correctly applied.
         */
        const val CHANNEL_CHUNK_SIZE = 5

        /**
         * Maximum amount of feeds that should be fetched together, before a delay should be applied.
         */
        const val CHANNEL_BATCH_SIZE = 50

        /**
         * Millisecond delay after fetching `BATCH_SIZE` channels to avoid throttling.
         *
         * A channel is only counted as fetched when it had a recent upload, requiring to fetch
         * the channelInfo via Innertube.
         */
        val CHANNEL_BATCH_DELAY = (500L..1500L)

        private const val MAX_FEED_AGE_DAYS = 30L // 30 days

        private val refreshLock = Mutex() // fork
    }
}