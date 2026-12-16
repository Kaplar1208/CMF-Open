package dev.cmfcompanion.faces

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.Build
import dev.cmfcompanion.runtime.face.DrawState
import dev.cmfcompanion.runtime.face.FontSpec
import dev.cmfcompanion.runtime.face.Matrix
import dev.cmfcompanion.runtime.face.Paint
import dev.cmfcompanion.runtime.face.PathData
import dev.cmfcompanion.runtime.face.Raster
import dev.cmfcompanion.runtime.face.Stop
import dev.cmfcompanion.runtime.face.StrokeStyle
import dev.cmfcompanion.runtime.face.TextMetrics
import android.graphics.Matrix as AMatrix
import android.graphics.Paint as APaint

/** [Raster] on android.graphics: a software ARGB_8888 bitmap. */
class AndroidRaster(override val width: Int, override val height: Int) : Raster {
    val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val typefaces = HashMap<FontSpec, Typeface>()

    private fun matrix(m: Matrix) = AMatrix().apply {
        setValues(floatArrayOf(m.a.toFloat(), m.c.toFloat(), m.e.toFloat(), m.b.toFloat(), m.d.toFloat(), m.f.toFloat(), 0f, 0f, 1f))
    }

    private fun path(p: PathData, evenOdd: Boolean = false) = Path().apply {
        fillType = if (evenOdd) Path.FillType.EVEN_ODD else Path.FillType.WINDING
        p.forEach { v, a ->
            when (v) {
                PathData.Verb.MOVE -> moveTo(a[0].toFloat(), a[1].toFloat())
                PathData.Verb.LINE -> lineTo(a[0].toFloat(), a[1].toFloat())
                PathData.Verb.CUBIC -> cubicTo(a[0].toFloat(), a[1].toFloat(), a[2].toFloat(), a[3].toFloat(), a[4].toFloat(), a[5].toFloat())
                PathData.Verb.CLOSE -> close()
            }
        }
    }

    private fun colors(stops: List<Stop>) = IntArray(stops.size) { stops[it].argb }

    /** A paint for [p] with globalAlpha and the shadow applied, or null when nothing would show. */
    private fun paint(p: Paint, st: DrawState): APaint? {
        val out = APaint(APaint.ANTI_ALIAS_FLAG or APaint.DITHER_FLAG)
        when (p) {
            is Paint.Solid -> {
                val a = ((p.argb ushr 24) * st.alpha).toInt()
                if (a == 0 && !st.shadow.visible) return null
                out.color = (a shl 24) or (p.argb and 0xffffff)
            }
            is Paint.Linear -> {
                out.shader = if (p.stops.size == 1) null else if (p.x0 == p.x1 && p.y0 == p.y1) return null
                else LinearGradient(
                    p.x0.toFloat(), p.y0.toFloat(), p.x1.toFloat(), p.y1.toFloat(),
                    colors(p.stops), FloatArray(p.stops.size) { p.stops[it].offset.toFloat() }, Shader.TileMode.CLAMP,
                )
                if (p.stops.size == 1) out.color = p.stops[0].argb
                out.alpha = (out.alpha * st.alpha).toInt()
            }
            is Paint.Radial -> {
                if (p.r1 <= 0 || p.stops.size == 1) {
                    out.color = p.stops.last().argb
                } else {
                    // One circle (the outer one): stops are remapped so r0 maps to its offset.
                    val pos = FloatArray(p.stops.size) { ((p.r0 + p.stops[it].offset * (p.r1 - p.r0)) / p.r1).toFloat().coerceIn(0f, 1f) }
                    out.shader = RadialGradient(p.x1.toFloat(), p.y1.toFloat(), p.r1.toFloat(), colors(p.stops), pos, Shader.TileMode.CLAMP)
                }
                out.alpha = (out.alpha * st.alpha).toInt()
            }
            is Paint.Conic -> {
                if (p.stops.size == 1) {
                    out.color = p.stops[0].argb
                } else {
                    val g = SweepGradient(p.x.toFloat(), p.y.toFloat(), colors(p.stops), FloatArray(p.stops.size) { p.stops[it].offset.toFloat() })
                    g.setLocalMatrix(AMatrix().apply { setRotate(Math.toDegrees(p.angle).toFloat(), p.x.toFloat(), p.y.toFloat()) })
                    out.shader = g
                }
                out.alpha = (out.alpha * st.alpha).toInt()
            }
        }
        val sh = st.shadow
        if (sh.visible) {
            // Canvas 2D blurs with sigma = shadowBlur / 2; Android takes a radius (sigma ≈ 0.57735·r + 0.5).
            val radius = maxOf(0.1, (sh.blur / 2 - 0.5) / 0.57735).toFloat()
            val a = ((sh.argb ushr 24) * st.alpha).toInt()
            out.setShadowLayer(radius, sh.dx.toFloat(), sh.dy.toFloat(), (a shl 24) or (sh.argb and 0xffffff))
        }
        return out
    }

    private fun applyStroke(out: APaint, s: StrokeStyle) {
        out.style = APaint.Style.STROKE
        out.strokeWidth = s.width.toFloat()
        out.strokeCap = when (s.cap) { "round" -> APaint.Cap.ROUND; "square" -> APaint.Cap.SQUARE; else -> APaint.Cap.BUTT }
        out.strokeJoin = when (s.join) { "round" -> APaint.Join.ROUND; "bevel" -> APaint.Join.BEVEL; else -> APaint.Join.MITER }
        out.strokeMiter = s.miter.toFloat()
        if (s.dash.isNotEmpty() && s.dash.any { it > 0 }) {
            out.pathEffect = DashPathEffect(FloatArray(s.dash.size) { s.dash[it].toFloat() }, s.dashOffset.toFloat())
        }
    }

