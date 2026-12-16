package dev.cmfcompanion.runtime

import kotlin.test.Test
import kotlin.test.assertEquals

class AppRuntimeTest {
    @Test
    fun placeholder() {
        assertEquals("pending", AppRuntime().engine)
    }
}
