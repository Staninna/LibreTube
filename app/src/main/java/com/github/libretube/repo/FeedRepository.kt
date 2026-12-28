package com.github.libretube.repo

import com.github.libretube.api.obj.StreamItem
import com.github.libretube.db.obj.SubscriptionsFeedItem

data class FeedProgress(
    val currentProgress: Int,
    val total: Int,
    /** The feed as far as it is loaded, set whenever new videos came in during a refresh. */
    val feed: List<StreamItem>? = null
)

sealed class FeedRefresh {
    object Automatically: FeedRefresh()
    object All: FeedRefresh()
    class OnlySome(val channelIds: List<String>): FeedRefresh()
    object Stored: FeedRefresh() // fork: only what is on the phone, never asks YouTube
}

interface FeedRepository {
    /**
     * Loads the user's video feed based on the subscribed channels.
     * Depending on [refresh], the feed is refetched from YouTube.
     */
    suspend fun getFeed(
        refresh: FeedRefresh,
        onProgressUpdate: (FeedProgress) -> Unit = {}
    ): List<StreamItem>
    suspend fun removeChannel(channelId: String) {}
    suspend fun submitFeedItemChange(feedItem: SubscriptionsFeedItem) {}
}