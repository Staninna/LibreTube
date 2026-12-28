package com.github.libretube.ui.models

import android.content.Context
import android.os.Parcelable
import android.util.Log
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.libretube.R
import com.github.libretube.api.SubscriptionHelper
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.api.obj.Subscription
import com.github.libretube.db.obj.SubscriptionGroup
import com.github.libretube.enums.SyncServerType
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.toastFromMainDispatcher
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.repo.FeedCheck
import com.github.libretube.repo.FeedProgress
import com.github.libretube.repo.FeedRefresh
import com.github.libretube.repo.UserDataRepositoryHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SubscriptionsViewModel : ViewModel() {
    var videoFeed = MutableLiveData<List<StreamItem>?>()

    var subscriptions = MutableLiveData<List<Subscription>?>()
    val feedProgress = MutableLiveData<FeedProgress?>()

    var subFeedRecyclerViewState: Parcelable? = null

    val groups = MutableLiveData<List<SubscriptionGroup>>()
    var groupToEdit: SubscriptionGroup? = null

    // fork: the refresh that is running, and whether it asks every channel
    private var feedJob: Job? = null
    private var feedJobIsFull = false
    private var lastPipedFetch = 0L

    /**
     * fork: called whenever the app or a screen with the feed opens. Shows what the background check
     * stored meanwhile, and asks YouTube when the last check is too old.
     */
    fun checkFeed(context: Context) {
        // a Piped account has no stored feed, each call here is a request to its server
        if (PreferenceHelper.getToken().isNotEmpty() &&
            UserDataRepositoryHelper.syncServerType == SyncServerType.PIPED
        ) {
            val now = System.currentTimeMillis()
            if (videoFeed.value != null && !FeedCheck.isDue(now, lastPipedFetch)) return
            lastPipedFetch = now
        }
        fetchFeed(context, FeedRefresh.Automatically)
    }

    fun fetchFeed(context: Context, refresh: FeedRefresh) {
        // fork: don't ask every channel twice at the same time
        if (feedJob?.isActive == true && (feedJobIsFull || refresh is FeedRefresh.Automatically)) return
        feedJobIsFull = refresh !is FeedRefresh.OnlySome

        feedJob = viewModelScope.launch(Dispatchers.IO) {
            val videoFeed = try {
                SubscriptionHelper.getFeed(refresh) { feedProgress ->
                    this@SubscriptionsViewModel.feedProgress.postValue(feedProgress)
                    feedProgress.feed?.let { this@SubscriptionsViewModel.videoFeed.postValue(it) }
                }
            } catch (e: Exception) {
                context.toastFromMainDispatcher(R.string.server_error)
                Log.e(TAG(), e.toString())
                return@launch
            }
            this@SubscriptionsViewModel.videoFeed.postValue(videoFeed)
            videoFeed.firstOrNull { !it.isUpcoming }?.uploaded?.let {
                PreferenceHelper.updateLastFeedWatchedTime(it, false)
            }
        }
    }

    fun fetchSubscriptions(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val subscriptions = try {
                SubscriptionHelper.getSubscriptions()
            } catch (e: Exception) {
                context.toastFromMainDispatcher(R.string.server_error)
                Log.e(TAG(), e.toString())
                return@launch
            }
            this@SubscriptionsViewModel.subscriptions.postValue(subscriptions)
        }
    }
}
