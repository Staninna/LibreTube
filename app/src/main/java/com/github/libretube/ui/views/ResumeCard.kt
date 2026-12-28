package com.github.libretube.ui.views

import android.text.format.DateUtils
import androidx.core.os.bundleOf
import androidx.core.view.isGone
import androidx.core.view.isVisible
import com.github.libretube.R
import com.github.libretube.constants.IntentData
import com.github.libretube.databinding.HomeResumeCardBinding
import com.github.libretube.helpers.ImageHelper
import com.github.libretube.helpers.NavigationHelper
import com.github.libretube.parcelable.PlayerData
import com.github.libretube.ui.base.BaseActivity
import com.github.libretube.ui.extensions.setWatchProgressLength
import com.github.libretube.ui.sheets.VideoOptionsBottomSheet
import com.github.libretube.util.ResumePoint
import com.github.libretube.util.TextUtils

/** fork: shows the video to go on with, or nothing without a [point]. A tap plays it, with its queue. */
fun HomeResumeCardBinding.show(point: ResumePoint?) {
    root.isVisible = point != null
    if (point == null) return

    val context = root.context
    val video = point.item
    val positionSeconds = point.positionMs / 1000
    val secondsLeft = (video.duration ?: 0L) - positionSeconds
    val queueLeft = point.queue.countAfter(video)

    resumeLabel.setText(
        if (positionSeconds > 0) R.string.continue_watching else R.string.home_next_in_queue
    )
    resumeTitle.text = video.title
    resumeInfo.text = listOfNotNull(
        video.uploaderName,
        context.getString(R.string.home_time_left, DateUtils.formatElapsedTime(secondsLeft))
            .takeIf { secondsLeft > 0 },
        context.resources.getQuantityString(R.plurals.home_queue_left, queueLeft, queueLeft)
            .takeIf { queueLeft > 0 }
    ).joinToString(TextUtils.SEPARATOR)

    resumeProgress.isGone = true
    resumeProgress.setWatchProgressLength(point.positionMs, video.duration ?: 0L)
    ImageHelper.loadImage(video.thumbnail, resumeThumbnail)

    root.setOnClickListener {
        NavigationHelper.navigateVideo(
            context,
            PlayerData(point.videoId, keepQueue = true, isOffline = point.queue.isOffline)
        )
    }
    root.setOnLongClickListener {
        val sheet = VideoOptionsBottomSheet()
        sheet.arguments = bundleOf(IntentData.streamItem to video)
        sheet.show((context as BaseActivity).supportFragmentManager, null)
        true
    }
}
