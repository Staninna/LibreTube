package com.github.libretube.services

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent.FLAG_CANCEL_CURRENT
import android.app.PendingIntent.FLAG_UPDATE_CURRENT
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.util.SparseBooleanArray
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.Builder
import androidx.core.app.PendingIntentCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.getSystemService
import androidx.core.util.contains
import androidx.core.util.keyIterator
import androidx.core.util.set
import androidx.core.util.valueIterator
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.github.libretube.LibreTubeApp.Companion.DOWNLOAD_CHANNEL_NAME
import com.github.libretube.R
import com.github.libretube.api.MediaServiceRepository
import com.github.libretube.api.obj.PipedStream
import com.github.libretube.api.obj.Streams
import com.github.libretube.constants.IntentData
import com.github.libretube.db.DatabaseHolder.Database
import com.github.libretube.db.obj.Download
import com.github.libretube.db.obj.DownloadChapter
import com.github.libretube.db.obj.DownloadItem
import com.github.libretube.enums.FileType
import com.github.libretube.enums.NotificationId
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.formatAsFileSize
import com.github.libretube.extensions.parcelableExtra
import com.github.libretube.extensions.toLocalDate
import com.github.libretube.extensions.toastFromMainDispatcher
import com.github.libretube.extensions.toastFromMainThread
import com.github.libretube.helpers.DownloadHelper
import com.github.libretube.helpers.DownloadHelper.getNotificationId
import com.github.libretube.helpers.ImageHelper
import com.github.libretube.helpers.NetworkHelper
import com.github.libretube.helpers.PlayerHelper
import com.github.libretube.helpers.ProxyHelper
import com.github.libretube.obj.DownloadStatus
import com.github.libretube.parcelable.DownloadData
import com.github.libretube.receivers.NotificationReceiver
import com.github.libretube.receivers.NotificationReceiver.Companion.ACTION_DOWNLOAD_PAUSE
import com.github.libretube.receivers.NotificationReceiver.Companion.ACTION_DOWNLOAD_RESUME
import com.github.libretube.receivers.NotificationReceiver.Companion.ACTION_DOWNLOAD_STOP
import com.github.libretube.repo.DownloadProgressResult
import com.github.libretube.repo.DownloadProvider
import com.github.libretube.repo.RawByteStreamDownloadProvider
import com.github.libretube.repo.SabrDownloadProvider
import com.github.libretube.ui.activities.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.buffer
import okio.sink
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.fileSize
import kotlin.io.path.notExists

/**
 * Download service with custom implementation of downloading using [HttpURLConnection].
 */
class DownloadService : LifecycleService() {
    private val binder = LocalBinder()
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val coroutineContext = dispatcher + SupervisorJob()

    private lateinit var notificationManager: NotificationManager
    private lateinit var summaryNotificationBuilder: Builder

    /**
     * Maps all currently running downloads to `true`, and all paused or stopped downloads to `false`.
     */
    private val downloadQueue = SparseBooleanArray()
    private val _downloadFlow = MutableSharedFlow<Pair<Int, DownloadStatus>>()
    val downloadFlow: SharedFlow<Pair<Int, DownloadStatus>> = _downloadFlow

    /**
     * Cache that contains all the already-loaded video info.
     */
    private val cachedStreamsInfo: MutableMap<String, Streams> = mutableMapOf()

    override fun onCreate() {
        super.onCreate()
        IS_DOWNLOAD_RUNNING = true
        notifyForeground()
        getSystemService<ConnectivityManager>()?.registerDefaultNetworkCallback(networkCallback)
        sendBroadcast(Intent(ACTION_SERVICE_STARTED))
    }

    private val waitList = DownloadWaitList() // fork
    private val refusedDownloads = ConcurrentHashMap.newKeySet<Int>()
    private val activeJobs = ConcurrentHashMap.newKeySet<Int>()
    private val videosBeingAdded = AtomicInteger()
    private var retryJob: Job? = null

