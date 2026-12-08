package com.github.libretube.ui.interfaces

interface CustomPlayerCallback {
    fun toggleFullscreen()
    fun minimize()
    fun getVideoId(): String
    fun isVideoShort(): Boolean
    fun isVideoLive(): Boolean
}
