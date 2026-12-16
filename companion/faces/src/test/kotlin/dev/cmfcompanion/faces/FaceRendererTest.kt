package dev.cmfcompanion.faces

import kotlin.test.Test
import kotlin.test.assertEquals

class FaceRendererTest {
    @Test
    fun watchSizes() {
        assertEquals(466, FaceRenderer.SIZE)
        assertEquals(270, FaceRenderer.THUMB)
    }
}