    /**
     * Listen for network changes and pause the download if the network connection becomes metered
     *
     * fork: registered once, and what it paused goes on when the unmetered connection is back.
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val change = waitList.onConnection(
                network,
                metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            )
            when (change) {
                DownloadWaitList.Change.CARRY_ON -> if (waitList.hasWaiting()) resumeWaiting()
                DownloadWaitList.Change.STOP_RUNNING -> stopRunningForWifi()
                DownloadWaitList.Change.NONE -> Unit
            }
        }
    }

    private fun stopRunningForWifi() {
        for (id in downloadQueue.keyIterator().asSequence().toList()) {
            // what is in line would start on mobile data as soon as there is a free slot
            if (!downloadQueue[id] && !waitList.isInLine(id)) continue
            waitList.waitForConnection(id)
            downloadQueue[id] = false
        }
        updateSummary()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val downloadId = intent?.getIntExtra("id", -1)
        when (intent?.action) {
            ACTION_DOWNLOAD_RESUME -> resume(downloadId!!)
            ACTION_DOWNLOAD_PAUSE -> pause(downloadId!!)
            ACTION_DOWNLOAD_STOP -> stop(downloadId!!)
            ACTION_RESUME_ALL -> resumeAll()
        }

        val downloadData = intent?.parcelableExtra<DownloadData>(IntentData.downloadData)
            ?: return START_NOT_STICKY
        val videoId = downloadData.videoId

        videosBeingAdded.incrementAndGet()
        lifecycleScope.launch(coroutineContext) {
            try {
                val streams = loadStreamsInfo(videoId) ?: return@launch

                storeVideoMetadata(videoId, streams)

                val downloadItems = streams.toDownloadItems(downloadData)
                for (downloadItem in downloadItems) {
                    start(downloadItem)
                }
            } finally {
                // fork: the service has to stay until the downloads are in the queue, and no longer
                videosBeingAdded.decrementAndGet()
                stopServiceIfDone()
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun loadStreamsInfo(videoId: String): Streams? =
        fetchStreamsInfo(videoId)
            .onFailure { toastFromMainDispatcher(it.localizedMessage.orEmpty()) }
            .getOrNull()

    private suspend fun fetchStreamsInfo(videoId: String): Result<Streams> {
        cachedStreamsInfo[videoId]?.let { return Result.success(it) }

        val streams = try {
            withContext(Dispatchers.IO) {
                MediaServiceRepository.instance.getStreams(videoId)
            }
        } catch (e: Exception) {
            Log.e(TAG(), e.stackTraceToString())
            return Result.failure(e)
        }

        cachedStreamsInfo[videoId] = streams
        return Result.success(streams)
    }

    private suspend fun storeVideoMetadata(videoId: String, streams: Streams) {
        val thumbnailTargetPath = getDownloadPath(DownloadHelper.THUMBNAIL_DIR, videoId)

        val download = Download(
            videoId,
            streams.title,
            streams.description,
            streams.uploader,
            streams.duration,
            streams.uploadTimestamp?.toLocalDate(),
            thumbnailTargetPath,
            streams.uploaderUrl,
            streams.views,
            streams.likes,
            streams.dislikes,
        )
        Database.downloadDao().insertDownload(download)

        for (chapter in streams.chapters) {
            val downloadChapter = DownloadChapter(
                videoId = videoId,
                name = chapter.title,
                start = chapter.start,
                thumbnailUrl = chapter.image
            )
            Database.downloadDao().insertDownloadChapter(downloadChapter)
        }

        // asynchronously load the remaining metadata
        // this allows the main thread to already start the actual download items (i.e. video/audio)
        // while the thumbnail and SponsorBlock segments are loaded in the background
        coroutineScope {
            launch(Dispatchers.IO) {
                downloadExtraVideoMetadata(videoId, streams.thumbnailUrl, thumbnailTargetPath)
            }
        }
    }

    /**
     * Download the thumbnail and SponsorBlock segments for the given [videoId].
     */
    private suspend fun downloadExtraVideoMetadata(
        videoId: String,
        thumbnailUrl: String,
        thumbnailTargetPath: Path
    ) {
        coroutineScope {
            launch {
                val segmentData = try {
                    val categories = PlayerHelper.getSponsorBlockCategories()
                    MediaServiceRepository.instance.getSegments(videoId, categories.map { it.key })
                } catch (e: Exception) {
                    Log.e(TAG(), "failed to download SponsorBlock segments for $videoId")
                    Log.e(TAG(), e.stackTraceToString())
                    return@launch
                }

                Database.downloadDao().insertSponsorBlockSegments(
                    segmentData.segments.map { it.toDownloadSegment(videoId) }
                )
            }

            launch {
                try {
                    ImageHelper.downloadImage(
                        this@DownloadService,
                        thumbnailUrl,
                        thumbnailTargetPath
                    )
                } catch (e: Exception) {
                    Log.e(TAG(), "failed to download image $thumbnailUrl")
                    Log.e(TAG(), e.stackTraceToString())
                }
            }
        }
    }

