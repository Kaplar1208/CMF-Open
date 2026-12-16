package dev.cmfcompanion.runtime.face

import kotlin.math.roundToInt

/** CSS colour and font strings, as far as faces use them. */
object Css {
    private val NAMES = mapOf(
        "black" to 0xff000000.toInt(), "white" to 0xffffffff.toInt(), "red" to 0xffff0000.toInt(),
        "green" to 0xff008000.toInt(), "lime" to 0xff00ff00.toInt(), "blue" to 0xff0000ff.toInt(),
        "yellow" to 0xffffff00.toInt(), "cyan" to 0xff00ffff.toInt(), "aqua" to 0xff00ffff.toInt(),
        "magenta" to 0xffff00ff.toInt(), "fuchsia" to 0xffff00ff.toInt(), "gray" to 0xff808080.toInt(),
        "grey" to 0xff808080.toInt(), "silver" to 0xffc0c0c0.toInt(), "orange" to 0xffffa500.toInt(),
        "purple" to 0xff800080.toInt(), "navy" to 0xff000080.toInt(), "teal" to 0xff008080.toInt(),
        "maroon" to 0xff800000.toInt(), "olive" to 0xff808000.toInt(), "gold" to 0xffffd700.toInt(),
        "pink" to 0xffffc0cb.toInt(), "brown" to 0xffa52a2a.toInt(), "transparent" to 0,
    )
    private val FUNC = Regex("""^(rgba?|hsla?)\(\s*([^)]*)\)$""")

    /** ARGB, or null when the string is not a colour (the assignment is then ignored). */
    fun color(s: String): Int? {
        val t = s.trim().lowercase()
        NAMES[t]?.let { return it }
        if (t.startsWith("#")) {
            val h = t.substring(1)
            if (!h.all { it.isDigit() || it in 'a'..'f' }) return null
            fun d(i: Int) = h[i].digitToInt(16)
            return when (h.length) {
                3 -> argb(255, d(0) * 17, d(1) * 17, d(2) * 17)
                4 -> argb(d(3) * 17, d(0) * 17, d(1) * 17, d(2) * 17)
                6 -> argb(255, h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
                8 -> argb(h.substring(6, 8).toInt(16), h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
                else -> null
            }
        }
        val m = FUNC.matchEntire(t) ?: return null
        val parts = m.groupValues[2].split(',', ' ', '/').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        val alpha = parts.getOrNull(3)?.let { a ->
            (if (a.endsWith('%')) a.dropLast(1).toDoubleOrNull()?.div(100) else a.toDoubleOrNull()) ?: return null
        } ?: 1.0
        val a8 = (alpha.coerceIn(0.0, 1.0) * 255).roundToInt()
        return if (m.groupValues[1].startsWith("rgb")) {
            val c = parts.take(3).map { p ->
                (if (p.endsWith('%')) p.dropLast(1).toDoubleOrNull()?.times(2.55) else p.toDoubleOrNull()) ?: return null
            }
            argb(a8, c[0].roundToInt(), c[1].roundToInt(), c[2].roundToInt())
        } else {
            val h = parts[0].removeSuffix("deg").toDoubleOrNull() ?: return null
            val sat = parts[1].removeSuffix("%").toDoubleOrNull()?.div(100) ?: return null
            val l = parts[2].removeSuffix("%").toDoubleOrNull()?.div(100) ?: return null
            val (r, g, b) = hsl(((h % 360) + 360) % 360, sat.coerceIn(0.0, 1.0), l.coerceIn(0.0, 1.0))
            argb(a8, r, g, b)
        }
    }

    private fun hsl(h: Double, s: Double, l: Double): Triple<Int, Int, Int> {
        val c = (1 - kotlin.math.abs(2 * l - 1)) * s
        val x = c * (1 - kotlin.math.abs((h / 60) % 2 - 1))
        val m = l - c / 2
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0.0)
            h < 120 -> Triple(x, c, 0.0)
            h < 180 -> Triple(0.0, c, x)
            h < 240 -> Triple(0.0, x, c)
            h < 300 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        return Triple(((r + m) * 255).roundToInt(), ((g + m) * 255).roundToInt(), ((b + m) * 255).roundToInt())
    }

    fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        (a.coerceIn(0, 255) shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private val FONT = Regex("""^\s*((?:(?:italic|oblique|normal|bold|bolder|lighter|small-caps|\d{3})\s+)*)([\d.]+)(px|pt|em|rem)(?:\s*/\s*\S+)?\s+(.+)$""")

    /** A CSS font shorthand ("bold 42px sans-serif"), or null when it does not parse. */
    fun font(s: String): FontSpec? {
        val m = FONT.matchEntire(s.lowercase()) ?: return null
        var weight = 400
        var italic = false
        for (w in m.groupValues[1].split(' ').filter { it.isNotBlank() }) {
            when {
                w == "bold" || w == "bolder" -> weight = 700
                w == "lighter" -> weight = 300
                w == "italic" || w == "oblique" -> italic = true
                w.all { it.isDigit() } -> weight = w.toInt()
            }
        }
        val n = m.groupValues[2].toDoubleOrNull() ?: return null
        val px = when (m.groupValues[3]) { "pt" -> n * 4 / 3; "em", "rem" -> n * 16; else -> n }
        return FontSpec(px, weight, italic, m.groupValues[4].trim())
    }

    val DEFAULT_FONT = FontSpec(10.0, 400, false, "sans-serif")
}
