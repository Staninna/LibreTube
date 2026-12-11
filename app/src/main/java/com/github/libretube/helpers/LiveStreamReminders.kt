package com.github.libretube.helpers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.PendingIntentCompat
import androidx.core.content.getSystemService
import androidx.work.WorkManager
import com.github.libretube.api.JsonHelper
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.extensions.toID
import com.github.libretube.receivers.LiveStreamReminderReceiver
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
 * Checks run on exact alarms rather than WorkManager jobs: Android holds jobs back for 15 minutes
 * or more while the phone is idle, alarms fire on time. The checks are most frequent around the
 * scheduled start, see [nextCheckTime].
 *
 * Reminders live in the preferences, so they come back with a backup restore; the alarms are set
 * again from them on every app start and after a reboot or update ([rescheduleAll]).
 */
object LiveStreamReminders {
    private val MINUTE = TimeUnit.MINUTES.toMillis(1)

    /** Streams sometimes start a little early: checking begins this long before the schedule. */
    val CHECK_BEFORE_START_MILLIS = 10 * MINUTE

    /** How long after its scheduled start a stream that hasn't begun is given up on. */
    val GIVE_UP_AFTER_MILLIS = TimeUnit.HOURS.toMillis(12)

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
        scheduleCheck(context, reminder.videoId, firstCheckTime(System.currentTimeMillis(), reminder.scheduledStart))
    }

    fun remove(context: Context, videoId: String) {
        forget(videoId)
        context.getSystemService<AlarmManager>()?.cancel(checkIntent(context, videoId))
    }

    /** Drops a reminder whose stream started or never will. */
    fun forget(videoId: String) {
        save(getAll().filter { it.videoId != videoId })
    }

    /**
     * Sets the alarm of every stored reminder, e.g. after a reboot or a backup restore, and drops
     * the ones that are too old to still start.
     */
    fun rescheduleAll(context: Context) {
        val now = System.currentTimeMillis()
        val (active, expired) = getAll().partition { nextCheckTime(now, it.scheduledStart) != null }
        if (expired.isNotEmpty()) save(active)
        active.forEach {
            // checks used to run on WorkManager (v32.1-fork.6), drop those
            WorkManager.getInstance(context).cancelUniqueWork("livestream_reminder_${it.videoId}")
            scheduleCheck(context, it.videoId, firstCheckTime(now, it.scheduledStart))
        }
    }

    fun scheduleCheck(context: Context, videoId: String, atMillis: Long) {
        val alarmManager = context.getSystemService<AlarmManager>() ?: return
        val intent = checkIntent(context, videoId)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, intent)
        } else {
            // exact alarms not allowed: Android may fire this some minutes late
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, intent)
        }
    }

    private fun checkIntent(context: Context, videoId: String): PendingIntent {
        val intent = Intent(context, LiveStreamReminderReceiver::class.java)
            .setAction(LiveStreamReminderReceiver.ACTION_CHECK)
            .setData(Uri.fromParts("libretube-reminder", videoId, null))
            .putExtra(LiveStreamReminderReceiver.VIDEO_ID, videoId)
        return PendingIntentCompat.getBroadcast(
            context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT, false
        )!!
    }

    /** When to check a new reminder: right away, unless the stream is still far off. */
    fun firstCheckTime(nowMillis: Long, scheduledStart: Long): Long =
        maxOf(nowMillis, scheduledStart - CHECK_BEFORE_START_MILLIS)

    /**
     * When to check again a stream that hasn't started yet, or null to give up. Checks are most
     * frequent around the scheduled start, where the stream most likely begins:
     * - until 10 minutes before the start: one check at that point
     * - from 10 minutes before to 15 minutes after: every minute
     * - until an hour after: every 3 minutes
     * - until 12 hours after: every 10 minutes
     */
    fun nextCheckTime(nowMillis: Long, scheduledStart: Long): Long? {
        val sinceStart = nowMillis - scheduledStart
        return when {
            sinceStart > GIVE_UP_AFTER_MILLIS -> null
            sinceStart < -CHECK_BEFORE_START_MILLIS -> scheduledStart - CHECK_BEFORE_START_MILLIS
            sinceStart < 15 * MINUTE -> nowMillis + MINUTE
            sinceStart < 60 * MINUTE -> nowMillis + 3 * MINUTE
            else -> nowMillis + 10 * MINUTE
        }
    }
}