    /**
     * Download file and emit [DownloadStatus] to the collectors of [downloadFlow]
     * and notification.
     */
    @SuppressLint("UnsafeOptInUsageError")
    private suspend fun selectFormatAndDownloadFile(item: DownloadItem) {
        // fork: resumed so soon after a pause that the old job still runs: it may go on by itself,
        // two jobs writing to the same file would break it
        while (!activeJobs.add(item.id)) delay(100)
        try {
            // paused again in the meantime
            val isWanted = waitList.isInLine(item.id)
            downloadQueue[item.id] = isWanted
            if (item.isFinished) onDownloadEnded(item, true, getNotificationBuilder(item))
            else if (isWanted) selectFormatAndDownload(item)
        } finally {
            activeJobs.remove(item.id)
        }
        stopServiceIfDone()
    }

    /** fork: the download can't even start, because the video or the chosen format didn't load. */
    private suspend fun onStartFailed(item: DownloadItem, error: Throwable?) {
        val noConnection = generateSequence(error) { it.cause }.take(8).any { it is IOException }
        if (noConnection) {
            waitForConnection(item)
        } else {
            toastFromMainDispatcher(error?.localizedMessage ?: getString(R.string.unknown_error))
            onRefused(item)
        }
        onDownloadEnded(item, false, getNotificationBuilder(item))
        startNextEnqueueDownload()
    }

    @SuppressLint("UnsafeOptInUsageError")
    private suspend fun selectFormatAndDownload(item: DownloadItem) {
        val streams = fetchStreamsInfo(item.videoId).getOrElse { return onStartFailed(item, it) }
        if (item.type == FileType.SUBTITLE) {
            // subtitles are always plain files and don't use SABR
            val subtitle = streams.subtitles.firstOrNull { it.code == item.language }
                ?: return onStartFailed(item, null)
            downloadFile(item, RawByteStreamDownloadProvider(subtitle.url!!.toHttpUrl()))
        } else {
            val selectedStream = selectMatchingStream(streams, item)
                ?: return onStartFailed(item, null)
            if (selectedStream.url?.startsWith("http") == true) {
                downloadFile(item, RawByteStreamDownloadProvider(selectedStream.url!!.toHttpUrl()))
            } else {
                val sabrDownloader = SabrDownloadProvider(item, streams, selectedStream)
                downloadFile(item, sabrDownloader)
            }
        }
    }

