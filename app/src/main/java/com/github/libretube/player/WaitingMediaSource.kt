package com.github.libretube.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * fork: stands in for a video that is being loaded again. The player keeps buffering at its
 * position, with the same title and length, and never fails.
 *
 * That matters most with the screen off: an error or an empty player takes the notification away,
 * and Android then puts the app to sleep before the video is back.
 */
@OptIn(UnstableApi::class)
class WaitingMediaSource(
    private val item: MediaItem,
    private val durationMs: Long
) : BaseMediaSource() {
    override fun getMediaItem() = item

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        val durationUs = if (durationMs > 0) durationMs * 1000 else C.TIME_UNSET
        refreshSourceInfo(SinglePeriodTimeline(durationUs, true, false, false, null, item))
    }

    override fun maybeThrowSourceInfoRefreshError() = Unit

    override fun createPeriod(
        id: MediaSource.MediaPeriodId,
        allocator: Allocator,
        startPositionUs: Long
    ): MediaPeriod = WaitingMediaPeriod()

    override fun releasePeriod(mediaPeriod: MediaPeriod) = Unit

    override fun releaseSourceInternal() = Unit

    /** Never tells that it is prepared, so none of the rest is reached. */
    private class WaitingMediaPeriod : MediaPeriod {
        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) = Unit
        override fun maybeThrowPrepareError() = Unit
        override fun getTrackGroups(): TrackGroupArray = TrackGroupArray.EMPTY
        override fun selectTracks(
            selections: Array<out ExoTrackSelection?>,
            mayRetainStreamFlags: BooleanArray,
            streams: Array<SampleStream?>,
            streamResetFlags: BooleanArray,
            positionUs: Long
        ) = positionUs

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = Unit
        override fun readDiscontinuity() = C.TIME_UNSET
        override fun seekToUs(positionUs: Long) = positionUs
        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters) = positionUs
        override fun getBufferedPositionUs() = 0L
        override fun getNextLoadPositionUs() = 0L
        override fun continueLoading(loadingInfo: LoadingInfo) = false

        // otherwise the player takes itself for stuck
        override fun isLoading() = true
        override fun reevaluateBuffer(positionUs: Long) = Unit
    }
}
