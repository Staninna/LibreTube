package com.github.libretube.services

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import androidx.annotation.CallSuper
import androidx.annotation.OptIn
import androidx.core.app.ServiceCompat
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.os.postDelayed
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.github.libretube.R
import com.github.libretube.api.JsonHelper
import com.github.libretube.api.obj.Segment
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.constants.IntentData
import com.github.libretube.enums.PlayerCommand
import com.github.libretube.enums.PlayerEvent
import com.github.libretube.enums.SbSkipOptions
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.parcelableExtra
import com.github.libretube.extensions.toID
import com.github.libretube.extensions.toastFromMainThread
import com.github.libretube.extensions.updateParameters
import com.github.libretube.helpers.BackgroundHelper
import com.github.libretube.helpers.PlayerHelper
import com.github.libretube.helpers.PlayerHelper.getCurrentSegment
import com.github.libretube.helpers.WatchPositionHelper
import com.github.libretube.parcelable.PlayerData
import com.github.libretube.player.WaitingMediaSource
import com.github.libretube.ui.activities.MainActivity
import com.github.libretube.util.DefaultTrackSelectorWithAudioQualitySupport
import com.github.libretube.util.NowPlayingNotification
import com.github.libretube.util.PlayingQueue
import com.github.libretube.util.PlayingQueueMode
import com.github.libretube.util.QueueStore
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@UnstableApi
abstract class AbstractPlayerService : MediaLibraryService(), MediaLibrarySession.Callback {
    private var mediaLibrarySession: MediaLibrarySession? = null
    var exoPlayer: ExoPlayer? = null

    private var notificationProvider: NowPlayingNotification? = null
    var trackSelector: DefaultTrackSelector? = null

    lateinit var videoId: String

    var isTransitioning = false
        internal set

    val handler = Handler(Looper.getMainLooper())

    // SponsorBlock Segment data
    private var sponsorBlockAutoSkip = true
    protected val sponsorBlockConfig = PlayerHelper.getSponsorBlockCategories()
    private var sponsorBlockSegments = listOf<Segment>()
    private val segmentCheck = Runnable { checkForSegments() }

    /**
     * Whether the service should automatically play the next video after the current video finished.
     *
     * If set to `false`, the player UI views have to handle autoplay themselves.
     */
    protected var shouldHandleAutoplay = true

    /**
     * Saves the watch position at a fixed interval while a video is playing, so that the progress
     * isn't lost when the app is killed or crashes.
     */
    private val watchPositionSaver = object : Runnable {
        override fun run() {
            saveWatchPosition()
            handler.postDelayed(this, WatchPositionHelper.saveIntervalMs)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            super.onIsPlayingChanged(isPlaying)

            // Start or pause watch position timer
            handler.removeCallbacks(watchPositionSaver)
            if (isPlaying) {
                handler.postDelayed(watchPositionSaver, WatchPositionHelper.saveIntervalMs)
            } else {
                saveWatchPosition()
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            super.onPositionDiscontinuity(oldPosition, newPosition, reason)

            // save the new position right away when seeking, e.g. when skipping ahead
            if (reason == Player.DISCONTINUITY_REASON_SEEK) saveWatchPosition()
        }

        override fun onPlayerError(error: PlaybackException) = onPlaybackError(error)

        override fun onPlaybackStateChanged(playbackState: Int) {
            super.onPlaybackStateChanged(playbackState)

            when (playbackState) {
                Player.STATE_ENDED -> {
                    saveWatchPosition()
                }

                Player.STATE_READY -> {
                    isTransitioning = false
                }
            }
        }
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle
    ): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            START_SERVICE_ACTION -> startSession(args)

            STOP_SERVICE_ACTION -> {
                onDestroy()
            }

            RUN_PLAYER_COMMAND_ACTION -> {
                runPlayerCommand(args)
            }

            RELOAD_VIDEO_ACTION -> {
                if (::videoId.isInitialized) {
                    navigateVideo(videoId)
                }
            }
        }

