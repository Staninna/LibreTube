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
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.github.libretube.LibreTubeApp.Companion.LIVESTREAM_CHANNEL_NAME
import com.github.libretube.R
import com.github.libretube.constants.IntentData
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.extensions.TAG
import com.github.libretube.helpers.ImageHelper
import com.github.libretube.helpers.LiveStreamReminder
import com.github.libretube.helpers.LiveStreamReminders
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.ui.activities.MainActivity
import com.github.libretube.ui.dialogs.ShareDialog.Companion.YOUTUBE_FRONTEND_URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * Checks whether a stream the user set a reminder for has started, and notifies once it has.
 *
 * YouTube doesn't serve a stream before it starts, so extracting it fails until then. Once it
 * loads, it is either live, or a premiere or a stream that already ended: both are announced.
 */
class LiveStreamReminderWorker(appContext: Context, parameters: WorkerParameters) :
    CoroutineWorker(appContext, parameters) {

    override suspend fun doWork(): Result {
        PreferenceHelper.initialize(applicationContext)
        val videoId = inputData.getString(VIDEO_ID) ?: return Result.success()
        // the reminder was cancelled
        val reminder = LiveStreamReminders.get(videoId) ?: return Result.success()

        val streamType = getStreamType(videoId)
        if (streamType != null) {
            LiveStreamReminders.forget(videoId)
            notifyStarted(reminder, isLive = streamType == StreamType.LIVE_STREAM ||
                    streamType == StreamType.AUDIO_LIVE_STREAM)
            return Result.success()
        }

        val delay = LiveStreamReminders.nextCheckDelay(System.currentTimeMillis(), reminder.scheduledStart)
        if (delay == null) {
            Log.d(TAG(), "Stream didn't start in time, giving up")
            LiveStreamReminders.forget(videoId)
        } else {
            LiveStreamReminders.scheduleNextCheck(applicationContext, videoId, delay)
        }
        return Result.success()
    }

    /** The stream's type once it has started, or null while it can't be loaded yet. */
    private suspend fun getStreamType(videoId: String): StreamType? = withContext(Dispatchers.IO) {
        try {
            StreamInfo.getInfo("$YOUTUBE_FRONTEND_URL/watch?v=$videoId").streamType
        } catch (e: Exception) {
            // not started yet, or no connection: try again at the next check
            null
        }
    }

    private suspend fun notifyStarted(reminder: LiveStreamReminder, isLive: Boolean) {
        if (ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val intent = Intent(applicationContext, MainActivity::class.java)
            .setFlags(INTENT_FLAGS)
            .putExtra(IntentData.videoId, reminder.videoId)
        val notificationId = reminder.videoId.hashCode()
        val pendingIntent = PendingIntentCompat
            .getActivity(applicationContext, notificationId, intent, FLAG_UPDATE_CURRENT, false)

        val titleRes = if (isLive) R.string.livestream_started else R.string.stream_now_available
        // same rule as the new streams notifications for loading thumbnails
        val thumbnail = if (PreferenceHelper.getBoolean(PreferenceKeys.DATA_SAVER_MODE, false)) {
            ImageHelper.getImage(applicationContext, reminder.thumbnail)
        } else {
            null
        }

        val builder = NotificationCompat.Builder(applicationContext, LIVESTREAM_CHANNEL_NAME)
            .setSmallIcon(R.drawable.ic_launcher_lockscreen)
            .setContentTitle(applicationContext.getString(titleRes, reminder.uploaderName.orEmpty()))
            .setContentText(reminder.title)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(Notification.CATEGORY_REMINDER)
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

        @Suppress("MissingPermission") // checked above
        NotificationManagerCompat.from(applicationContext)
            .notify(NOTIFICATION_TAG, notificationId, builder.build())
    }

    companion object {
        const val VIDEO_ID = "videoId"
        private const val NOTIFICATION_TAG = "livestream"
        private const val INTENT_FLAGS = Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
    }
}
