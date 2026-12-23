package com.github.libretube.cast

/** What a TV is doing. */
enum class RemoteState { LOADING, BUFFERING, PLAYING, PAUSED, ENDED, STOPPED, ERROR }

data class RemoteStatus(
    val state: RemoteState,
    val positionMs: Long,
    val durationMs: Long? = null,
    /** Volume from 0 to 1, when the TV says. */
    val volume: Float? = null,
)

/** The media a TV is asked to play: a video on the phone's [CastServer]. */
data class RemoteMedia(
    val url: String,
    val title: String,
    val uploader: String,
    val thumbnailUrl: String?,
    val durationMs: Long,
    val sizeBytes: Long,
)

/** A TV to cast to, as found on the network. */
sealed interface CastDevice {
    val id: String
    val name: String

    data class Chromecast(override val id: String, override val name: String, val host: String, val port: Int, val model: String?) : CastDevice

    data class Dlna(
        override val id: String,
        override val name: String,
        val avTransportUrl: String,
        val avTransportType: String,
        val renderingControlUrl: String?,
        val renderingControlType: String?,
    ) : CastDevice
}

/** Controls playback on one TV. Every call blocks on the network: call off the main thread. */
interface RemotePlayer {
    /** The phone's own address on the network the TV is on. */
    val localAddress: String

    fun load(media: RemoteMedia, startMs: Long)
    fun play()
    fun pause()
    fun seek(positionMs: Long)
    fun setVolume(volume: Float)

    /** The current state, polled about once a second. */
    fun status(): RemoteStatus

    /** Stops playback on the TV and disconnects. */
    fun stop()

    /** Disconnects without telling the TV, e.g. after a network error. */
    fun close()
}