    /**
     * Starts and progresses until the download is canceled or finished.
     *
     * You should probably not call this directly, call [selectFormatAndDownloadFile].
     */
    private suspend fun downloadFile(
        item: DownloadItem,
        downloadProvider: DownloadProvider,
    ) {
        downloadQueue[item.id] = true
        val notificationBuilder = getNotificationBuilder(item)
        setResumeNotification(notificationBuilder, item)

        // the file is gone after a backup restore (media is excluded): start it again from zero
        if (item.path.notExists()) {
            item.path.parent.createDirectories()
            item.path.createFile()
            item.currentDownloadPositionMillis = null
        }

        val sink = item.path.sink(StandardOpenOption.APPEND).buffer()
        var totalRead = item.path.fileSize()
        var numberOfTries = 0
        var isComplete = false
        var chunksRead = 0
        while (downloadQueue[item.id] && !item.isFinished) {
            try {
                when (val result = downloadProvider.downloadNextChunk(item, sink)) {
                    DownloadProgressResult.DownloadComplete -> {
                        setPauseNotification(notificationBuilder, item, true)
                        _downloadFlow.emit(item.id to DownloadStatus.Completed)
                        isComplete = true
                        break
                    }
                    DownloadProgressResult.Failed -> {
                        if (numberOfTries < RETRY_DELAYS.size) {
                            // try to download segment again after a short delay
                            delay(RETRY_DELAYS[numberOfTries])
                            numberOfTries++
                        } else {
                            onRefused(item)
                            break
                        }
                    }
                    is DownloadProgressResult.Progressed -> {
                        numberOfTries = 0
                        // fork: this link works, so a later refusal may ask for a new one again
                        if (++chunksRead == CHUNKS_OF_WORKING_LINK) refusedDownloads.remove(item.id)
                        totalRead += result.bytes
                        _downloadFlow.emit(
                            item.id to DownloadStatus.Progress(
                                result.bytes,
                                totalRead,
                                item.downloadSize
                            )
                        )
                        updateNotification(notificationBuilder, item, totalRead.toInt())
                    }
                }
            } catch (_: CancellationException) {
                break
            } catch (e: IOException) {
                // fork: no connection, or one that broke off
                Log.e(this@DownloadService::class.java.name, e.stackTraceToString())
                when {
                    e.message.orEmpty().contains("ENOSPC") -> {
                        toastFromMainThread("${getString(R.string.download)}: ${e.message}")
                        waitList.hold(item.id)
                        break
                    }

                    numberOfTries < RETRY_DELAYS.size && NetworkHelper.isNetworkAvailable(this) -> {
                        delay(RETRY_DELAYS[numberOfTries])
                        numberOfTries++
                    }

                    else -> {
                        waitForConnection(item)
                        break
                    }
                }
            } catch (e: Exception) {
                toastFromMainThread("${getString(R.string.download)}: ${e.message}")
                Log.e(this@DownloadService::class.java.name, e.stackTraceToString())
                _downloadFlow.emit(item.id to DownloadStatus.Error(e.message.toString(), e))
                onRefused(item)
                break
            }
        }

        withContext(Dispatchers.IO) {
            runCatching { sink.flush() } // fork: the disk may be full
            runCatching { sink.close() }
        }

        // fork: the slot is free again
        onDownloadEnded(item, isComplete || item.isFinished, notificationBuilder)

        // start the next download if there are any remaining ones enqueued
        startNextEnqueueDownload()

        // if no new download was enqueued (i.e. there's no paused/stopped download left),
        // look if any downloads are still running, and if not, stop the service
        stopServiceIfDone()
    }

    private suspend fun startNextEnqueueDownload() {
        for (id in downloadQueue.keyIterator().asSequence().toList()) {
            if (downloadQueue[id] || !waitList.isInLine(id)) continue

            val dbItem = Database.downloadDao().findDownloadItemById(id)
            if (dbItem != null && !dbItem.isFinished) {
                startInFreeSlot(id)
                return
            }
            // finished or deleted meanwhile
            downloadQueue.delete(id)
        }
    }

