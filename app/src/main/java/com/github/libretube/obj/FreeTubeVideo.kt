package com.github.libretube.obj

import kotlinx.serialization.Serializable

@Serializable
data class FreeTubeVideo(
    val videoId: String,
    val title: String,
    val author: String,
    val authorId: String,
    val lengthSeconds: Long,
    val type: String = "video",
    // fork: optional, so playlists exported before this field existed still import
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val timeAdded: Long = 0,
)
