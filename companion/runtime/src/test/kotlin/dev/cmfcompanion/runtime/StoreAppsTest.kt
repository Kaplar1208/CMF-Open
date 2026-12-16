package dev.cmfcompanion.runtime

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every app of the web store loads, starts, takes the four buttons and stops without errors. */
class StoreAppsTest {
    // Network apps get a canned failure instead of the internet.
    private val offline = AppHttp { error("offline in tests") }

    @Test
    fun everyStoreAppRuns() = runBlocking {
        val dir = File(REPO, "web/public/apps")
        val apps = dir.listFiles { f -> f.extension == "js" }!!.sortedBy { it.name }
        assertTrue(apps.size >= 30, "found ${apps.size} apps")
        val problems = mutableListOf<String>()
        for (f in apps) {
            val src = f.readText()
            val m = AppHost.inspect(src)
            val screen = FakeScreen()
            val log = LogSink()
            val host = AppHost(src, screen, MemStorage(), http = offline, log = log.fn)
            host.start()
            for (b in listOf("next", "prev", "play", "next")) host.press(b)
            delay(if (m.id == "morse") 1500 else 300)
            host.stop(5000)
            if (screen.calls.isEmpty()) problems += "${m.id}: drew nothing"
            log.errors().forEach { problems += it }
        }
        assertEquals(emptyList(), problems)
    }
}
