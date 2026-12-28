package com.github.libretube.ui.extensions

import com.github.libretube.extensions.dpToPx
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * fork: shows how far the player is. The line waves while it plays and is flat while it doesn't.
 * Called a few times a second, so the wave grows and shrinks one step per call.
 */
fun LinearProgressIndicator.showPlayback(position: Long, duration: Long, isPlaying: Boolean) {
    progress = if (duration > 0) (position * max / duration).toInt().coerceIn(0, max) else 0

    val target = if (isPlaying) 4f.dpToPx() else 0
    val step = 2f.dpToPx()
    waveAmplitude = if (waveAmplitude < target) {
        minOf(waveAmplitude + step, target)
    } else {
        maxOf(waveAmplitude - step, target)
    }
}
