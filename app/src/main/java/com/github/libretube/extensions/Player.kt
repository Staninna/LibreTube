package com.github.libretube.extensions

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import com.github.libretube.services.AbstractPlayerService

@OptIn(UnstableApi::class)
fun Player.togglePlayPauseState() {
    when {
        // fork: the player service loads the video again, with new links
        playerError != null && this is MediaController -> {
            sendCustomCommand(AbstractPlayerService.reloadVideoActionCommand, Bundle.EMPTY)
        }

        playerError != null -> {
            prepare()
            play()
        }

        !isPlaying && playbackState == Player.STATE_ENDED -> {
            seekTo(0)
        }

        !isPlaying -> play()

        else -> pause()
    }
}
