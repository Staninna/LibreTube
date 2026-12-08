package com.github.libretube.api

import com.github.libretube.api.obj.ContentItem
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.obj.ChannelIdentifier

/**
 * Drops shorts from every list the app loads: trending, related videos, search,
 * channels (including their Shorts tab) and playlists. A short opened directly
 * (e.g. from a link) still plays.
 */
class NoShortsMediaServiceRepository(
    private val repository: MediaServiceRepository
) : MediaServiceRepository by repository {

    private fun List<StreamItem>.withoutShorts() = filterNot { it.isShort }

    @JvmName("contentWithoutShorts")
    private fun List<ContentItem>.withoutShorts() = filterNot { it.isShort == true }

    override suspend fun getTrending(region: String, category: TrendingCategory) =
        repository.getTrending(region, category).withoutShorts()

    override suspend fun getStreams(videoId: String) =
        repository.getStreams(videoId).let { it.copy(relatedStreams = it.relatedStreams.withoutShorts()) }

    override suspend fun getSearchResults(searchQuery: String, filter: String) =
        repository.getSearchResults(searchQuery, filter).let { it.copy(items = it.items.withoutShorts()) }

    override suspend fun getSearchResultsNextPage(searchQuery: String, filter: String, nextPage: String) =
        repository.getSearchResultsNextPage(searchQuery, filter, nextPage)
            .let { it.copy(items = it.items.withoutShorts()) }

    override suspend fun getChannel(channel: ChannelIdentifier) =
        repository.getChannel(channel).let { result ->
            result.copy(
                relatedStreams = result.relatedStreams.withoutShorts(),
                tabs = result.tabs.filterNot { it.name == "shorts" }
            )
        }

    override suspend fun getChannelTab(data: String, nextPage: String?) =
        repository.getChannelTab(data, nextPage).let { it.copy(content = it.content.withoutShorts()) }

    override suspend fun getChannelNextPage(channelId: String, nextPage: String) =
        repository.getChannelNextPage(channelId, nextPage)
            .let { it.copy(relatedStreams = it.relatedStreams.withoutShorts()) }

    override suspend fun getPlaylist(playlistId: String) =
        repository.getPlaylist(playlistId).let { it.copy(relatedStreams = it.relatedStreams.withoutShorts()) }

    override suspend fun getPlaylistNextPage(playlistId: String, nextPage: String) =
        repository.getPlaylistNextPage(playlistId, nextPage)
            .let { it.copy(relatedStreams = it.relatedStreams.withoutShorts()) }
}