    private suspend fun onDownloadEnded(item: DownloadItem, isFinished: Boolean, notification: Builder) {
        if (isFinished) {
            downloadQueue.delete(item.id)
            waitList.release(item.id)
            refusedDownloads.remove(item.id)
            return
        }

        // stopping a download deletes it, together with its notification
        val isDeleted = Database.downloadDao().findDownloadItemById(item.id) == null
        if (isDeleted || !downloadQueue.contains(item.id)) return
        downloadQueue[item.id] = false

        if (waitList.isWaiting(item.id)) {
            setWaitingNotification(notification, item)
            _downloadFlow.emit(item.id to DownloadStatus.Waiting)
        } else {
            setPauseNotification(notification, item, false)
            _downloadFlow.emit(item.id to DownloadStatus.Paused)
        }
    }

    /**
     * fork: the connection is gone. The download goes on by itself once there is Wi-Fi, with fresh
     * stream links, as the old ones expire.
     */
    private fun waitForConnection(item: DownloadItem) {
        cachedStreamsInfo.remove(item.videoId)
        waitList.waitForConnection(item.id)
        updateSummary()
        retryWaitingLater()
    }

    /** fork: YouTube doesn't give the file. That can be an expired link, so ask for a new one once. */
    private fun onRefused(item: DownloadItem) {
        cachedStreamsInfo.remove(item.videoId)
        // the first time it stays in line, and starts again with the new link
        if (!refusedDownloads.add(item.id)) waitList.hold(item.id)
    }

    /**
     * fork: Wi-Fi that stays up while the internet behind it fails gives no sign when that works
     * again, so try now and then.
     */
    private fun retryWaitingLater() {
        if (retryJob?.isActive == true) return
        retryJob = lifecycleScope.launch {
            while (waitList.hasWaiting()) {
                delay(WAITING_RETRY_INTERVAL)
                val isOnWifi = NetworkHelper.isNetworkAvailable(this@DownloadService) &&
                    !NetworkHelper.isNetworkMetered(this@DownloadService)
                if (isOnWifi) resumeWaiting()
            }
        }
    }

    /** fork: puts what waited for a connection back in line, and starts what there is place for. */
    private fun resumeWaiting() {
        for (id in waitList.waiting()) {
            waitList.release(id)
            downloadQueue[id] = false
        }
        updateSummary()
        lifecycleScope.launch(coroutineContext) {
            while (mayStartNewDownload()) {
                val running = downloadQueue.valueIterator().asSequence().count { it }
                startNextEnqueueDownload()
                if (downloadQueue.valueIterator().asSequence().count { it } == running) break
            }
            stopServiceIfDone()
        }
    }

    private fun startInFreeSlot(id: Int) {
        // set right away, so that it doesn't get started twice
        downloadQueue[id] = true
        updateSummary()
        lifecycleScope.launch(coroutineContext) {
            val item = Database.downloadDao().findDownloadItemById(id)
            if (item != null) {
                selectFormatAndDownloadFile(item)
            } else {
                downloadQueue.delete(id)
                stopServiceIfDone()
            }
        }
    }

    /** fork: says it when nothing is downloading, but something still waits. */
    private fun updateSummary() {
        val isRunning = downloadQueue.valueIterator().asSequence().any { it }
        val title = if (!isRunning && waitList.hasWaiting()) R.string.download_waiting else R.string.downloading
        notificationManager.notify(
            NotificationId.DOWNLOAD_IN_PROGRESS.id,
            summaryNotificationBuilder.setContentTitle(getString(title)).build()
        )
    }

    private fun setWaitingNotification(notificationBuilder: Builder, item: DownloadItem) {
        notificationBuilder
            .setProgress(0, 0, false)
            .setSmallIcon(R.drawable.ic_pause)
            .setContentText(getString(R.string.download_waiting))
            .setOngoing(true)
            .clearActions()
            .addAction(getResumeAction(item.id))
            .addAction(getPauseAction(item.id))
            .addAction(getStopAction(item.id))
        notificationManager.notify(item.getNotificationId(), notificationBuilder.build())
    }

    private fun updateNotification(
        notificationBuilder: Builder,
        item: DownloadItem,
        totalRead: Int
    ) {
        notificationBuilder
            .setContentText(
                totalRead.formatAsFileSize() + " / " +
                        item.downloadSize.formatAsFileSize()
            )
            .setProgress(
                item.downloadSize.toInt(),
                totalRead,
                false
            )
        notificationManager.notify(
            item.getNotificationId(),
            notificationBuilder.build()
        )
    }

