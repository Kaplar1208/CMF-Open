package dev.cmfcompanion.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HexTest {
    @Test
    fun roundTrip() {
        val bytes = byteArrayOf(0x00, 0x0f, 0x7f, -0x80, -0x01)
        assertEquals("000f7f80ff", bytes.toHex())
        assertContentEquals(bytes, "00 0F 7f 80 FF".hexToBytes())
    }

    /** Phase 1 validates the Kotlin protocol port against these shared vectors. */
    @Test
    fun sharedProtocolVectorsAreAvailable() {
        val text = javaClass.getResource("/vectors.json")!!.readText()
        val vectors: JsonObject = Json.parseToJsonElement(text).jsonObject
        for (key in listOf("key", "authkey", "sessionKey", "musicFrames")) {
            assertTrue(key in vectors, "vectors.json is missing $key")
        }
    }
}
