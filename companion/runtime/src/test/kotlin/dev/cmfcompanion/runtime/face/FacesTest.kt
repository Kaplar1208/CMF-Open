package dev.cmfcompanion.runtime.face

import dev.cmfcompanion.runtime.REPO
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.ZonedDateTime
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every face of the web gallery renders without errors and draws something. The PNGs land in
 * runtime/build/faces/ to look at.
 */
class FacesTest {
    private val out = File("build/faces").apply { mkdirs() }

    private fun litPixels(r: AwtRaster): Int {
        var n = 0
        for (y in 0 until r.height step 2) for (x in 0 until r.width step 2) {
            if (r.image.getRGB(x, y) and 0xffffff != 0) n++
        }
        return n
    }

    private fun brightPixels(r: AwtRaster): Int {
        var n = 0
        for (y in 0 until r.height) for (x in 0 until r.width) {
            val c = r.image.getRGB(x, y)
            if (((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255) > 450) n++
        }
        return n
    }

    @Test
    fun everyWebFaceRenders() = runBlocking {
        val faces = File(REPO, "web/public/faces").listFiles { f -> f.extension == "js" }!!.sortedBy { it.name }
        assertTrue(faces.size >= 31, "found ${faces.size} faces")
        // Summer solstice, mid afternoon: daylight/forest/moon all have something to show.
        val now = ZonedDateTime.parse("2026-06-21T15:30:00-05:00").toInstant().toEpochMilli()
        val problems = mutableListOf<String>()
        val times = mutableListOf<String>()
        for (f in faces) {
            val r = AwtRaster()
            val t0 = System.nanoTime()
            try {
                val m = FaceHost.render(f.readText(), r, nowMs = now)
                ImageIO.write(r.image, "png", File(out, "${m.id}.png"))
                val lit = litPixels(r)
                if (lit < 500) problems += "${m.id}: only $lit lit pixels"
            } catch (e: Exception) {
                problems += "${f.name}: ${e.message}"
            }
            times += "${f.nameWithoutExtension} ${(System.nanoTime() - t0) / 1_000_000} ms"
        }
        println("FACE TIMES " + times.joinToString(", "))
        assertEquals(emptyList(), problems)
    }

    @Test
    fun fishingFaceDrawsPublishedData() = runBlocking {
        val src = File(REPO, "companion/faces/js/fishing.js").readText()
        val now = ZonedDateTime.parse("2026-12-15T07:10:00-06:00").toInstant().toEpochMilli()
        fun state(solunar: String) = """{"lure":"Senko Negro/Rojo (Texas) 5 pulgadas","today":3,"placeSet":true,"auto":true,
               "weather":{"pressure_hpa":1019.6,"pressure_trend":"down","trend_arrow":"↓","trend":"down_mild",
               "trend_label":"Baja leve","wind_kmh":8.2,"wind_cardinal":"NE","temp_c":17.4,"moon_pct":41,
               "moon_name":"Creciente","stale":false,"sunrise":"07:05","sunset":"18:10"},
               "tactics":{"window":"golden","activity":"ACTIVA","color":"#4ade80","tactic":"FONDO / LENTO","trend_label":"Baja leve"},
               "solunar":$solunar}"""
        var withData: AwtRaster? = null
        for ((name, sol) in listOf(
            "tactic" to """{"state":"none","label":null}""",
            "major" to """{"state":"major","label":"VENTANA MAYOR"}""",
            "soon" to """{"state":"soon","label":"PRÓX. VENTANA 45m","minutes":45}""",
            "later" to """{"state":"later","label":"MAYOR 14:20","type":"MAYOR","at":"14:20"}""",
        )) {
            val hub = DataHub()
            hub.put("fishing", "state", state(sol))
            val r = AwtRaster()
            val m = FaceHost.render(src, r, nowMs = now, data = hub.snapshot())
            assertEquals("fishing", m.id)
            assertTrue(m.isLive)
            ImageIO.write(r.image, "png", File(out, "companion-fishing-$name.png"))
            if (withData == null) withData = r
        }
        val empty = AwtRaster()
        FaceHost.render(src, empty, nowMs = now)
        ImageIO.write(empty.image, "png", File(out, "companion-fishing-empty.png"))
        assertTrue(brightPixels(withData!!) > brightPixels(empty) + 500)
    }

    @Test
    fun dataHubOnlyMovesOnChange() {
        val hub = DataHub()
        hub.put("a", "k", """{"x":1}""")
        val v = hub.version.value
        hub.put("a", "k", """{ "x" : 1 }""")
        assertEquals(v, hub.version.value)
        hub.put("a", "k", """{"x":2}""")
        assertEquals(v + 1, hub.version.value)
        hub.put("a", "k", "")
        assertEquals("{}", hub.snapshot().toString())
    }

    @Test
    fun manifestsParse() = runBlocking {
        val m = FaceHost.inspect(File(REPO, "web/public/faces/moon.js").readText())
        assertEquals("moon", m.id)
        assertTrue(m.isLive)
        assertTrue(m.clock.style in 0..4)
    }

    @Test
    fun cssColorsAndFonts() {
        assertEquals(0xff112233.toInt(), Css.color("#112233"))
        assertEquals(0x80ff0000.toInt(), Css.color("rgba(255, 0, 0, 0.5)"))
        assertEquals(0xff008000.toInt(), Css.color("green"))
        assertEquals(0, Css.color("transparent"))
        assertEquals(null, Css.color("nope"))
        val f = Css.font("bold 42px sans-serif")!!
        assertEquals(700, f.weight)
        assertEquals(42.0, f.sizePx)
        assertEquals("monospace", Css.font("600 18.5px monospace")!!.generic)
    }
}
