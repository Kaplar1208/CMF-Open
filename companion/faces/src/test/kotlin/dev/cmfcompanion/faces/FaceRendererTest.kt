package dev.cmfcompanion.faces

import kotlin.test.Test
import kotlin.test.assertEquals

class FaceRendererTest {
    @Test
    fun watchScreenSize() {
        assertEquals(466, FaceRenderer().size)
    }
}
