package dev.cmfcompanion.runtime

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AppHostTest {
    private fun app(manifest: String, body: String) = """
        export const manifest = { id: 'test-app', name: 'Test', version: '1.0.0', description: 'd', $manifest }
        $body
    """.trimIndent()

    private suspend fun until(timeoutMs: Long = 3000, cond: () -> Boolean) {
        withTimeout(timeoutMs) { while (!cond()) delay(10) }
    }

    @Test
    fun startButtonsAndStopRunInOrder() = runBlocking {
        val screen = FakeScreen()
        val log = LogSink()
        val host = AppHost(
            app("tickInterval: null", """
                const seen = []
                export default {
                  async start(w) { seen.push('start'); await w.status('hi', 'there') },
                  async onButton(w, b) { seen.push(b); await w.status(seen.join(','), '') },
                  async stop(w) { w.log('bye ' + seen.join(',')) },
                }
            """),
            screen, MemStorage(), log = log.fn,
        )
        host.start()
        host.press("next")
        host.press("prev")
        until { screen.calls.size >= 3 }
        host.stop()
        assertEquals(listOf("status hi | there", "status start,next | ", "status start,next,prev | "), screen.calls.toList())
        assertTrue(log.lines.any { it == "info test-app: bye start,next,prev" }, log.lines.toString())
        assertTrue(!host.isRunning)
    }

    @Test
    fun publishGoesToTheDataHub() = runBlocking {
        val hub = dev.cmfcompanion.runtime.face.DataHub()
        val host = AppHost(
            app("tickInterval: null", """
                export default {
                  start(w) { w.publish('state', { n: 1, s: 'ñ' }); w.publish('gone', 1); w.publish('gone', undefined) },
                }
            """),
            FakeScreen(), MemStorage(), publish = hub::put,
        )
        host.start()
        until { hub.version.value >= 3 }
        host.stop()
        assertEquals("""{"test-app":{"state":{"n":1,"s":"ñ"}}}""", hub.snapshot().toString())
    }

    @Test
    fun locationNeedsItsPermission() = runBlocking {
        val log = LogSink()
        val fix = AppLocation { GeoFix(1.5, -2.25, 30.0, 1000L) }
        val screen = FakeScreen()
        val allowed = AppHost(
            app("tickInterval: null, permissions: ['location']", """
                export default { async start(w) { const p = await w.location(); w.card('at', `${'$'}{p.lat},${'$'}{p.lon},${'$'}{p.accuracy}`) } }
            """),
            screen, MemStorage(), location = fix, log = log.fn,
        )
        allowed.start()
        until { screen.calls.isNotEmpty() }
        allowed.stop()
        assertEquals(listOf("card at | 1.5,-2.25,30"), screen.calls.toList())

        val denied = AppHost(
            app("tickInterval: null", """
                export default { async start(w) { await w.location() } }
            """),
            FakeScreen(), MemStorage(), location = fix, log = log.fn,
        )
        denied.start()
        until { denied.handlerErrors > 0 }
        denied.stop()
        assertTrue(log.errors().any { it.contains("permissions: ['location']") }, log.lines.toString())
    }

    @Test
    fun handlerErrorsDoNotKillTheApp() = runBlocking {
        val screen = FakeScreen()
        val log = LogSink()
        val host = AppHost(
            app("tickInterval: null", """
                export default {
                  onButton(w, b) { if (b === 'play') throw new Error('boom'); w.card('ok', b) },
                }
            """),
            screen, MemStorage(), log = log.fn,
        )
        host.start()
        host.press("play")
        host.press("next")
        until { screen.calls.isNotEmpty() }
        host.stop()
        assertEquals(listOf("card ok | next"), screen.calls.toList())
        assertEquals(1, host.handlerErrors)
        assertTrue(log.errors().single().contains("onButton: Error: boom"))
    }

    @Test
    fun ticksNeverPileUp() = runBlocking {
        val screen = FakeScreen()
        val host = AppHost(
            app("tickInterval: 0.25", """
                let n = 0, live = 0, maxLive = 0
                export default {
                  async tick(w) {
                    live++; maxLive = Math.max(maxLive, live); n++
                    await new Promise((r) => setTimeout(r, 600))
                    live--
                    await w.status('t' + n, 'max ' + maxLive)
                  },
                }
            """),
            screen, MemStorage(),
        )
        host.start()
        until(5000) { screen.calls.size >= 3 }
        host.stop(3000)
        assertTrue(screen.calls.all { it.endsWith("max 1") }, screen.calls.toString())
    }

    @Test
    fun settingsDefaultsStorageAndAliases() = runBlocking {
        val screen = FakeScreen()
        val storage = MemStorage()
        val src = app(
            """tickInterval: null, settings: [
                 { key: 'name', label: 'Name', type: 'text', default: 'Ana' },
                 { key: 'n', label: 'N', type: 'number' },
                 { key: 'on', label: 'On', type: 'boolean', default: true }]""",
            """
                export default {
                  async start(w) {
                    const runs = w.storage.get('runs', 0) + 1
                    w.storage.set('runs', runs)
                    await w.status(w.settings.name + ' ' + w.settings.n + ' ' + w.settings.on, 'runs ' + runs)
                    await w.notify('alias', 'card')
                    await w.vibrate()
                  },
                }
            """,
        )
        repeat(2) {
            val host = AppHost(src, screen, storage, savedSettings = mapOf("name" to JsonPrimitive("Luis")))
            host.start()
            until { screen.calls.count { c -> c == "buzz" } == it + 1 }
            host.stop()
        }
        assertEquals("status Luis 0 true | runs 2", screen.last("status"))
        assertTrue("card alias | card" in screen.calls)
        assertEquals("2", storage.data["test-app"]!!["runs"])
    }

    @Test
    fun badManifestsAndSourcesAreRejected() = runBlocking {
        val e = assertFailsWith<ManifestException> {
            AppHost.inspect("export const manifest = { id: 'X', name: 'a' }; export default {}")
        }
        assertTrue(e.problems.any { "manifest.id" in it } && e.problems.any { "version" in it }, e.problems.toString())
        assertFailsWith<AppLoadException> { AppHost.inspect("export default {") }
        assertFailsWith<AppLoadException> { AppHost("this is not js", FakeScreen(), MemStorage()).start() }
        Unit
    }

    @Test
    fun fetchNeedsTheNetworkPermission() = runBlocking {
        val screen = FakeScreen()
        val http = AppHttp { req -> HttpResponse(req.url, 200, "OK", mapOf("content-type" to "application/json"), """{"v":${req.method.length}}""") }
        val body = """
            export default {
              async start(w) {
                try { const r = await fetch('https://example.test/x', { method: 'POST', body: '{}' }); await w.status('ok', String((await r.json()).v)) }
                catch (e) { await w.status('err', e.message) }
              },
            }
        """
        for (perm in listOf("permissions: ['network'],", "")) {
            val host = AppHost(app("tickInterval: null, $perm", body), screen, MemStorage(), http = http)
            host.start()
            until { screen.calls.size == if (perm.isEmpty()) 2 else 1 }
            host.stop()
        }
        assertEquals("status ok | 4", screen.calls[0])
        assertTrue(screen.calls[1].startsWith("status err | fetch failed: the app did not declare"), screen.calls[1])
    }

    @Test
    fun runawayHandlersAreInterrupted() = runBlocking {
        val screen = FakeScreen()
        val log = LogSink()
        val host = AppHost(
            app("tickInterval: null", """
                export default {
                  onButton(w, b) { if (b === 'play') { while (true) {} } return w.status('alive', b) },
                }
            """),
            screen, MemStorage(), log = log.fn, callTimeoutMs = 500,
        )
        host.start()
        host.press("play")
        host.press("next")
        until(5000) { screen.calls.isNotEmpty() }
        host.stop()
        assertEquals(listOf("status alive | next"), screen.calls.toList())
        assertTrue(log.errors().single().contains("interrupted"), log.lines.toString())
    }

    @Test
    fun exitStopsTheApp() = runBlocking {
        var stopped = false
        val host = AppHost(
            app("tickInterval: null", "export default { onButton(w) { w.exit() } }"),
            FakeScreen(), MemStorage(), onStopped = { stopped = true },
        )
        host.start()
        host.press("play")
        until { stopped }
        assertTrue(!host.isRunning)
    }

    @Test
    fun aliveTestRunsWithTextEncoder() = runBlocking {
        val screen = FakeScreen()
        val log = LogSink()
        val src = File(REPO, "custom/companion-spike/alive-test.js").readText()
        val host = AppHost(src, screen, MemStorage(), log = log.fn)
        host.start()
        host.press("next")
        host.press("play")
        until { screen.calls.any { it.startsWith("card") } }
        host.stop()
        assertEquals(emptyList(), log.errors())
        assertEquals("status next #1 | 0 min · ticks 0 · pausas 0", screen.calls[1])
        assertTrue(screen.last("card")!!.startsWith("card Alive test | 0 min, hueco max 0s"), screen.calls.toString())
    }

    @Test
    fun intlShimCoversWorldClock() = runBlocking {
        val screen = FakeScreen()
        val log = LogSink()
        val src = File(REPO, "web/public/apps/world-clock.js").readText()
        val host = AppHost(src, screen, MemStorage(), log = log.fn)
        host.start()
        until { screen.calls.any { it.startsWith("menu") } }
        host.stop()
        assertEquals(emptyList(), log.errors())
        val status = screen.last("status")!!
        assertTrue(Regex("""status \S+ \w{3} \d\d:\d\d \| (same as here|[+-][\d.]+h from here)""").matches(status), status)
    }
}
