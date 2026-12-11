package com.github.libretube.receivers

import android.Manifest
import android.app.Notification
import android.app.PendingIntent.FLAG_UPDATE_CURRENT
import android.content.BroadcastReceiver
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
import com.github.libretube.constants.IntentData
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.extensions.TAG
import com.github.libretube.helpers.ImageHelper
import com.github.libretube.helpers.LiveStreamReminder
import com.github.libretube.helpers.LiveStreamReminders
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.ui.activities.MainActivity
import com.github.libretube.ui.dialogs.ShareDialog.Companion.YOUTUBE_FRONTEND_URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * Runs the checks of the "notify me when it starts" reminders, on the alarms set by
 * [LiveStreamReminders], and sets those alarms again after a reboot or an app update.
 *
 * YouTube doesn't serve a stream before it starts, so extracting it fails until then. Once it
 * loads, it is either live, or a premiere or a stream that already ended: both are announced.
 */
class LiveStreamReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        PreferenceHelper.initialize(context.applicationContext)
        when (intent.action) {
            ACTION_CHECK -> {
                val videoId = intent.getStringExtra(VIDEO_ID) ?: return
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        // stay well within the time Android gives a broadcast receiver
                        withTimeoutOrNull(CHECK_TIMEOUT_MILLIS) {
                            check(context.applicationContext, videoId)
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                LiveStreamReminders.rescheduleAll(context.applicationContext)
        }
    }

    private suspend fun check(context: Context, videoId: String) {
        // the reminder was cancelled
        val reminder = LiveStreamReminders.get(videoId) ?: return

        // set the next check first, so a check that gets cut off doesn't end the reminder
        val next = LiveStreamReminders.nextCheckTime(System.currentTimeMillis(), reminder.scheduledStart)
        if (next == null) {
            Log.d(TAG(), "Stream didn't start in time, giving up")
            LiveStreamReminders.forget(videoId)
            return
        }
        LiveStreamReminders.scheduleCheck(context, videoId, next)

        val streamType = getStreamType(videoId) ?: return
        LiveStreamReminders.remove(context, videoId)
        notifyStarted(
            context,
            reminder,
            isLive = streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM
        )
    }

    /** The stream's type once it has started, or null while it can't be loaded yet. */
    private suspend fun getStreamType(videoId: String): StreamType? = try {
        // interruptible, so the check's timeout can stop a hanging request
        runInterruptible(Dispatchers.IO) {
            StreamInfo.getInfo("$YOUTUBE_FRONTEND_URL/watch?v=$videoId").streamType
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // not started yet, or no connection: try again at the next check
        null
    }

    private suspend fun notifyStarted(context: Context, reminder: LiveStreamReminder, isLive: Boolean) {
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val intent = Intent(context, MainActivity::class.java)
            .setFlags(INTENT_FLAGS)
            .putExtra(IntentData.videoId, reminder.videoId)
        val notificationId = reminder.videoId.hashCode()
        val pendingIntent = PendingIntentCompat
            .getActivity(context, notificationId, intent, FLAG_UPDATE_CURRENT, false)

        val titleRes = if (isLive) R.string.livestream_started else R.string.stream_now_available
        // same rule as the new streams notifications for loading thumbnails
        val thumbnail = if (PreferenceHelper.getBoolean(PreferenceKeys.DATA_SAVER_MODE, false)) {
            ImageHelper.getImage(context, reminder.thumbnail)
        } else {
            null
        }

        val builder = NotificationCompat.Builder(context, LIVESTREAM_CHANNEL_NAME)
            .setSmallIcon(R.drawable.ic_launcher_lockscreen)
            .setContentTitle(context.getString(titleRes, reminder.uploaderName.orEmpty()))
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
        NotificationManagerCompat.from(context)
            .notify(NOTIFICATION_TAG, notificationId, builder.build())
    }

    companion object {
        const val ACTION_CHECK = "com.github.libretube.LIVESTREAM_REMINDER_CHECK"
        const val VIDEO_ID = "videoId"
        private const val CHECK_TIMEOUT_MILLIS = 25_000L
        private const val NOTIFICATION_TAG = "livestream"
        private const val INTENT_FLAGS = Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
    }
}
