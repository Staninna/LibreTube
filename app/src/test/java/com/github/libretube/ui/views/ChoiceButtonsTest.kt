package com.github.libretube.ui.views

import org.junit.Assert.assertEquals
import org.junit.Test

class ChoiceButtonsTest {
    private val labels = listOf("No video", "1080p\n90 MB", "1080p\n70 MB", "720p\n40 MB", "480p\n20 MB")

    @Test
    fun `shows each quality once`() {
        assertEquals(listOf(0, 1, 3), ChoiceButtons.visibleChoices(labels, selected = 0, room = 3))
    }

    @Test
    fun `the selected one always has a button`() {
        assertEquals(listOf(0, 1, 4), ChoiceButtons.visibleChoices(labels, selected = 4, room = 3))
        assertEquals(listOf(0, 1, 2), ChoiceButtons.visibleChoices(labels, selected = 2, room = 3))
    }

    @Test
    fun `short and empty lists`() {
        assertEquals(listOf(0, 1), ChoiceButtons.visibleChoices(labels.take(2), selected = 0, room = 3))
        assertEquals(emptyList<Int>(), ChoiceButtons.visibleChoices(emptyList(), selected = 0, room = 3))
    }
}
