package com.github.libretube.cast

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import com.github.libretube.R
import com.github.libretube.api.MediaServiceRepository
import com.github.libretube.api.obj.PipedStream
import com.github.libretube.api.obj.Segment
import com.github.libretube.api.obj.Streams
import com.github.libretube.cast.mux.MuxedStream
import com.github.libretube.cast.mux.SegmentSource
import com.github.libretube.enums.SbSkipOptions
import com.github.libretube.extensions.toastFromMainThread
import com.github.libretube.helpers.PlayerHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Casting to a TV: the phone fetches the video the way the player does (SABR, the proxy, the
 * PoToken), muxes it into one MP4 file, serves that over Wi-Fi with [CastServer], and has the TV
 * play it. [CastService] keeps the phone serving while the screen is off.
 */
object CastManager {
    data class Session(
        val device: CastDevice,
        val videoId: String,
        val title: String,
        val uploader: String,
        val thumbnailUrl: String?,
        val state: RemoteState = RemoteState.LOADING,
        val positionMs: Long = 0,
        val durationMs: Long = 0,
        val volume: Float? = null,
    )

    private const val TAG = "CastManager"
    /** How long a finished video keeps the cast open, in polls of a second. */
    private const val END_AFTER_POLLS = 300

    private val _session = MutableStateFlow<Session?>(null)
    /** The current cast, or null when nothing is cast. */
    val session: StateFlow<Session?> = _session

    private val _stopped = MutableSharedFlow<Pair<String, Long>>(extraBufferCapacity = 4)
    /** A cast ended: the video and where the TV was in it, so the phone can go on from there. */
    val stopped: SharedFlow<Pair<String, Long>> = _stopped

    private val _finished = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** The TV played a video to the end: the player can cast the next one in the queue. */
    val finished: SharedFlow<String> = _finished

