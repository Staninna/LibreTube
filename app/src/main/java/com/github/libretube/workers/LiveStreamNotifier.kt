package com.github.libretube.workers

import android.Manifest
import android.app.Notification
import android.app.PendingIntent.FLAG_UPDATE_CURRENT
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import com.github.libretube.LibreTubeApp.Companion.LIVESTREAM_CHANNEL_NAME
import com.github.libretube.R
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.constants.IntentData
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.toID
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.ui.activities.MainActivity
import com.github.libretube.ui.dialogs.ShareDialog.Companion.YOUTUBE_FRONTEND_URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import java.util.concurrent.TimeUnit

/**
 * Notifies once when a livestream of a subscribed channel has started.
 *
 * The feed only says that a stream is a livestream (no duration) and when it was scheduled to
 * start, not whether it is live right now: a scheduled stream can start late or not at all, and a
 * past stream keeps looking live in the stored feed. So every recent livestream in the feed is
 * looked up once per check until it is live, and each one is announced only once.
 */
class LiveStreamNotifier(private val context: Context) {
    private val notificationManager = NotificationManagerCompat.from(context)

    suspend fun notifyStartedLiveStreams(feed: List<StreamItem>, getImage: suspend (String?) -> Bitmap?) {
        // a comma separated string, not a string set: a settings import restores sets as strings
        val notified = PreferenceHelper.getString(PreferenceKeys.NOTIFIED_LIVESTREAMS, "")
            .split(",").filter { it.isNotEmpty() }.toSet()
        val candidates = findCandidates(
            feed = feed,
            nowMillis = System.currentTimeMillis(),
            alreadyNotified = notified,
            ignoredChannels = PreferenceHelper.getIgnorableNotificationChannels().toSet()
        )

        val nowLive = coroutineScope {
            candidates.map { stream ->
                async(Dispatchers.IO) { stream.takeIf { isLiveNow(it.url!!.toID()) } }
            }.awaitAll().filterNotNull()
        }

        // forget streams that are too old to be checked again, so the set stays small
        val recentIds = recentLiveStreams(feed, System.currentTimeMillis()).map { it.url!!.toID() }
        val stillRelevant = notified.intersect(recentIds.toSet()) + nowLive.map { it.url!!.toID() }
        PreferenceHelper.putString(PreferenceKeys.NOTIFIED_LIVESTREAMS, stillRelevant.joinToString(","))

        if (nowLive.isEmpty() || !canPostNotifications()) return
        Log.d(TAG(), "Create notifications for ${nowLive.size} started livestreams")
        nowLive.forEach { notifyLiveStream(it, getImage(it.thumbnail)) }
    }

    private suspend fun isLiveNow(videoId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val info = StreamInfo.getInfo("$YOUTUBE_FRONTEND_URL/watch?v=$videoId")
            info.streamType == StreamType.LIVE_STREAM || info.streamType == StreamType.AUDIO_LIVE_STREAM
        } catch (e: Exception) {
            // upcoming streams that haven't started yet can't be extracted
            false
        }
    }

    private fun canPostNotifications() = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS
    ) == PackageManager.PERMISSION_GRANTED

    private fun notifyLiveStream(stream: StreamItem, thumbnail: Bitmap?) {
        val videoId = stream.url!!.toID()
        val intent = Intent(context, MainActivity::class.java)
            .setFlags(INTENT_FLAGS)
            .putExtra(IntentData.videoId, videoId)
        val pendingIntent = PendingIntentCompat
            .getActivity(context, videoId.hashCode(), intent, FLAG_UPDATE_CURRENT, false)

        val builder = NotificationCompat.Builder(context, LIVESTREAM_CHANNEL_NAME)
            .setSmallIcon(R.drawable.ic_launcher_lockscreen)
            .setContentTitle(context.getString(R.string.livestream_started, stream.uploaderName))
            .setContentText(stream.title)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(Notification.CATEGORY_SOCIAL)
            .setAutoCancel(true)
            .setLargeIcon(thumbnail)
            .setShowWhen(true)
        if (thumbnail != null) {
            builder.setStyle(
                NotificationCompat.BigPictureStyle()
                    .bigPicture(thumbnail)
                    .bigLargeIcon(null as Bitmap?)
            )
        }

        @Suppress("MissingPermission") // checked in canPostNotifications
        notificationManager.notify(NOTIFICATION_TAG, videoId.hashCode(), builder.build())
    }

    companion object {
        private const val NOTIFICATION_TAG = "livestream"
        private const val INTENT_FLAGS = Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK

        /** How long after its scheduled (or first seen) start a stream is still checked. */
        val CHECK_WINDOW_MILLIS = TimeUnit.HOURS.toMillis(12)

        /** Upper bound on stream lookups per check, so a busy feed doesn't cause a burst. */
        const val MAX_CHECKS_PER_RUN = 15

        val isEnabled
            get() = PreferenceHelper.getBoolean(PreferenceKeys.LIVESTREAM_NOTIFICATIONS, false)

        /** Livestreams in the feed whose start time has passed within the check window. */
        fun recentLiveStreams(feed: List<StreamItem>, nowMillis: Long) = feed.filter {
            it.url != null && it.isLive && it.uploaded in (nowMillis - CHECK_WINDOW_MILLIS)..nowMillis
        }

        /** The livestreams that may have started and have not been announced yet, newest first. */
        fun findCandidates(
            feed: List<StreamItem>,
            nowMillis: Long,
            alreadyNotified: Set<String>,
            ignoredChannels: Set<String>
        ): List<StreamItem> = recentLiveStreams(feed, nowMillis)
            .filter { it.url!!.toID() !in alreadyNotified }
            .filter { it.uploaderUrl?.toID() !in ignoredChannels }
            .distinctBy { it.url!!.toID() }
            .sortedByDescending { it.uploaded }
            .take(MAX_CHECKS_PER_RUN)
    }
}
