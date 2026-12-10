package com.github.libretube.helpers

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Player
import com.github.libretube.api.obj.WatchHistoryEntryMetadata
import com.github.libretube.db.DatabaseHelper
import com.github.libretube.enums.SyncServerType
import com.github.libretube.extensions.TAG
import com.github.libretube.repo.UserDataRepositoryHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

/**
 * Persists the playback position of videos.
 *
 * Every call to [save] replaces the pending position of that video, and the pending positions
 * are written one after the other. This way an older position can never overwrite a newer one,
 * no matter in which order the background writes happen to run.
 */
object WatchPositionHelper {
    /**
     * How often the position is saved while a video is playing, if the positions are stored on
     * this device. This is the most playback that can be lost if the app is killed or crashes.
     */
    private const val LOCAL_SAVE_INTERVAL_MS = 1_000L

    /**
     * How often the position is saved while a video is playing, if the positions are stored on
     * a sync server. Every save is a network request, so they're sent less often.
     */
    private const val REMOTE_SAVE_INTERVAL_MS = 10_000L

    /**
     * How long closing the player may wait for the last position to be written.
     */
    private const val FINAL_SAVE_TIMEOUT_MS = 2_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val pendingPositions = ConcurrentHashMap<String, WatchHistoryEntryMetadata>()

    /**
     * The time between two saves while a video is playing.
     */
    val saveIntervalMs: Long
        get() = if (UserDataRepositoryHelper.syncServerType == SyncServerType.LIBRETUBE) {
            REMOTE_SAVE_INTERVAL_MS
        } else {
            LOCAL_SAVE_INTERVAL_MS
        }

    /**
     * Save the current position of the [player] for [videoId].
     *
     * Must be called on the player's thread.
     *
     * @param blocking wait (up to [FINAL_SAVE_TIMEOUT_MS]) until the position has been written,
     * to be used when the player is about to be released and the process might be killed
     * right after.
     */
    fun save(player: Player, videoId: String, blocking: Boolean = false) {
        val metadata = createMetadata(player, videoId) ?: return
        pendingPositions[videoId] = metadata

        if (blocking) {
            runBlocking {
                withTimeoutOrNull(FINAL_SAVE_TIMEOUT_MS) { writePendingPositions() }
            }
        } else {
            scope.launch { writePendingPositions() }
        }
    }

    private fun createMetadata(player: Player, videoId: String): WatchHistoryEntryMetadata? {
        val position = player.currentPosition
        val duration = player.duration

        if (duration == C.TIME_UNSET || position == C.TIME_UNSET || position <= 0L) return null

        return WatchHistoryEntryMetadata(
            videoId = videoId,
            finished = DatabaseHelper.isVideoWatched(position, duration / 1000),
            addedDate = Clock.System.now().toEpochMilliseconds(),
            positionMillis = position
        )
    }

    private suspend fun writePendingPositions() = writeMutex.withLock {
        for (videoId in pendingPositions.keys.toList()) {
            val metadata = pendingPositions.remove(videoId) ?: continue

            try {
                UserDataRepositoryHelper.userDataRepository.updateWatchHistoryEntry(metadata)
            } catch (e: Exception) {
                Log.e(TAG(), e.toString())
                // keep the position for the next attempt, unless a newer one is already waiting
                pendingPositions.putIfAbsent(videoId, metadata)
            }
        }
    }
}
