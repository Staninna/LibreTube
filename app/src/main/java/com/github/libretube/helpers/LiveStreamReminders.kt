package com.github.libretube.helpers

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.github.libretube.api.JsonHelper
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.extensions.toID
import com.github.libretube.workers.LiveStreamReminderWorker
import kotlinx.serialization.Serializable
import java.util.concurrent.TimeUnit

/**
 * An upcoming stream the user asked to be notified about when it starts.
 */
@Serializable
data class LiveStreamReminder(
    val videoId: String,
    val title: String? = null,
    val uploaderName: String? = null,
    val thumbnail: String? = null,
    /** When the stream is scheduled to start, in epoch millis. */
    val scheduledStart: Long
)

/**
 * Stores the per-stream "notify me when it starts" reminders and schedules their checks.
 *
 * Reminders live in the preferences, so they come back with a backup restore; the scheduled
 * checks are recreated from them on every app start ([rescheduleAll]).
 */
object LiveStreamReminders {
    /** How often a stream is checked once its scheduled start has passed. */
    val POLL_INTERVAL_MILLIS = TimeUnit.MINUTES.toMillis(5)

    /** How long after its scheduled start a stream that hasn't begun is given up on. */
    val GIVE_UP_AFTER_MILLIS = TimeUnit.HOURS.toMillis(12)

    private fun workName(videoId: String) = "livestream_reminder_$videoId"

    fun getAll(): List<LiveStreamReminder> {
        val stored = PreferenceHelper.getString(PreferenceKeys.LIVESTREAM_REMINDERS, "")
        if (stored.isBlank()) return emptyList()
        return runCatching {
            JsonHelper.json.decodeFromString<List<LiveStreamReminder>>(stored)
        }.getOrDefault(emptyList())
    }

    private fun save(reminders: List<LiveStreamReminder>) {
        PreferenceHelper.putString(
            PreferenceKeys.LIVESTREAM_REMINDERS,
            JsonHelper.json.encodeToString(reminders)
        )
    }

    fun get(videoId: String) = getAll().find { it.videoId == videoId }

    fun has(videoId: String) = get(videoId) != null

    fun add(context: Context, stream: StreamItem) {
        val reminder = LiveStreamReminder(
            videoId = stream.url!!.toID(),
            title = stream.title,
            uploaderName = stream.uploaderName,
            thumbnail = stream.thumbnail,
            scheduledStart = stream.uploaded
        )
        save(getAll().filter { it.videoId != reminder.videoId } + reminder)
        scheduleCheck(context, reminder.videoId, delayUntil(reminder.scheduledStart), ExistingWorkPolicy.REPLACE)
    }

    fun remove(context: Context, videoId: String) {
        save(getAll().filter { it.videoId != videoId })
        WorkManager.getInstance(context).cancelUniqueWork(workName(videoId))
    }

    /** Forget a reminder from inside its own check, without cancelling the running check. */
    fun forget(videoId: String) {
        save(getAll().filter { it.videoId != videoId })
    }

    /**
     * Makes sure every stored reminder has a scheduled check, e.g. after a backup restore, and
     * drops the ones that are too old to still start.
     */
    fun rescheduleAll(context: Context) {
        val now = System.currentTimeMillis()
        val (active, expired) = getAll().partition { nextCheckDelay(now, it.scheduledStart) != null }
        if (expired.isNotEmpty()) save(active)
        active.forEach {
            scheduleCheck(context, it.videoId, delayUntil(it.scheduledStart), ExistingWorkPolicy.KEEP)
        }
    }

    /** Schedules the next check from inside a running check: it runs after the current one ends. */
    fun scheduleNextCheck(context: Context, videoId: String, delayMillis: Long) =
        scheduleCheck(context, videoId, delayMillis, ExistingWorkPolicy.APPEND_OR_REPLACE)

    private fun scheduleCheck(
        context: Context,
        videoId: String,
        delayMillis: Long,
        policy: ExistingWorkPolicy
    ) {
        val request = OneTimeWorkRequestBuilder<LiveStreamReminderWorker>()
            .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .setInputData(workDataOf(LiveStreamReminderWorker.VIDEO_ID to videoId))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(workName(videoId), policy, request)
    }

    private fun delayUntil(timeMillis: Long) =
        (timeMillis - System.currentTimeMillis()).coerceAtLeast(0)

    /**
     * How long to wait before checking a stream that hasn't started yet, or null to give up:
     * until its scheduled start, then every [POLL_INTERVAL_MILLIS] for [GIVE_UP_AFTER_MILLIS].
     */
    fun nextCheckDelay(nowMillis: Long, scheduledStart: Long): Long? = when {
        nowMillis > scheduledStart + GIVE_UP_AFTER_MILLIS -> null
        nowMillis < scheduledStart -> scheduledStart - nowMillis
        else -> POLL_INTERVAL_MILLIS
    }
}
