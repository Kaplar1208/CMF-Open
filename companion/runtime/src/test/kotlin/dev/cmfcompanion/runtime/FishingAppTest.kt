package dev.cmfcompanion.runtime

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FishingAppTest {
    private val source = File(REPO, "companion/apps/fishing.js").readText()

    private val meteo = """
        {"current":{"temperature_2m":21.4,"wind_speed_10m":12.6,"wind_direction_10m":200,"pressure_msl":1013.2},
         "hourly":{"pressure_msl":[1011.9,1012.5,1013.0,null]}}
    """.trimIndent()

    private class FakeNet(var supabaseUp: Boolean, val meteo: String) : AppHttp {
        val posts = CopyOnWriteArrayList<HttpRequest>()
        override suspend fun fetch(req: HttpRequest): HttpResponse = when {
            req.url.startsWith("https://api.open-meteo.com/") -> HttpResponse(req.url, 200, "OK", emptyMap(), meteo)
            req.url == "https://db.example.test/rest/v1/catches" -> {
                posts += req
                if (supabaseUp) HttpResponse(req.url, 201, "Created", emptyMap(), "") else error("offline")
            }
            else -> error("unexpected ${req.url}")
        }
    }

    /** La línea 2 depende de la hora real (ventana solunar): la llevamos a la forma base. */
    private fun noWindow(s: String?): String? = s
        ?.replace(Regex(""" \| PRÓX \d+m$"""), "")
        ?.replace(Regex("""\| VENTANA (MAYOR|MENOR).*$"""), "| 1013 hPa↑ | 13 km/h")

    private suspend fun until(cond: () -> Boolean) = withTimeout(5000) { while (!cond()) delay(10) }

    private val settings = mapOf(
        "lat" to JsonPrimitive(10.5),
        "lon" to JsonPrimitive(-20.25),
        "lures" to JsonPrimitive("Jig\nCrankbait"),
        "lure" to JsonPrimitive(1),
        "supabaseUrl" to JsonPrimitive("https://db.example.test/"),
        "supabaseKey" to JsonPrimitive("k123"),
    )

    @Test
    fun luresCatchesWeatherAndSync() = runBlocking {
        val screen = FakeScreen()
        val storage = MemStorage()
        val log = LogSink()
        val net = FakeNet(supabaseUp = false, meteo = meteo)
        val host = AppHost(source, screen, storage, http = net, savedSettings = settings, log = log.fn)
        host.start()
        until { screen.calls.any { it.startsWith("ticker") } }
        assertEquals("status Crankbait | 0 | 1013 hPa↑ | 13 km/h", noWindow(screen.last("status")))
        assertEquals(SettingType.LIST, host.manifest.settings.first { it.key == "lures" }.type)
        assertEquals("ticker 1013 hPa↑ S 21", screen.last("ticker"))

        host.press("play")
        until { screen.calls.any { it.startsWith("card") } && net.posts.isNotEmpty() }
        assertEquals("card Captura #1 | Captura #1 guardada (Crankbait)", screen.last("card"))
        until { noWindow(screen.last("status"))?.startsWith("status Crankbait | 1 | ") == true }

        // Supabase was down: the catch waits, unsynced, with its weather.
        val saved = Json.parseToJsonElement(storage.data["fishing"]!!["catches"]!!) as JsonArray
        val c = saved.single() as JsonObject
        assertEquals(false, c["synced"]!!.jsonPrimitive.boolean)
        assertEquals("Crankbait", c["lure"]!!.jsonPrimitive.content)
        // What the phone shows in the Capturas list (manifest `records`).
        val (title, detail) = host.manifest.records.single().describe(c)
        assertEquals("Crankbait", title)
        assertTrue(detail.matches(Regex("""\d\d/\d\d \d\d:\d\d · 1013\.2 hPa · 21\.4°C( · ventana (mayor|menor))? · sin subir""")), detail)
        assertEquals("1013.2", c["pressure_hpa"].toString())
        assertTrue(screen.calls.none { it.startsWith("menu") })
        assertTrue(c["moon_phase"]!!.jsonPrimitive.content.matches(Regex("""\p{L}+ \d+%""")))
        assertTrue(c["timestamp"]!!.jsonPrimitive.content.matches(Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d[+-]\d\d:\d\d""")))

        // Back online: the next capture uploads both, without the `synced` field.
        net.supabaseUp = true
        host.press("play")
        until { net.posts.size >= 2 }
        host.stop()
        val post = net.posts.last()
        assertEquals("k123", post.headers["apikey"])
        assertEquals("Bearer k123", post.headers["Authorization"])
        val body = Json.parseToJsonElement(post.body!!) as JsonArray
        assertEquals(2, body.size)
        assertTrue(body.all { "synced" !in (it as JsonObject) })
        // next/prev change the lure on the watch; it is kept in storage across restarts.
        val again = AppHost(source, screen, storage, http = net, savedSettings = settings, log = log.fn)
        again.start()
        again.press("next")
        until { noWindow(screen.last("status"))?.startsWith("status Jig | 2 | ") == true }
        assertEquals("0", storage.data["fishing"]!!["lure"])
        again.stop()
        val after = Json.parseToJsonElement(storage.data["fishing"]!!["catches"]!!) as JsonArray
        assertTrue(after.all { (it as JsonObject)["synced"]!!.jsonPrimitive.boolean })
        assertEquals(emptyList(), log.errors())
    }

    @Test
    fun usesThePhoneLocationAndPublishesTactics() = runBlocking {
        val urls = CopyOnWriteArrayList<String>()
        val net = AppHttp { req ->
            urls += req.url
            HttpResponse(
                req.url, 200, "OK", emptyMap(),
                meteo.dropLast(1) + ""","utc_offset_seconds":-21600,"daily":{"sunrise":["2026-12-16T07:05"],"sunset":["2026-12-16T18:10"]}}""",
            )
        }
        val published = CopyOnWriteArrayList<String>()
        val host = AppHost(
            source, FakeScreen(), MemStorage(), http = net,
            savedSettings = mapOf("lat" to JsonPrimitive(10.5), "lon" to JsonPrimitive(-20.25)),
            publish = { _, key, json -> if (key == "state") published += json },
            location = AppLocation { GeoFix(1.23456, -2.5, 25.0, System.currentTimeMillis()) },
        )
        host.start()
        until { published.any { "tactics\":{" in it } }
        host.stop()
        val url = urls.first { it.startsWith("https://api.open-meteo.com/") }
        assertTrue("latitude=1.235&longitude=-2.5" in url, url)
        assertTrue("daily=sunrise,sunset" in url, url)
        val state = Json.parseToJsonElement(published.last { "tactics\":{" in it }) as JsonObject
        val w = state["weather"] as JsonObject
        assertEquals("up_mild", w["trend"]!!.jsonPrimitive.content)
        assertEquals("Sube leve", w["trend_label"]!!.jsonPrimitive.content)
        assertEquals("1797426300000", w["sunrise_ms"].toString()) // 07:05 at UTC-6
        assertEquals("07:05", w["sunrise"]!!.jsonPrimitive.content)
        assertEquals("18:10", w["sunset"]!!.jsonPrimitive.content)
        val t = state["tactics"] as JsonObject
        assertEquals("ORILLA VIENTO", t["tactic"]!!.jsonPrimitive.content)
        assertTrue(t["activity"]!!.jsonPrimitive.content in setOf("ACTIVA", "MODERADA"), t.toString())
        assertEquals(true, state["auto"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun withoutPlaceItAsksForIt() = runBlocking {
        val screen = FakeScreen()
        val host = AppHost(source, screen, MemStorage(), http = FakeNet(true, meteo))
        host.start()
        until { screen.calls.isNotEmpty() }
        host.stop()
        assertEquals("status Senko Negro/Rojo (Texas) | 0 | Configura lat/lon", screen.calls.first())
    }

    @Test
    fun longLureNamesFitIn64Bytes() = runBlocking {
        val screen = FakeScreen()
        val long = "Señuelo ñandú ".repeat(10)
        val host = AppHost(source, screen, MemStorage(), http = FakeNet(true, meteo), savedSettings = mapOf("lures" to JsonPrimitive(long)))
        host.start()
        until { screen.calls.isNotEmpty() }
        host.stop()
        val line1 = screen.calls.first().removePrefix("status ").substringBefore(" | Configura")
        assertTrue(line1.toByteArray().size <= 64, "${line1.toByteArray().size} bytes: $line1")
        assertTrue(line1.endsWith("… | 0"), line1)
    }
}
