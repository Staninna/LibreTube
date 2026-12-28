package com.github.libretube.util

import android.util.AtomicFile
import android.util.Log
import androidx.core.util.readText
import androidx.core.util.writeText
import androidx.lifecycle.MutableLiveData
import com.github.libretube.LibreTubeApp
import com.github.libretube.api.JsonHelper
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.db.DatabaseHelper
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.toID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

/** The [PlayingQueue] as it was when the app was last open. */
@Serializable
data class SavedQueue(
    val items: List<StreamItem>,
    val currentId: String,
    val isOffline: Boolean
) {
    private val currentIndex get() = items.indexOfFirst { it.url?.toID() == currentId }
    val current get() = items.getOrNull(currentIndex)
    val next get() = items.getOrNull(currentIndex + 1)

    fun countAfter(item: StreamItem) = items.size - 1 - items.indexOf(item)
}

/** Where to go on: [item] of [queue], from [positionMs]. */
data class ResumePoint(val queue: SavedQueue, val item: StreamItem, val positionMs: Long) {
    val videoId get() = item.url.orEmpty().toID()
}

/**
 * fork: keeps the playing queue on the phone, so that it is still there after the app was closed.
 *
 * This is a file and not a table in the app's database on purpose. A new table needs the next
 * number of the database version, and the original app takes that same number for its own next
 * change. After a sync the two would have the same number with a different content, and the
 * database wouldn't open. The queue is only ever read and written as a whole, so it needs no table.
 *
 * The file goes into the backup with everything else in the files folder.
 */
object QueueStore {
    private const val SAVE_DELAY_MS = 1_000L

    private val file by lazy { AtomicFile(File(LibreTubeApp.instance.filesDir, "playing_queue.json")) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saveJob: Job? = null
    private var lastSaved: SavedQueue? = null

    /** Says when a player started or closed, for the card on the home screen. */
    val changes = MutableLiveData(Unit)

    fun onPlayerClosed() = changes.postValue(Unit)

    /** Called for each change of the queue. A playlist adds hundreds at once, so wait for the rest. */
    fun onQueueChanged() {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(SAVE_DELAY_MS)
            saveNow()
            changes.postValue(Unit)
        }
    }

    /** An empty queue is what a closed player leaves behind, so that never replaces the saved one. */
    @Synchronized
    fun saveNow() {
        val currentId = PlayingQueue.getCurrent()?.url?.toID() ?: return
        val items = PlayingQueue.getStreams().ifEmpty { return }
        val queue = SavedQueue(
            // the description can be longer than all the rest together
            items = items.map { it.copy(shortDescription = null) },
            currentId = currentId,
            isOffline = PlayingQueue.queueMode == PlayingQueueMode.OFFLINE
        )
        if (queue == lastSaved) return

        try {
            file.writeText(JsonHelper.json.encodeToString(queue))
            lastSaved = queue
        } catch (e: Exception) {
            Log.e(TAG(), "failed to save the queue", e)
        }
    }

    @Synchronized
    private fun load(): SavedQueue? = lastSaved ?: try {
        JsonHelper.json.decodeFromString<SavedQueue>(file.readText()).also { lastSaved = it }
    } catch (e: Exception) {
        null // there is none yet
    }

    /** The video that was playing, or the next one when that was watched to its end. */
    suspend fun resumePoint(): ResumePoint? = withContext(Dispatchers.IO) {
        val queue = load() ?: return@withContext null
        val current = queue.current ?: return@withContext null

        val position = DatabaseHelper.getWatchPosition(queue.currentId) ?: 0L
        if (!DatabaseHelper.isVideoWatched(position, current.duration)) {
            return@withContext ResumePoint(queue, current, position)
        }

        val next = queue.next ?: return@withContext null
        ResumePoint(queue, next, DatabaseHelper.getWatchPosition(next.url.orEmpty().toID()) ?: 0L)
    }

    /** Fills the [PlayingQueue] again when [videoId] is started from the saved queue. */
    suspend fun restore(videoId: String) = withContext(Dispatchers.IO) {
        val items = load()?.items.orEmpty()
        val current = items.firstOrNull { it.url?.toID() == videoId } ?: return@withContext
        PlayingQueue.setStreams(items)
        PlayingQueue.updateCurrent(current)
    }
}
