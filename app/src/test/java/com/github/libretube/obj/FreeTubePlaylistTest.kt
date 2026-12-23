package com.github.libretube.obj

import com.github.libretube.api.JsonHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeTubePlaylistTest {
    @Test
    fun `a playlist exported without timeAdded still imports`() {
        val old = """{"playlistName":"Old","videos":[{"videoId":"abc","title":"t","author":"a","authorId":"c","lengthSeconds":5}]}"""
        val playlist = JsonHelper.json.decodeFromString<FreeTubeImportPlaylist>(old)
        assertEquals("abc", playlist.videos.single().videoId)
    }

    @Test
    fun `timeAdded is always exported, FreeTube requires it`() {
        val video = FreeTubeVideo("abc", "t", "a", "c", 5, timeAdded = 0)
        assertTrue("\"timeAdded\":0" in JsonHelper.json.encodeToString(FreeTubeVideo.serializer(), video))
    }
}