    /**
     * Returns true if the current amount of downloads is still less than the maximum amount of
     * concurrent downloads.
     */
    private fun mayStartNewDownload(): Boolean {
        val downloadCount = downloadQueue.valueIterator().asSequence().count { it }
        return downloadCount < DownloadHelper.MAX_CONCURRENT_DOWNLOADS
    }

    /**
     * Initiate download [Job] using [DownloadItem] by creating file according to [FileType]
     * for the requested file.
     */
    private fun start(item: DownloadItem) {
        item.path = when (item.type) {
            FileType.AUDIO -> getDownloadPath(DownloadHelper.AUDIO_DIR, item.fileName)
            FileType.VIDEO -> getDownloadPath(DownloadHelper.VIDEO_DIR, item.fileName)
            FileType.SUBTITLE -> getDownloadPath(DownloadHelper.SUBTITLE_DIR, item.fileName)
        }.apply { deleteIfExists() }.createFile()

        videosBeingAdded.incrementAndGet() // fork: until the download is in the queue
        lifecycleScope.launch(coroutineContext) {
            try {
                item.id = Database.downloadDao().insertDownloadItem(item).toInt()
            } finally {
                videosBeingAdded.decrementAndGet()
            }

            if (mayStartNewDownload()) {
                selectFormatAndDownloadFile(item)
            } else {
                // fork: in line for a free slot, which is not the same as paused by the user
                downloadQueue[item.id] = false
                _downloadFlow.emit(item.id to DownloadStatus.Paused)
            }
        }
    }

    /**
     * Resume download which may have been paused.
     */
    fun resume(id: Int) {
        // If file is already downloading then avoid new download job.
        if (downloadQueue[id]) return

        if (!mayStartNewDownload()) {
            toastFromMainThread(getString(R.string.concurrent_downloads_limit_reached))
            lifecycleScope.launch(coroutineContext) {
                _downloadFlow.emit(id to DownloadStatus.Paused)
            }
            return
        }

        // fork: the user wants it now, also on mobile data
        waitList.release(id)
        refusedDownloads.remove(id)
        startInFreeSlot(id)
    }

    /**
     * Pause downloading job for given [id]. If no downloads are active, stop the service.
     */
    fun pause(id: Int) {
        val wasWaiting = waitList.isWaiting(id)
        waitList.hold(id) // fork: it doesn't go on by itself
        downloadQueue[id] = false

        lifecycleScope.launch(coroutineContext) {
            _downloadFlow.emit(id to DownloadStatus.Paused)
            // a running one shows that it's paused when its job ends
            if (wasWaiting) Database.downloadDao().findDownloadItemById(id)?.let {
                setPauseNotification(getNotificationBuilder(it), it, false)
            }
            stopServiceIfDone()
        }
    }

    /**
     * Resume all downloads: Queue them all, then fill empty slots.
     */
    private fun resumeAll() {
        lifecycleScope.launch(coroutineContext) {
            val incompleteItems = withContext(Dispatchers.IO) {
                Database.downloadDao().getAll()
                    .flatMap { it.downloadItems }
                    .filter { !it.isFinished }
            }

            incompleteItems.forEach {
                if (!downloadQueue.contains(it.id)) {
                    downloadQueue.put(it.id, false)
                }
                waitList.release(it.id) // fork
                refusedDownloads.remove(it.id)
            }

            val current = downloadQueue.valueIterator().asSequence().count { it }
            val slotsToFill = DownloadHelper.MAX_CONCURRENT_DOWNLOADS - current

            if (slotsToFill > 0) {
                val candidates = incompleteItems.filter { !downloadQueue[it.id] }
                    .take(slotsToFill)

                candidates.forEach { item -> startInFreeSlot(item.id) }
            }
            stopServiceIfDone()
        }
    }

