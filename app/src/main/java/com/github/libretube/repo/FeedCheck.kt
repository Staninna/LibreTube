package com.github.libretube.repo

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.helpers.PreferenceHelper
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import kotlin.time.Duration.Companion.minutes

/**
 * fork: when the feed asks YouTube for new videos by itself, and which channels did not answer.
 */
object FeedCheck {
    private val interval = 30.minutes

    private val _failedChannels = MutableLiveData<Set<String>>()

    /** IDs of the channels that could not be reached the last time they were asked. */
    val failedChannels: LiveData<Set<String>> get() {
        if (_failedChannels.value == null) _failedChannels.postValue(loadFailed())
        return _failedChannels
    }

    private fun loadFailed() =
        PreferenceHelper.getStringSet(PreferenceKeys.FEED_FAILED_CHANNELS, emptySet())

    /** Whether the last check is old enough for a new one. A clock that was set back counts too. */
    fun isDue(nowMillis: Long, lastCheckMillis: Long): Boolean =
        nowMillis - lastCheckMillis !in 0..interval.inWholeMilliseconds

    /** Remember the outcome for the channels that were [asked]; the others keep theirs. */
    @Synchronized
    fun store(asked: Collection<String>, failed: Collection<String>, everyChannel: Boolean) {
        val updated = merge(if (everyChannel) emptySet() else loadFailed(), asked, failed)
        PreferenceHelper.putStringSet(PreferenceKeys.FEED_FAILED_CHANNELS, updated)
        _failedChannels.postValue(updated)
    }

    fun merge(before: Set<String>, asked: Collection<String>, failed: Collection<String>) =
        before - asked.toSet() + failed

    /**
     * Whether a check of [asked] channels counts as one, so the next has to wait its turn. Requests
     * that never left the phone don't count. A block by YouTube does: asking a blocking server all
     * over again at each opening of the app only makes the block last longer.
     */
    fun counts(asked: Int, neverSent: Int): Boolean = asked > 0 && neverSent * 2 <= asked

    fun wasNeverSent(error: Throwable): Boolean =
        generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(8).any {
            it is UnknownHostException || it is ConnectException || it is NoRouteToHostException
        }
}
