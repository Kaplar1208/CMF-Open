package dev.cmfcompanion.faces

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import dev.cmfcompanion.runtime.face.ClockPlacement
import java.util.Calendar
import java.util.Locale

/**
 * An approximation of the clock a CMF Watch 3 Pro draws on top of a photo dial, for previews.
 *
 * Measured on photos of the real watch (2026-12-16), using the face's own text as the ruler:
 * the digits are dot-matrix (about 4×7 dots), styles 0, 1 and 4 stack the hours over the minutes,
 * 2 and 3 are one line, and only 1 and 3 show the date. Offsets from (x, y) are in screen pixels
 * (466 wide) and are rough (±10 px); style 3 sat much higher than the others for the same y.
 */
object ClockOverlay {
    private class Style(
        val dot: Float, // spacing between dot centres
        val dx: Float, // left of the digits relative to x
        val dy: Float, // top of the first row relative to y
        val vertical: Boolean,
        val secondRowDy: Float = 0f, // top of the minutes row relative to y (vertical styles)
        val dateDy: Float? = null, // centre of the date line relative to y
        val dateSize: Float = 24f,
    )

    private val STYLES = listOf(
        Style(dot = 17f, dx = 7f, dy = 27f, vertical = true, secondRowDy = 178f),
        Style(dot = 14f, dx = 0f, dy = 11f, vertical = true, secondRowDy = 152f, dateDy = 258f),
        Style(dot = 14f, dx = 7f, dy = 30f, vertical = false),
        Style(dot = 14.5f, dx = 2f, dy = -40f, vertical = false, dateDy = 100f, dateSize = 26f),
        Style(dot = 16f, dx = 18f, dy = 30f, vertical = true, secondRowDy = 168f),
    )

    /** 4×7 dot glyphs, rows top to bottom. */
    private val GLYPHS = mapOf(
        '0' to listOf(".##.", "#..#", "#..#", "#..#", "#..#", "#..#", ".##."),
        '1' to listOf("..#.", ".##.", "..#.", "..#.", "..#.", "..#.", "..#."),
        '2' to listOf(".##.", "#..#", "...#", "..#.", ".#..", "#...", "####"),
        '3' to listOf("###.", "...#", "...#", ".##.", "...#", "...#", "###."),
        '4' to listOf("#..#", "#..#", "#..#", "####", "...#", "...#", "...#"),
        '5' to listOf("####", "#...", "###.", "...#", "...#", "#..#", ".##."),
        '6' to listOf(".##.", "#...", "#...", "###.", "#..#", "#..#", ".##."),
        '7' to listOf("####", "...#", "..#.", "..#.", ".#..", ".#..", ".#.."),
        '8' to listOf(".##.", "#..#", "#..#", ".##.", "#..#", "#..#", ".##."),
        '9' to listOf(".##.", "#..#", "#..#", ".###", "...#", "...#", ".##."),
        ':' to listOf(".", ".", "#", ".", "#", ".", "."),
    )

    fun draw(b: Bitmap, clock: ClockPlacement, nowMs: Long = System.currentTimeMillis()): Bitmap {
        val out = b.copy(Bitmap.Config.ARGB_8888, true)
        val cv = Canvas(out)
        val k = out.width / 466f
        val st = STYLES.getOrElse(clock.style) { STYLES[0] }
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val hh = "%02d".format(cal.get(Calendar.HOUR_OF_DAY))
        val mm = "%02d".format(cal.get(Calendar.MINUTE))
        val argb = (0xff shl 24) or clock.color.removePrefix("#").toInt(16)
        val dots = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = argb }
        val left = (clock.x + st.dx) * k
        if (st.vertical) {
            text(cv, hh, left, (clock.y + st.dy) * k, st.dot * k, dots)
            text(cv, mm, left, (clock.y + st.secondRowDy) * k, st.dot * k, dots)
        } else {
            text(cv, "$hh:$mm", left, (clock.y + st.dy) * k, st.dot * k, dots)
        }
        st.dateDy?.let { dy ->
            val wd = cal.getDisplayName(Calendar.DAY_OF_WEEK, Calendar.SHORT, Locale.ENGLISH)?.uppercase() ?: ""
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = argb
                textSize = st.dateSize * k
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val width = if (st.vertical) width("00", st.dot) else width("00:00", st.dot)
            val fm = p.fontMetrics
            cv.drawText("$wd ${cal.get(Calendar.DAY_OF_MONTH)}", left + width * k / 2, (clock.y + dy) * k - (fm.ascent + fm.descent) / 2, p)
        }
        return out
    }

    private fun width(s: String, dot: Float): Float =
        s.sumOf { (GLYPHS[it]?.first()?.length ?: 4) + 1 }.toFloat() * dot - dot

    private fun text(cv: Canvas, s: String, left: Float, top: Float, dot: Float, p: Paint) {
        var x = left
        for (ch in s) {
            val g = GLYPHS[ch] ?: continue
            for ((row, line) in g.withIndex()) {
                for ((col, c) in line.withIndex()) {
                    if (c == '#') cv.drawCircle(x + col * dot + dot / 2, top + row * dot + dot / 2, dot * 0.42f, p)
                }
            }
            x += (g.first().length + 1) * dot
        }
    }
}
