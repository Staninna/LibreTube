package com.github.libretube.services

import android.view.KeyEvent
import com.github.libretube.enums.PlayerEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaKeysTest {
    @Test
    fun `holding a key and letting it go counts as one press`() {
        val press = listOf(
            KeyEvent.ACTION_DOWN to 0,
            KeyEvent.ACTION_DOWN to 1,
            KeyEvent.ACTION_DOWN to 2,
            KeyEvent.ACTION_UP to 0
        )
        assertEquals(1, press.count { (action, repeatCount) -> startsMediaKeyPress(action, repeatCount) })
    }

    @Test
    fun `the player handles its own keys`() {
        assertEquals(PlayerEvent.Next, mediaKeyAction(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(PlayerEvent.Prev, mediaKeyAction(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertEquals(PlayerEvent.Rewind, mediaKeyAction(KeyEvent.KEYCODE_MEDIA_REWIND))
        assertEquals(PlayerEvent.Forward, mediaKeyAction(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))
        assertEquals(PlayerEvent.Stop, mediaKeyAction(KeyEvent.KEYCODE_MEDIA_STOP))
    }

    @Test
    fun `play and pause go to Media3`() {
        listOf(
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK
        ).forEach { assertNull(mediaKeyAction(it)) }
    }
}
