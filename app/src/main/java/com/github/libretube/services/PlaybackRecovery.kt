package com.github.libretube.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.github.libretube.R
import com.github.libretube.api.obj.Streams
import com.github.libretube.cast.CastManager
import com.github.libretube.constants.CustomPlaybackException
import com.github.libretube.constants.IntentData
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.toID
import com.github.libretube.extensions.toastFromMainThread
import com.github.libretube.helpers.ConnectionCheck
import com.github.libretube.helpers.NetworkProxy
import com.github.libretube.helpers.isIpBlock
import com.github.libretube.obj.StreamType
import com.github.libretube.player.WaitingMediaSource
import com.github.libretube.services.RecoveryPlan.Cause
import com.github.libretube.services.RecoveryPlan.Step
import com.github.libretube.util.PlayingQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException

/** fork: the ways a video can reach the phone, best one first. */
enum class StreamingWay { SABR, DASH, HLS }

fun Streams.streamingWays(): List<StreamingWay> = buildList {
    // the player has no support for SABR livestreams
    if (streamType == StreamType.VOD && serverAbrStreamingUrl != null && videoPlaybackUstreamerConfig != null)
        add(StreamingWay.SABR)
    if (streamType == StreamType.VOD && videoStreams.any { it.url?.startsWith("sabr://") != true })
        add(StreamingWay.DASH)
    if (hls != null) add(StreamingWay.HLS)
}

/**
 * fork: brings a video back that fails or hangs, from the second where it stopped, also with the
 * screen off. [RecoveryPlan] decides, this does it.
 */
@OptIn(UnstableApi::class)
class PlaybackRecovery(private val service: OnlinePlayerService) : Player.Listener {
    private class StalledException : Exception("no data for ${STALL_MS / 1000} seconds")

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val plan = RecoveryPlan()

    private var recoverJob: Job? = null
    private var stallJob: Job? = null
    private var playedWellJob: Job? = null

    private val usedUpWays = mutableSetOf<StreamingWay>()
    private var currentWay: StreamingWay? = null

    /** Where the video with this ID was when it was given up, for the retry button. */
    private var stoppedAt: Pair<String, Long>? = null

    private val player get() = service.exoPlayer

    /** Picks how to stream [streams], without the ways that already failed for this video. */
    fun chooseWay(streams: Streams): StreamingWay? =
        streams.streamingWays().firstOrNull { it !in usedUpWays }.also { currentWay = it }

    private fun hasOtherWay() =
        service.streams?.streamingWays().orEmpty().any { it !in usedUpWays && it != currentWay }

    /** A different video is about to play, or this one from the retry button. */
    fun onNewVideo(videoId: String) {
        recoverJob?.cancel()
        stallJob?.cancel()
        playedWellJob?.cancel()
        usedUpWays.clear()
        plan.onNewVideo()
        if (stoppedAt?.first != videoId) stoppedAt = null
        showNotice(null)
    }

    fun takeStoppedPosition(videoId: String): Long? =
        stoppedAt?.takeIf { it.first == videoId }?.second.also { stoppedAt = null }

    fun release() = scope.cancel()

    // what goes wrong

    /** Called from the player's own listener, before the screens hear of the error. */
    fun onError(error: PlaybackException) {
        val player = player ?: return
        if (CastManager.isCasting) return service.toastFromMainThread(error.localizedMessage.orEmpty())
        recover(error, player.currentPosition)
    }