        return super.onCustomCommand(session, controller, customCommand, args)
    }

    protected fun startSession(args: Bundle) {
        PlayingQueue.queueMode =
            if (isOfflinePlayer) PlayingQueueMode.OFFLINE else PlayingQueueMode.ONLINE

        CoroutineScope(Dispatchers.IO).launch {
            onServiceCreated(args)
            withContext(Dispatchers.Main) {
                updateNotification()
            }

            if (::videoId.isInitialized) startPlayback()
        }
    }

    /**
     * fork: the play button in the phone's media controls, or on a headset, after the app was
     * closed. Gives the saved video; the system then hands it to [resumeSavedQueue].
     */
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        // also called when play is pressed while a video is still loading, there is nothing to resume then
        if (isOfflinePlayer || ::videoId.isInitialized) {
            return Futures.immediateFailedFuture(UnsupportedOperationException())
        }

        val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        CoroutineScope(Dispatchers.IO).launch {
            val point = QueueStore.resumePoint()
            if (point == null) {
                result.setException(UnsupportedOperationException())
                return@launch
            }
            val metadata = MediaMetadata.Builder()
                .setTitle(point.item.title)
                .setArtist(point.item.uploaderName)
                .setArtworkUri(point.item.thumbnail?.toUri())
                .setDurationMs(point.item.duration?.times(1000))
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .build()
            val item = MediaItem.Builder().setMediaId(RESUME_MEDIA_ID).setMediaMetadata(metadata).build()
            result.set(MediaSession.MediaItemsWithStartPosition(listOf(item), 0, point.positionMs))
        }
        return result
    }

    /** fork: starts the saved queue in the background. [item] shows until the video is loaded. */
    private fun resumeSavedQueue(item: MediaItem, positionMs: Long) {
        exoPlayer?.setMediaSource(
            WaitingMediaSource(item, item.mediaMetadata.durationMs ?: 0L),
            positionMs
        )
        CoroutineScope(Dispatchers.Main).launch {
            val point = QueueStore.resumePoint() ?: return@launch onDestroy()
            val args = bundleOf(
                IntentData.playerData to PlayerData(
                    videoId = point.videoId,
                    keepQueue = true,
                    timestamp = point.positionMs / 1000,
                    isOffline = point.queue.isOffline
                ),
                IntentData.audioOnly to true
            )
            if (!point.queue.isOffline) return@launch startSession(args)

            // downloads have a player of their own, this one only leads there
            BackgroundHelper.startMediaService(
                applicationContext, OfflinePlayerService::class.java, args
            ) { offlinePlayer ->
                handler.postDelayed(HAND_OVER_DELAY_MS) {
                    offlinePlayer.release()
                    onDestroy()
                }
            }
        }
    }

    /** fork: the online player tries to bring the video back instead */
    protected open fun onPlaybackError(error: PlaybackException) {
        // show a toast on errors
        toastFromMainThread(error.localizedMessage.orEmpty())
    }

    open fun runPlayerCommand(args: Bundle) {
        when {
            args.containsKey(PlayerCommand.SKIP_SILENCE.name) -> exoPlayer?.skipSilenceEnabled =
                args.getBoolean(PlayerCommand.SKIP_SILENCE.name)

            args.containsKey(PlayerCommand.SET_VIDEO_TRACK_TYPE_DISABLED.name) -> trackSelector?.updateParameters {
                setTrackTypeDisabled(
                    C.TRACK_TYPE_VIDEO,
                    args.getBoolean(PlayerCommand.SET_VIDEO_TRACK_TYPE_DISABLED.name)
                )
            }

            args.containsKey(PlayerCommand.SET_AUDIO_ROLE_FLAGS.name) -> {
                trackSelector?.updateParameters {
                    setPreferredAudioRoleFlags(args.getInt(PlayerCommand.SET_AUDIO_ROLE_FLAGS.name))
                }
            }

            args.containsKey(PlayerCommand.SET_AUDIO_LANGUAGE.name) -> {
                trackSelector?.updateParameters {
                    setPreferredAudioLanguage(args.getString(PlayerCommand.SET_AUDIO_LANGUAGE.name))
                }
            }

            args.containsKey(PlayerCommand.SET_RESOLUTION.name) -> {
                trackSelector?.updateParameters {
                    val resolution = args.getInt(PlayerCommand.SET_RESOLUTION.name)
                    setMinVideoSize(Int.MIN_VALUE, resolution)
                    setMaxVideoSize(Int.MAX_VALUE, resolution)
                }
            }

            args.containsKey(PlayerCommand.SET_CAPTION_TRACK.name) -> {
                val exoPlayer = exoPlayer ?: return

                val captionId = args.getString(PlayerCommand.SET_CAPTION_TRACK.name)
                val caption =
                    PlayerHelper.getCaptionTracks(exoPlayer).firstOrNull { it.id == captionId }

                trackSelector?.updateParameters {
                    val enableCaptions = caption != null

                    if (enableCaptions) {
                        setPreferredTextRoleFlags(caption.roleFlags)
                        setPreferredTextLanguage(caption.language)
                    }

                    setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enableCaptions)
                }
            }

            args.containsKey(PlayerCommand.PLAY_VIDEO_BY_ID.name) -> {
                navigateVideo(args.getString(PlayerCommand.PLAY_VIDEO_BY_ID.name) ?: return)
            }

            args.containsKey(PlayerCommand.PLAY_NEXT_VIDEO.name) -> {
                playNextVideo()
            }

            args.containsKey(PlayerCommand.TOGGLE_AUDIO_ONLY_MODE.name) -> {
                isAudioOnlyPlayer = args.getBoolean(PlayerCommand.TOGGLE_AUDIO_ONLY_MODE.name)
                trackSelector?.updateParameters {
                    setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, isAudioOnlyPlayer)
                }
                updateNotification()
            }

            args.containsKey(PlayerCommand.SET_SB_AUTO_SKIP_ENABLED.name) -> {
                sponsorBlockAutoSkip = args.getBoolean(PlayerCommand.SET_SB_AUTO_SKIP_ENABLED.name)
            }

            args.containsKey(PlayerCommand.SET_AUTOPLAY_COUNTDOWN_ENABLED.name) -> {
                shouldHandleAutoplay =
                    !args.getBoolean(PlayerCommand.SET_AUTOPLAY_COUNTDOWN_ENABLED.name)
            }
        }
    }

    /**
     * Plays the next video.
     *
     * If a video ID is explicitly given, it is played next,
     * otherwise a queued video (which includes playlists) is chosen.
     *
     * If no video is queued and autoplay is enabled, a related video is used.
     */
    fun playNextVideo(videoId: String? = null, relatedStreams: List<StreamItem>? = null) {
        if (PlayingQueue.repeatMode == Player.REPEAT_MODE_ONE) {
            exoPlayer?.seekTo(0)
            return
        }

        if (!shouldHandleAutoplay) {
            return
        }

        val nextVideo = videoId ?: PlayingQueue.getNext()
        ?: relatedStreams?.firstOrNull { !it.isLive }?.url?.toID()
            ?.takeIf { PlayerHelper.autoPlayEnabled && PlayerHelper.relatedStreamsEnabled }
        ?: return

        navigateVideo(nextVideo)
    }

    /**
     * Clear the currently playing video and start playing the new provided [videoId]
     *
     * If overriding, clearing old data must be done BEFORE calling [super.navigateVideo()]!
     */
    @CallSuper
    open fun navigateVideo(videoId: String) {
        // save the position of the previous video before its media item is removed
        saveWatchPosition()

        // fork: taking the old video away below looks like its end, which must not play the next one
        isTransitioning = true
        sponsorBlockSegments = emptyList()
        // Clear any exceptions we manually set
        sessions.forEach { it.setPlaybackException(null) }
        // Clearing media items and then calling prepare() will force the player into IDLE state and
        // lift its internal error state (e.g "Source error") if there's any
        exoPlayer?.clearMediaItems()
        exoPlayer?.prepare()

        this.videoId = videoId

        CoroutineScope(Dispatchers.IO).launch {
            startPlayback()
        }
    }

    protected fun setSponsorBlockSegments(segments: List<Segment>) {
        sponsorBlockSegments = segments
        if (!PlayerHelper.sponsorBlockEnabled) return

        val segmentsBundle = Bundle().apply {
            putString(
                IntentData.segments,
                // JSON-encode as work-around for https://github.com/androidx/media/issues/564
                JsonHelper.json.encodeToString(segments)
            )
        }
        sessions.forEach {
            it.broadcastCustomCommand(onSponsorBlockSegmentsLoadedCommand, segmentsBundle)
        }

        checkForSegments()
    }

    /**
     * Check for SponsorBlock segments. This method automatically schedules itself to repeat every
     * 100ms using [handler], so it's not needed to schedule it manually.
     */
    private fun checkForSegments() {
        // fork: only one check at a time, also after a second video
        handler.removeCallbacks(segmentCheck)
        handler.postDelayed(segmentCheck, 100)

        val (currentSegment, sbSkipOption) = exoPlayer?.getCurrentSegment(
            sponsorBlockSegments,
            sponsorBlockConfig
        ) ?: return

        if (sbSkipOption in arrayOf(
                SbSkipOptions.AUTOMATIC,
                SbSkipOptions.AUTOMATIC_ONCE
            ) && sponsorBlockAutoSkip
        ) {
            exoPlayer?.seekTo(currentSegment.segmentStartAndEnd.second.toLong() * 1000)
            currentSegment.skipped = true

            if (PlayerHelper.sponsorBlockNotifications) toastFromMainThread(R.string.segment_skipped)
        }
    }

    private fun handlePlayerAction(event: PlayerEvent) {
        if (PlayerHelper.handlePlayerAction(exoPlayer ?: return, event)) return

        when (event) {
            PlayerEvent.Next -> {
                navigateVideo(PlayingQueue.getNext() ?: return)
            }

            PlayerEvent.Prev -> {
                navigateVideo(PlayingQueue.getPrev() ?: return)
            }

            PlayerEvent.Stop -> {
                onDestroy()
            }

            else -> Unit
        }
    }

    /**
     * Trigger a notification update with an updated PendingIntent.
     */
    private fun updateNotification() {
        val notificationIntent = Intent(this, getIntentActivity()).apply {
            putExtra(IntentData.maximizePlayer, true)
            putExtra(IntentData.offlinePlayer, isOfflinePlayer)
            putExtra(IntentData.audioOnly, isAudioOnlyPlayer)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        notificationProvider?.notificationIntent = notificationIntent
        triggerNotificationUpdate()
    }

    abstract val isOfflinePlayer: Boolean
    var isAudioOnlyPlayer: Boolean = false

    val watchPositionsEnabled
        get() =
            (PlayerHelper.watchPositionsAudio && isAudioOnlyPlayer) || (PlayerHelper.watchPositionsVideo && !isAudioOnlyPlayer)

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaLibrarySession

    override fun onCreate() {
        super.onCreate()

        notificationProvider = NowPlayingNotification(this)
        setMediaNotificationProvider(notificationProvider!!)

        createPlayerAndMediaSession()
    }

    open fun getIntentActivity(): Class<*> = MainActivity::class.java

    abstract suspend fun onServiceCreated(args: Bundle)

    override fun onConnectAsync(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): ListenableFuture<MediaSession.ConnectionResult> {
        // fork: the system has to find the service to resume it, which opens it to every app
        if (controller.packageName != packageName && !controller.isTrusted) {
            return Futures.immediateFuture(MediaSession.ConnectionResult.reject())
        }

        val defaults = MediaSession.ConnectionResult
            .AcceptedResultBuilder(session, controller)
            .build()

        val mediaNotificationSessionCommands =
            defaults.availableSessionCommands.buildUpon()
                .also { builder ->
                    builder.addSessionCommands(
                        listOf(
                            startServiceCommand,
                            runPlayerActionCommand,
                            stopServiceCommand,
                            reloadVideoActionCommand
                        )
                    )
                }
                .build()

        val playerCommands = defaults.availablePlayerCommands.buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .build()
        return Futures.immediateFuture(MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            .setAvailableSessionCommands(mediaNotificationSessionCommands)
            .setAvailablePlayerCommands(playerCommands)
            .build())
    }

    @OptIn(UnstableApi::class)
    private fun createPlayerAndMediaSession() {
        val trackSelector = DefaultTrackSelectorWithAudioQualitySupport(this)
        this.trackSelector = trackSelector

        val player = PlayerHelper.createPlayer(this, trackSelector)
        // prevent android from putting LibreTube to sleep when locked
        player.setWakeMode(if (isOfflinePlayer) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
        player.addListener(playerListener)
        this.exoPlayer = player

        val forwardingPlayer = MediaSessionForwarder(player)

        // it's possible that this is called twice at the same time:
        // if the user rotates the screen while the initial media library session is still in creation
        // this results in a race condition which service is the first one to create a `MediaLibrarySession`
        // the other one will just crash
        try {
            mediaLibrarySession = MediaLibrarySession.Builder(this, forwardingPlayer, this)
                .setId(this.javaClass.name)
                .build()
        } catch (e: Exception) {
            Log.e(TAG(), "failed to start media library session because it already exists")
            e.printStackTrace()
            onDestroy()
        }
    }

    /**
     * Load the stream source and start the playback.
     *
     * This function should base its actions on the videoId variable.
     */
    @CallSuper
    open suspend fun startPlayback() {
        isTransitioning = true

        sessions.forEach {
            it.broadcastCustomCommand(
                onNavigateVideoActionCallbackCommand,
                Bundle().apply { putString(IntentData.videoId, videoId) }
            )
        }
    }

    /**
     * Save the current watch position.
     *
     * @param blocking wait until the position has been written, see [WatchPositionHelper.save]
     */
    private fun saveWatchPosition(blocking: Boolean = false) {
        if (isTransitioning || !watchPositionsEnabled || !::videoId.isInitialized) return

        exoPlayer?.let { WatchPositionHelper.save(it, videoId, blocking) }
    }

    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: Intent
    ): Boolean {
        val event: KeyEvent = intent.parcelableExtra(Intent.EXTRA_KEY_EVENT) ?: return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                handlePlayerAction(PlayerEvent.Next)
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                handlePlayerAction(PlayerEvent.Prev)
                return true
            }

            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                handlePlayerAction(PlayerEvent.Rewind)
            }

            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                handlePlayerAction(PlayerEvent.Forward)
            }

            KeyEvent.KEYCODE_MEDIA_STOP -> {
                handlePlayerAction(PlayerEvent.Stop)
            }
        }

        return super.onMediaButtonEvent(session, controllerInfo, intent)
    }

    // on media3@1.11, calling `onDestroy` more than once causes a
    // java.lang.IllegalStateException: State is 'DESTROYED' and cannot be moved to `CREATED`
    // , so a lock is used to make sure `super.onDestroy()` is exactly called once.
    private var isDestroyed = false

    // fork: opened again right after it closed. Without a binder BackgroundHelper tries again
    // shortly after, and then gets a new service
    override fun onBind(intent: Intent?): IBinder? =
        if (isDestroyed) null else super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        if (isDestroyed) START_NOT_STICKY else super.onStartCommand(intent, flags, startId)

    override fun onDestroy() {
        if (isDestroyed) return
        // save the position before anything is released - the process might be killed right
        // after the service is destroyed (e.g. when the app is swiped away from the recent apps)
        handler.removeCallbacks(watchPositionSaver)
        saveWatchPosition(blocking = true)

        super.onDestroy()
        isDestroyed = true

        // wait for a short time before killing the mediaSession
        // as the playerController must be released before we finish the session
        // otherwise there would be a
        // java.lang.SecurityException: Session rejected the connection request.
        // because there can't be two active playerControllers at the same time.
        handler.postDelayed(50) {
            notificationProvider = null

            handler.removeCallbacksAndMessages(null)

            runCatching {
                exoPlayer?.stop()
                exoPlayer?.release()
            }

            kotlin.runCatching {
                mediaLibrarySession?.release()
                mediaLibrarySession = null
            }

            // fork: the other player may already have started with a queue of its own
            if (isOfflinePlayer == (PlayingQueue.queueMode == PlayingQueueMode.OFFLINE)) {
                QueueStore.saveNow()
                PlayingQueue.clear()
                QueueStore.onPlayerClosed()
            }

            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Stop the service when app is removed from the task manager.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        onDestroy()
    }

    /**
     * [Player] wrapper that handles seeking actions (next/previous) itself instead of using the
     * default [Player] implementation
     */
    inner class MediaSessionForwarder(player: Player) : ForwardingPlayer(player) {
        override fun hasNextMediaItem(): Boolean {
            return PlayingQueue.hasNext()
        }

        override fun hasPreviousMediaItem(): Boolean {
            return PlayingQueue.hasPrev()
        }

        override fun seekToPrevious() {
            handlePlayerAction(PlayerEvent.Prev)
        }

        override fun seekToNext() {
            handlePlayerAction(PlayerEvent.Next)
        }

        // fork: only used by the system for the item of `onPlaybackResumption`
        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) = resume(mediaItem, startPositionMs)
        override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) = resume(mediaItem, 0L)
        override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) =
            resume(mediaItems.firstOrNull(), 0L)

        override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) =
            resume(mediaItems.firstOrNull(), startPositionMs)

        private fun resume(item: MediaItem?, positionMs: Long) {
            if (item?.mediaId == RESUME_MEDIA_ID) resumeSavedQueue(item, positionMs.coerceAtLeast(0L))
        }

        override fun getAvailableCommands(): Player.Commands {
            return super.getAvailableCommands().buildUpon()
                .addAll(COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_NEXT)
                .build()
        }

        override fun isCommandAvailable(command: Int): Boolean {
            if (command == COMMAND_SEEK_TO_NEXT || command == COMMAND_SEEK_TO_PREVIOUS) return true

            return super.isCommandAvailable(command)
        }
    }

    companion object {
        private const val START_SERVICE_ACTION = "start_service_action"
        private const val STOP_SERVICE_ACTION = "stop_service_action"
        private const val RUN_PLAYER_COMMAND_ACTION = "run_player_command_action"
        private const val RELOAD_VIDEO_ACTION = "reload_video_action"
        const val ON_NAVIGATE_VIDEO_ACTION_CALLBACK = "on_navigate_video_action_callback"
        const val ON_SPONSORBLOCK_SEGMENTS_LOADED_CALLBACK =
            "on_sponsorblock_segments_loaded_callback"

        val startServiceCommand = SessionCommand(START_SERVICE_ACTION, Bundle.EMPTY)
        val stopServiceCommand = SessionCommand(STOP_SERVICE_ACTION, Bundle.EMPTY)
        val runPlayerActionCommand = SessionCommand(RUN_PLAYER_COMMAND_ACTION, Bundle.EMPTY)
        val reloadVideoActionCommand = SessionCommand(RELOAD_VIDEO_ACTION, Bundle.EMPTY)
        val onNavigateVideoActionCallbackCommand = SessionCommand(
            ON_NAVIGATE_VIDEO_ACTION_CALLBACK,
            Bundle.EMPTY
        )

        private const val RESUME_MEDIA_ID = "resume_saved_queue" // fork
        private const val HAND_OVER_DELAY_MS = 2_000L

        // fork: tells the open player what it is waiting for
        const val ON_PLAYER_NOTICE_CALLBACK = "on_player_notice_callback"
        val onPlayerNoticeCommand = SessionCommand(ON_PLAYER_NOTICE_CALLBACK, Bundle.EMPTY)

        val onSponsorBlockSegmentsLoadedCommand = SessionCommand(
            ON_SPONSORBLOCK_SEGMENTS_LOADED_CALLBACK,
            Bundle.EMPTY
        )
    }
}
