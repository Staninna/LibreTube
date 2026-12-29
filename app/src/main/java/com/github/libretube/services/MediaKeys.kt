package com.github.libretube.services

import android.view.KeyEvent
import com.github.libretube.enums.PlayerEvent

/**
 * fork: what the player itself does for a media key, or null when Media3 handles the key. It counts
 * double taps on play and pause, so those need both of their events there.
 */
fun mediaKeyAction(keyCode: Int): PlayerEvent? = when (keyCode) {
    KeyEvent.KEYCODE_MEDIA_NEXT -> PlayerEvent.Next
    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> PlayerEvent.Prev
    KeyEvent.KEYCODE_MEDIA_REWIND -> PlayerEvent.Rewind
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> PlayerEvent.Forward
    KeyEvent.KEYCODE_MEDIA_STOP -> PlayerEvent.Stop
    else -> null
}

/** fork: one press sends an event for going down, more of them while held, and one for letting go. */
fun startsMediaKeyPress(action: Int, repeatCount: Int): Boolean =
    action == KeyEvent.ACTION_DOWN && repeatCount == 0