    override fun onPlaybackStateChanged(playbackState: Int) = watchForStall()

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = watchForStall()

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        playedWellJob?.cancel()
        if (isPlaying) playedWellJob = scope.launch {
            delay(PLAYED_WELL_MS)
            plan.onPlayedWell()
        }
    }

    private fun watchForStall() {
        val player = player ?: return
        val isBuffering = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
        if (!isBuffering || recoverJob?.isActive == true || CastManager.isCasting) {
            stallJob?.cancel()
            return
        }
        if (stallJob?.isActive == true) return

        stallJob = scope.launch {
            var buffered = player.bufferedPosition
            var stalledMs = 0L
            while (stalledMs < STALL_MS) {
                delay(STALL_CHECK_MS)
                // slow, but there is still something coming in
                if (player.bufferedPosition != buffered) stalledMs = 0L else stalledMs += STALL_CHECK_MS
                buffered = player.bufferedPosition
            }
            recover(StalledException(), player.currentPosition)
        }
    }

    // bringing it back

    fun recover(error: Throwable, positionMs: Long) {
        if (recoverJob?.isActive == true) return
        Log.w(TAG(), "${service.videoId} failed at $positionMs ms: $error, ${error.cause}")

        val isLive = service.streams?.streamType == StreamType.LIVE
        val resumeAtMs = if (isLive) 0L else positionMs
        holdPlayer(resumeAtMs)

        recoverJob = scope.launch {
            var failure: Throwable? = error
            while (failure != null) {
                val step = plan.next(causeOf(failure), service.videoId, hasOtherWay(), PlayingQueue.getNext())
                Log.i(TAG(), "${service.videoId}: $step")
                failure = when (step) {
                    Step.WAIT -> {
                        if (!waitForConnection()) return@launch stop(R.string.player_no_connection, failure, resumeAtMs)
                        service.loadVideo(resumeAtMs, isReload = true)
                    }

                    Step.RELOAD -> {
                        delay(RELOAD_DELAY_MS)
                        service.loadVideo(resumeAtMs, isReload = true)
                    }

                    Step.OTHER_WAY -> {
                        currentWay?.let { usedUpWays.add(it) }
                        service.playLoadedVideo(resumeAtMs, isReload = true)
                        null
                    }

                    Step.SKIP -> return@launch skip()
                    Step.STOP -> return@launch stop(R.string.player_failed, failure, resumeAtMs)
                }
            }
        }.also {
            // the new source can hang as well
            it.invokeOnCompletion { error -> if (error == null) scope.launch { watchForStall() } }
        }
    }

    private suspend fun causeOf(error: Throwable): Cause {
        val causes = generateSequence(error) { it.cause }.take(8)
        return when {
            isIpBlock(error) || isBlockPage(error) -> Cause.BLOCKED
            causes.any { it is ContentNotAvailableException } -> Cause.UNAVAILABLE
            !ConnectionCheck.canReachYouTube(service) -> Cause.NO_CONNECTION
            else -> Cause.FAILED
        }
    }

    /** Takes the error away and keeps the player buffering, see [WaitingMediaSource]. */
    private fun holdPlayer(positionMs: Long) {
        val player = player ?: return
        service.isTransitioning = true
        val item = player.currentMediaItem ?: queuedItem().also { player.playWhenReady = service.startsByItself }
        player.setMediaSource(WaitingMediaSource(item, (service.streams?.duration ?: 0) * 1000), positionMs)
        player.prepare()
    }

    /** A video that never loaded has no title yet, but the queue knows it. */
    private fun queuedItem(): MediaItem {
        val stream = PlayingQueue.getStreams().firstOrNull { it.url?.toID() == service.videoId }
        val metadata = MediaMetadata.Builder()
            .setTitle(stream?.title)
            .setArtist(stream?.uploaderName)
            .setArtworkUri(stream?.thumbnail?.toUri())
            .build()
        return MediaItem.Builder().setMediaId(service.videoId).setMediaMetadata(metadata).build()
    }

    private suspend fun waitForConnection(): Boolean {
        showNotice(service.getString(R.string.player_waiting))
        val isBack = withTimeoutOrNull(MAX_WAIT_MS) {
            while (!ConnectionCheck.canReachYouTube(service)) delay(CONNECTION_CHECK_MS)
            true
        }
        showNotice(null)
        return isBack == true
    }

    private fun skip() {
        val title = PlayingQueue.getStreams().firstOrNull { it.url?.toID() == service.videoId }?.title
            ?: service.streams?.title ?: service.videoId
        val next = PlayingQueue.getNext() ?: return
        announce(service.getString(R.string.player_skipped, title))
        service.navigateVideo(next)
    }

    private fun stop(messageRes: Int, error: Throwable, positionMs: Long) {
        val message = when {
            isIpBlock(error) -> service.getString(
                if (NetworkProxy.proxies().isEmpty()) R.string.ip_blocked_no_proxies
                else R.string.ip_blocked_all_proxies
            )
            // the proxies don't take turns for this one, so it says nothing about them
            isBlockPage(error) -> service.getString(R.string.ip_blocked_no_proxies)
            // the player's own errors only say "Source error"
            error is PlaybackException || error is StalledException || messageRes != R.string.player_failed ->
                service.getString(messageRes)

            else -> error.localizedMessage?.takeIf { it.isNotBlank() } ?: service.getString(messageRes)
        }
        val errorCode = when (error) {
            is ContentNotAvailableException -> CustomPlaybackException.ERROR_CONTENT_NOT_AVAILABLE
            else -> PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        }

        stoppedAt = service.videoId to positionMs
        player?.stop()
        val exception = PlaybackException(message, null, errorCode, Bundle.EMPTY)
        service.sessions.forEach { it.setPlaybackException(exception) }
        announce(message)
    }

    // telling the user

    /** Shows [text] in the open player, or takes it away again. */
    private fun showNotice(text: String?) {
        val args = bundleOf(IntentData.playerNotice to text)
        service.sessions.forEach {
            it.broadcastCustomCommand(AbstractPlayerService.onPlayerNoticeCommand, args)
        }
    }

    /** With the screen off, the message waits until somebody can read it. */
    private fun announce(message: String) {
        val context = service.applicationContext
        if (context.getSystemService<PowerManager>()?.isInteractive != false) {
            context.toastFromMainThread(message)
            return
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                context.toastFromMainThread(message)
                context.unregisterReceiver(this)
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    companion object {
        private const val STALL_MS = 20_000L
        private const val STALL_CHECK_MS = 2_000L
        private const val PLAYED_WELL_MS = 30_000L
        private const val RELOAD_DELAY_MS = 1_000L
        private const val CONNECTION_CHECK_MS = 5_000L

        // Android gives up on a player that buffers for ten minutes
        private const val MAX_WAIT_MS = 9 * 60_000L
    }
}