    /**
     * Stop downloading job for given [id]. If no downloads are active, stop the service.
     */
    private fun stop(id: Int) = lifecycleScope.launch(coroutineContext) {
        downloadQueue.delete(id)
        waitList.release(id)
        _downloadFlow.emit(id to DownloadStatus.Stopped)

        Database.downloadDao().findDownloadItemById(id)?.let { item ->
            notificationManager.cancel(item.getNotificationId())
            Database.downloadDao().deleteDownloadItemById(id)
        }
        stopServiceIfDone()
    }

    /**
     * Stop service if no downloads are active
     */
    private fun stopServiceIfDone() {
        val isRunning = downloadQueue.valueIterator().asSequence().any { it }
        // fork: Android doesn't let the service start again from the background, so it stays while
        // something waits for a connection
        val isAdding = videosBeingAdded.get() > 0
        // the job of a paused download still has to say that it stopped
        if (!isRunning && !waitList.hasWaiting() && !isAdding && activeJobs.isEmpty()) {
            stopService()
        }
    }

    private fun stopService() {
        ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_DETACH)
        sendBroadcast(Intent(ACTION_SERVICE_STOPPED))
        stopSelf()
    }

    private fun selectMatchingStream(streams: Streams, item: DownloadItem): PipedStream? {
        val stream = when (item.type) {
            FileType.AUDIO -> streams.audioStreams
            FileType.VIDEO -> streams.videoStreams
            FileType.SUBTITLE -> null
        }
        return stream?.find {
            it.format == item.format && it.quality == item.quality && it.audioTrackLocale == item.language
        }
    }

    /**
     * Check whether the file downloading or not.
     */
    fun isDownloading(id: Int): Boolean {
        return downloadQueue[id]
    }

    private fun notifyForeground() {
        notificationManager = getSystemService()!!

        summaryNotificationBuilder = Builder(this, DOWNLOAD_CHANNEL_NAME)
            .setSmallIcon(R.drawable.ic_launcher_lockscreen)
            .setContentTitle(getString(R.string.downloading))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setGroup(DOWNLOAD_NOTIFICATION_GROUP)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setGroupSummary(true)

        ServiceCompat.startForeground(
            this, NotificationId.DOWNLOAD_IN_PROGRESS.id, summaryNotificationBuilder.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
        )
    }

    private fun getNotificationBuilder(item: DownloadItem): Builder {
        val intent = Intent(this@DownloadService, MainActivity::class.java)
            .putExtra(IntentData.OPEN_DOWNLOADS, true)
        val activityIntent = PendingIntentCompat
            .getActivity(this@DownloadService, 0, intent, FLAG_CANCEL_CURRENT, false)

        return Builder(this, DOWNLOAD_CHANNEL_NAME)
            .setContentTitle("[${item.type}] ${item.fileName}")
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setContentIntent(activityIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            .setGroup(DOWNLOAD_NOTIFICATION_GROUP)
    }

    private fun setResumeNotification(
        notificationBuilder: Builder,
        item: DownloadItem
    ) {
        notificationBuilder
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setWhen(System.currentTimeMillis())
            .setOngoing(true)
            .clearActions()
            .addAction(getPauseAction(item.id))
            .addAction(getStopAction(item.id))

        notificationManager.notify(item.getNotificationId(), notificationBuilder.build())
    }

    private fun setPauseNotification(
        notificationBuilder: Builder,
        item: DownloadItem,
        isCompleted: Boolean = false
    ) {
        notificationBuilder
            .setProgress(0, 0, false)
            .setOngoing(false)
            .clearActions()

        if (isCompleted) {
            notificationBuilder
                .setSmallIcon(R.drawable.ic_done)
                .setContentText(getString(R.string.download_completed))
        } else {
            notificationBuilder
                .setSmallIcon(R.drawable.ic_pause)
                .setContentText(getString(R.string.download_paused))
                .addAction(getResumeAction(item.id))
                .addAction(getStopAction(item.id))
        }
        notificationManager.notify(item.getNotificationId(), notificationBuilder.build())
    }

    private fun getResumeAction(id: Int): NotificationCompat.Action {
        val intent = Intent(this, NotificationReceiver::class.java)
            .setAction(ACTION_DOWNLOAD_RESUME)
            .putExtra("id", id)

        return NotificationCompat.Action.Builder(
            R.drawable.ic_play,
            getString(R.string.resume),
            PendingIntentCompat.getBroadcast(this, id, intent, FLAG_UPDATE_CURRENT, false)
        ).build()
    }

    private fun getPauseAction(id: Int): NotificationCompat.Action {
        val intent = Intent(this, NotificationReceiver::class.java)
            .setAction(ACTION_DOWNLOAD_PAUSE)
            .putExtra("id", id)

        return NotificationCompat.Action.Builder(
            R.drawable.ic_pause,
            getString(R.string.pause),
            PendingIntentCompat.getBroadcast(this, id, intent, FLAG_UPDATE_CURRENT, false)
        ).build()
    }

    private fun getStopAction(id: Int): NotificationCompat.Action {
        val intent = Intent(this, NotificationReceiver::class.java).apply {
            action = ACTION_DOWNLOAD_STOP
            putExtra("id", id)
        }

        // the request code must differ from the one of the pause/resume action
        val requestCode = Int.MAX_VALUE / 2 - id
        return NotificationCompat.Action.Builder(
            R.drawable.ic_stop,
            getString(R.string.stop),
            PendingIntentCompat.getBroadcast(this, requestCode, intent, FLAG_UPDATE_CURRENT, false)
        ).build()
    }

    /**
     * Get a [Path] from the corresponding download directory and the file name
     */
    private fun getDownloadPath(directory: String, fileName: String): Path {
        return DownloadHelper.getDownloadDir(this, directory) / fileName
    }

    /**
     * fork: Android gives downloads in the background six hours a day. What isn't done by then is
     * paused, and not stopping in time would crash the app.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val ids = downloadQueue.keyIterator().asSequence().toList()
        ids.forEach {
            waitList.hold(it)
            downloadQueue[it] = false
        }
        lifecycleScope.launch(Dispatchers.IO) {
            ids.mapNotNull { Database.downloadDao().findDownloadItemById(it) }
                .filter { !it.isFinished }
                .forEach { setPauseNotification(getNotificationBuilder(it), it, false) }
            // now, Android gives it only a few seconds
            withContext(Dispatchers.Main) { stopService() }
        }
    }

    override fun onDestroy() {
        getSystemService<ConnectivityManager>()?.unregisterNetworkCallback(networkCallback)
        downloadQueue.clear()
        IS_DOWNLOAD_RUNNING = false
        sendBroadcast(Intent(ACTION_SERVICE_STOPPED))
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        intent.getIntArrayExtra("ids")?.forEach { resume(it) }
        return binder
    }

    inner class LocalBinder : Binder() {
        fun getService(): DownloadService = this@DownloadService
    }

    companion object {
        private const val DOWNLOAD_NOTIFICATION_GROUP = "download_notification_group"
        const val ACTION_SERVICE_STARTED =
            "com.github.libretube.services.DownloadService.ACTION_SERVICE_STARTED"
        const val ACTION_SERVICE_STOPPED =
            "com.github.libretube.services.DownloadService.ACTION_SERVICE_STOPPED"
        const val ACTION_RESUME_ALL =
            "com.github.libretube.services.DownloadService.ACTION_RESUME_ALL"

        // fork: how long to wait before each next try, when the connection or YouTube fails
        private val RETRY_DELAYS = listOf(200L, 1_000L, 3_000L, 10_000L, 30_000L)
        private const val WAITING_RETRY_INTERVAL = 5 * 60_000L
        private const val CHUNKS_OF_WORKING_LINK = 20
        var IS_DOWNLOAD_RUNNING = false
    }
}