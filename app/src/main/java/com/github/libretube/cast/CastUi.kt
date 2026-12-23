package com.github.libretube.cast

import android.widget.ImageButton
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import com.github.libretube.R
import com.github.libretube.api.obj.Streams
import com.github.libretube.helpers.PlayerHelper
import kotlinx.coroutines.launch

/** Casting in the video player: the cast button and how the phone's player follows the TV. */
object CastUi {
    /**
     * Sets up [button] in the player of [fragment]. The lambdas give the player's current state;
     * [playNext] plays the next video of the queue, which then goes to the TV too.
     */
    fun attach(
        fragment: Fragment,
        button: ImageButton,
        player: () -> Player?,
        videoId: () -> String?,
        streams: () -> Streams?,
        playNext: () -> Unit,
    ) {
        button.isVisible = true
        button.setOnClickListener {
            if (CastManager.isCasting) {
                CastControlSheet().show(fragment.childFragmentManager, null)
            } else if (streams() != null) {
                CastDevicesDialog().show(fragment.childFragmentManager, null)
            }
        }

        val owner = fragment.viewLifecycleOwner
        fragment.childFragmentManager.setFragmentResultListener(CastDevicesDialog.REQUEST_KEY, owner) { _, result ->
            val device = CastDevicesDialog.known[result.getString(CastDevicesDialog.DEVICE_ID)]
            val id = videoId()
            val current = streams()
            if (device == null || id == null || current == null) return@setFragmentResultListener
            val local = player()
            CastManager.cast(fragment.requireContext(), device, id, current, local?.currentPosition ?: 0)
            local?.pause()
            CastControlSheet().show(fragment.childFragmentManager, null)
        }

        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                CastManager.session.collect { session ->
                    button.setImageResource(if (session != null) R.drawable.ic_cast_connected else R.drawable.ic_cast)
                }
            }
        }
        // these also count while the screen is off
        owner.lifecycleScope.launch {
            // carry on on the phone from where the TV was
            CastManager.stopped.collect { (id, positionMs) ->
                if (id == videoId()) player()?.seekTo(positionMs)
            }
        }
        owner.lifecycleScope.launch {
            CastManager.finished.collect { id ->
                if (id == videoId() && PlayerHelper.autoPlayEnabled) playNext()
            }
        }
    }

    /**
     * Called when the player loaded a video: while casting, the video goes to the TV instead of
     * playing on the phone.
     */
    fun onVideoLoaded(fragment: Fragment, videoId: String?, streams: Streams, player: Player?) {
        val session = CastManager.session.value ?: return
        player?.pause()
        if (videoId == null) return
        if (session.videoId != videoId) {
            CastManager.cast(fragment.requireContext(), session.device, videoId, streams, 0)
        }
    }
}
