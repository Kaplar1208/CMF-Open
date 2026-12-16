package dev.cmfcompanion.faces

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import dev.cmfcompanion.runtime.face.ClockPlacement
import java.util.Calendar
import java.util.Locale

/**
 * An approximation of the clock the watch draws on top of a photo dial, for previews only.
 * Sizes follow web/src/components/watch/surfaces.tsx (ClockOverlay), in % of the screen width.
 */
object ClockOverlay {
    private class Line(val text: String, val sizePct: Float, val bold: Boolean, val mono: Boolean, val alpha: Int = 255, val gapPct: Float = 0f)

    fun draw(b: Bitmap, clock: ClockPlacement, nowMs: Long = System.currentTimeMillis()): Bitmap {
        val out = b.copy(Bitmap.Config.ARGB_8888, true)
        val cv = Canvas(out)
        val scale = out.width / 100f
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val hh = "%02d".format(cal.get(Calendar.HOUR_OF_DAY))
        val mm = "%02d".format(cal.get(Calendar.MINUTE))
        val wd = cal.getDisplayName(Calendar.DAY_OF_WEEK, Calendar.SHORT, Locale.ENGLISH)?.uppercase() ?: ""
        val date = "$wd ${cal.get(Calendar.DAY_OF_MONTH)}"
        val lines = when (clock.style) {
            0 -> listOf(Line("$hh:$mm", 17f, true, false), Line(date, 3.6f, false, true, 204, 1f))
            1 -> listOf(Line(hh, 19f, true, false), Line(mm, 19f, true, false, gapPct = -2.8f))
            2 -> listOf(Line(date, 4f, false, true, 204), Line("$hh:$mm", 16f, false, false))
            3 -> listOf(Line("$hh:$mm", 14f, true, false), Line(date, 4f, false, true, 204, 1f))
            else -> listOf(Line("$hh:$mm", 9f, true, true), Line(date, 2.8f, false, true, 204, 0.8f))
        }
        val color = clock.color.removePrefix("#").toInt(16)
        var top = clock.y * out.width / 466f
        val left = clock.x * out.width / 466f
        for (l in lines) {
            top += l.gapPct * scale
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = l.sizePct * scale
                typeface = Typeface.create(if (l.mono) Typeface.MONOSPACE else Typeface.SANS_SERIF, if (l.bold) Typeface.BOLD else Typeface.NORMAL)
                this.color = (l.alpha shl 24) or color
                setShadowLayer(1.2f * scale, 0f, 0f, 0x8c000000.toInt())
            }
            // leading-none: each line box is as tall as the font size; the baseline sits ~80 % down.
            cv.drawText(l.text, left, top + textBaseline(p), p)
            top += l.sizePct * scale
        }
        return out
    }

    private fun textBaseline(p: Paint): Float {
        val fm = p.fontMetrics
        val h = fm.descent - fm.ascent
        return p.textSize / 2 + (h / 2 - fm.descent)
    }
}