    @OptIn(ExperimentalCoroutinesApi::class)
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + worker)

    private lateinit var appContext: Context
    private var player: RemotePlayer? = null
    private var playerDeviceId: String? = null
    private var server: CastServer? = null
    private var stream: MuxedStream? = null
    private var loadJob: Job? = null
    private var pollJob: Job? = null
    private var segments: List<Segment> = emptyList()
    /** Counts casts, so a slow load that was replaced doesn't take over. */
    @Volatile private var generation = 0

    val isCasting get() = _session.value != null

    /**
     * Casts [videoId] to [device], starting at [startMs]. [info] gives the title and the like, as
     * the player shows them; the streams themselves are fetched here.
     */
    fun cast(context: Context, device: CastDevice, videoId: String, info: Streams, startMs: Long) {
        appContext = context.applicationContext
        val current = generation + 1
        generation = current
        val previous = _session.value
        if (previous != null && previous.videoId != videoId) {
            _stopped.tryEmit(previous.videoId to previous.positionMs)
        }
        _session.value = Session(
            device, videoId, info.title, info.uploader, info.thumbnailUrl,
            durationMs = info.duration * 1000,
            positionMs = startMs,
        )
        ContextCompat.startForegroundService(appContext, CastService.intent(appContext))

        loadJob?.cancel()
        pollJob?.cancel()
        loadJob = scope.launch {
            try {
                load(device, videoId, info, startMs, current)
            } catch (e: Exception) {
                if (generation != current) return@launch
                Log.e(TAG, "cast failed", e)
                val message = (e as? CastException)?.message
                    ?: appContext.getString(R.string.cast_failed, e.message.orEmpty())
                appContext.toastFromMainThread(message)
                end(current)
            }
        }
    }

    private class CastException(message: String) : IOException(message)

    private suspend fun load(device: CastDevice, videoId: String, info: Streams, startMs: Long, current: Int) {
        if (info.isLive) throw CastException(appContext.getString(R.string.cast_no_livestreams))
        // the player's copy has no stream lists: they are too big to pass around
        val streams = MediaServiceRepository.instance.getStreams(videoId)
        if (generation != current) return
        val video = CastFormats.video(streams)
        val audio = CastFormats.audio(streams)
        if (video == null || audio == null) throw CastException(appContext.getString(R.string.cast_no_formats))

        val muxed = MuxedStream.open(source(videoId, streams, video), source(videoId, streams, audio))
        if (generation != current) return muxed.close()

        val remote = player?.takeIf { playerDeviceId == device.id } ?: run {
            player?.let { old -> runCatching { old.stop() } }
            player = null
            when (device) {
                is CastDevice.Chromecast -> ChromecastPlayer(device)
                is CastDevice.Dlna -> DlnaPlayer(device)
            }
        }
        player = remote
        playerDeviceId = device.id
        val httpServer = server ?: CastServer().also { server = it }
        val path = httpServer.publish(muxed, videoId)
        stream?.close()
        stream = muxed

        val host = remote.localAddress.let { if (it.contains(':')) "[$it]" else it }
        val media = RemoteMedia(
            url = "http://$host:${httpServer.port}$path",
            title = info.title,
            uploader = info.uploader,
            thumbnailUrl = info.thumbnailUrl,
            durationMs = muxed.durationMs,
            sizeBytes = muxed.length,
        )
        segments = emptyList()
        scope.launch(Dispatchers.IO) { loadSegments(videoId, current) }
        remote.load(media, startMs)
        if (generation != current) return
        _session.update { it?.copy(durationMs = muxed.durationMs) }
        pollJob = scope.launch { poll(current) }
    }

    private fun source(videoId: String, streams: Streams, stream: PipedStream): SegmentSource =
        if (CastFormats.isSabr(stream)) {
            if (streams.serverAbrStreamingUrl == null || streams.videoPlaybackUstreamerConfig == null) {
                throw CastException(appContext.getString(R.string.cast_no_formats))
            }
            SabrSegmentSource(videoId, streams, stream)
        } else {
            HttpSegmentSource(stream.url!!)
        }

    private suspend fun loadSegments(videoId: String, current: Int) {
        if (!PlayerHelper.sponsorBlockEnabled) return
        val categories = PlayerHelper.getSponsorBlockCategories()
        if (categories.isEmpty()) return
        val loaded = runCatching {
            MediaServiceRepository.instance.getSegments(
                videoId, categories.keys.toList(), listOf("skip", "mute", "full", "poi", "chapter")
            ).segments
        }.getOrElse { emptyList() }
        scope.launch { if (generation == current) segments = loaded }
    }

    private suspend fun poll(current: Int) {
        var failures = 0
        var endedPolls = 0
        while (scope.isActive && generation == current) {
            val remote = player ?: return
            val status = try {
                remote.status().also { failures = 0 }
            } catch (e: Exception) {
                if (++failures >= 5) {
                    appContext.toastFromMainThread(R.string.cast_connection_lost)
                    end(current)
                    return
                }
                delay(1000)
                continue
            }
            if (generation != current) return
            _session.update {
                it?.copy(
                    state = status.state,
                    positionMs = status.positionMs,
                    durationMs = status.durationMs?.takeIf { d -> d > 0 } ?: it.durationMs,
                    volume = status.volume ?: it.volume,
                )
            }
            when (status.state) {
                RemoteState.PLAYING -> skipSegments(remote, status.positionMs)
                RemoteState.ENDED -> {
                    if (endedPolls++ == 0) _session.value?.let { _finished.tryEmit(it.videoId) }
                    // nothing came next: don't keep the phone awake for a finished video
                    if (endedPolls > END_AFTER_POLLS) {
                        scope.launch { if (generation == current) stop() }
                        return
                    }
                }
                RemoteState.STOPPED -> {
                    end(current)
                    return
                }
                RemoteState.ERROR -> {
                    appContext.toastFromMainThread(R.string.cast_tv_error)
                    end(current)
                    return
                }
                else -> Unit
            }
            if (status.state != RemoteState.ENDED) endedPolls = 0
            delay(1000)
        }
    }

    private fun skipSegments(remote: RemotePlayer, positionMs: Long) {
        val config = PlayerHelper.getSponsorBlockCategories()
        for (segment in segments) {
            val option = config[segment.category] ?: continue
            if (option != SbSkipOptions.AUTOMATIC && option != SbSkipOptions.AUTOMATIC_ONCE) continue
            if (option == SbSkipOptions.AUTOMATIC_ONCE && segment.skipped) continue
            val (start, end) = segment.segmentStartAndEnd
            val startMs = (start * 1000).toLong()
            val endMs = (end * 1000).toLong()
            // not right at the end, which would skip the end of the video over and over
            if (positionMs !in startMs until endMs || endMs - positionMs < 1000) continue
            runCatching { remote.seek(endMs) }
            segment.skipped = true
            _session.update { it?.copy(positionMs = endMs) }
            if (PlayerHelper.sponsorBlockNotifications) appContext.toastFromMainThread(R.string.segment_skipped)
            return
        }
    }

    fun togglePlay() = command { remote ->
        val state = _session.value?.state
        if (state == RemoteState.PLAYING || state == RemoteState.BUFFERING) {
            remote.pause()
            _session.update { it?.copy(state = RemoteState.PAUSED) }
        } else {
            remote.play()
            _session.update { it?.copy(state = RemoteState.PLAYING) }
        }
    }

    fun seekTo(positionMs: Long) {
        val session = _session.value ?: return
        val target = positionMs.coerceIn(0, maxOf(0, session.durationMs - 1000))
        _session.update { it?.copy(positionMs = target) }
        command { it.seek(target) }
    }

    fun seekBy(deltaMs: Long) {
        seekTo((_session.value?.positionMs ?: return) + deltaMs)
    }

    fun setVolume(volume: Float) {
        _session.update { it?.copy(volume = volume) }
        command { it.setVolume(volume) }
    }

    /** Stops playback on the TV and ends the cast. */
    fun stop() {
        loadJob?.cancel()
        detach() ?: return
        // after a load that is still running, on the same worker
        scope.launch { release(stopTv = true) }
    }

    private fun command(action: (RemotePlayer) -> Unit) {
        scope.launch {
            val remote = player ?: return@launch
            runCatching { action(remote) }.onFailure { Log.w(TAG, "command failed: ${it.message}") }
        }
    }

    /** Ends the cast [current] after an error or once the TV stopped; runs on the worker. */
    private fun end(current: Int) {
        if (generation != current) return
        detach()
        release(stopTv = false)
    }

    /** Ends the session for the UI right away; the network part follows in [release]. */
    private fun detach(): Session? {
        generation++
        pollJob?.cancel()
        val session = _session.value ?: return null
        _session.value = null
        // seeking the phone to the end would start its autoplay
        if (session.state != RemoteState.ENDED) _stopped.tryEmit(session.videoId to session.positionMs)
        return session
    }

    // runs on the worker
    private fun release(stopTv: Boolean) {
        // a new cast started meanwhile and takes over the connection
        if (_session.value != null) return
        player?.let { remote ->
            if (stopTv) runCatching { remote.stop() }
            remote.close()
        }
        player = null
        playerDeviceId = null
        stream?.close()
        stream = null
        server?.close()
        server = null
        segments = emptyList()
    }
}