    private inline fun transformed(m: Matrix, block: () -> Unit) {
        val n = canvas.save()
        canvas.concat(matrix(m))
        try { block() } finally { canvas.restoreToCount(n) }
    }

    override fun fill(path: PathData, paint: Paint, evenOdd: Boolean, st: DrawState) {
        val p = paint(paint, st) ?: return
        transformed(st.matrix) { canvas.drawPath(path(path, evenOdd), p) }
    }

    override fun stroke(path: PathData, paint: Paint, stroke: StrokeStyle, st: DrawState) {
        val p = paint(paint, st) ?: return
        applyStroke(p, stroke)
        transformed(st.matrix) { canvas.drawPath(path(path), p) }
    }

    private fun typeface(f: FontSpec): Typeface = typefaces.getOrPut(f) {
        val family = when (f.generic) { "serif" -> Typeface.SERIF; "monospace" -> Typeface.MONOSPACE; else -> Typeface.SANS_SERIF }
        if (Build.VERSION.SDK_INT >= 28) {
            Typeface.create(family, f.weight.coerceIn(1, 1000), f.italic)
        } else {
            val bold = f.weight >= 600
            Typeface.create(family, when {
                bold && f.italic -> Typeface.BOLD_ITALIC
                bold -> Typeface.BOLD
                f.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            })
        }
    }

    private fun textPaint(f: FontSpec, base: APaint = APaint(APaint.ANTI_ALIAS_FLAG)) = base.apply {
        typeface = typeface(f)
        textSize = f.sizePx.toFloat()
        isSubpixelText = true
    }

    override fun text(text: String, x: Double, y: Double, font: FontSpec, paint: Paint, stroke: StrokeStyle?, st: DrawState) {
        val p = paint(paint, st) ?: return
        textPaint(font, p)
        if (stroke != null) applyStroke(p, stroke)
        transformed(st.matrix) { canvas.drawText(text, x.toFloat(), y.toFloat(), p) }
    }

    override fun measure(text: String, font: FontSpec): TextMetrics {
        val p = textPaint(font)
        val fm = p.fontMetrics
        return TextMetrics(p.measureText(text).toDouble(), -fm.ascent.toDouble(), fm.descent.toDouble())
    }

    override fun clear(path: PathData, st: DrawState) {
        val p = APaint(APaint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        transformed(st.matrix) { canvas.drawPath(path(path), p) }
    }

    override fun clip(path: PathData, evenOdd: Boolean, matrix: Matrix) {
        val dev = path(path, evenOdd)
        dev.transform(matrix(matrix))
        canvas.clipPath(dev)
    }

    override fun save() { canvas.save() }
    override fun restore() { if (canvas.saveCount > 1) canvas.restore() }

    override fun read(x: Int, y: Int, w: Int, h: Int): ByteArray {
        val out = ByteArray(maxOf(0, w * h * 4))
        val x0 = maxOf(x, 0); val y0 = maxOf(y, 0)
        val x1 = minOf(x + w, width); val y1 = minOf(y + h, height)
        if (x1 <= x0 || y1 <= y0) return out
        val cw = x1 - x0
        val row = IntArray(cw)
        for (py in y0 until y1) {
            bitmap.getPixels(row, 0, cw, x0, py, cw, 1) // unpremultiplied ARGB
            var o = ((py - y) * w + (x0 - x)) * 4
            for (c in row) {
                out[o] = (c shr 16).toByte(); out[o + 1] = (c shr 8).toByte(); out[o + 2] = c.toByte(); out[o + 3] = (c ushr 24).toByte()
                o += 4
            }
        }
        return out
    }

    override fun write(rgba: ByteArray, x: Int, y: Int, w: Int, h: Int) {
        val x0 = maxOf(x, 0); val y0 = maxOf(y, 0)
        val x1 = minOf(x + w, width); val y1 = minOf(y + h, height)
        if (x1 <= x0 || y1 <= y0) return
        val cw = x1 - x0
        val row = IntArray(cw)
        for (py in y0 until y1) {
            var o = ((py - y) * w + (x0 - x)) * 4
            for (i in 0 until cw) {
                fun b(k: Int) = rgba[o + k].toInt() and 0xff
                row[i] = (b(3) shl 24) or (b(0) shl 16) or (b(1) shl 8) or b(2)
                o += 4
            }
            bitmap.setPixels(row, 0, cw, x0, py, cw, 1)
        }
    }

    override fun drawSelf(sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, st: DrawState) {
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val p = APaint(APaint.FILTER_BITMAP_FLAG).apply { alpha = (255 * st.alpha).toInt() }
        transformed(st.matrix) {
            canvas.drawBitmap(
                copy,
                Rect(sx.toInt(), sy.toInt(), (sx + sw).toInt(), (sy + sh).toInt()),
                RectF(dx.toFloat(), dy.toFloat(), (dx + dw).toFloat(), (dy + dh).toFloat()),
                p,
            )
        }
        copy.recycle()
    }
}
