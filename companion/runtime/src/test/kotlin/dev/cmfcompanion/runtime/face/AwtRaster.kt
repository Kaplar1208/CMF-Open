package dev.cmfcompanion.runtime.face

import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.MultipleGradientPaint
import java.awt.RadialGradientPaint
import java.awt.LinearGradientPaint
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.font.FontRenderContext
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.geom.Area
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.image.BufferedImage

/** [Raster] on java.awt, for rendering faces in JVM tests. Shadows are not drawn. */
class AwtRaster(override val width: Int = FaceHost.SIZE, override val height: Int = FaceHost.SIZE) : Raster {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    private var clip: Shape? = null
    private val clips = ArrayDeque<Shape?>()
    private val frc = FontRenderContext(null, true, true)

    private fun graphics(st: DrawState?): Graphics2D {
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
        clip?.let { g.clip = it }
        if (st != null) {
            val m = st.matrix
            g.transform = AffineTransform(m.a, m.b, m.c, m.d, m.e, m.f)
            g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, st.alpha.toFloat())
        }
        return g
    }

    private fun shape(p: PathData, evenOdd: Boolean = false): Path2D.Double {
        val s = Path2D.Double(if (evenOdd) Path2D.WIND_EVEN_ODD else Path2D.WIND_NON_ZERO)
        p.forEach { v, a ->
            when (v) {
                PathData.Verb.MOVE -> s.moveTo(a[0], a[1])
                PathData.Verb.LINE -> s.lineTo(a[0], a[1])
                PathData.Verb.CUBIC -> s.curveTo(a[0], a[1], a[2], a[3], a[4], a[5])
                PathData.Verb.CLOSE -> s.closePath()
            }
        }
        return s
    }

    private fun stops(stops: List<Stop>, map: (Double) -> Double = { it }): Pair<FloatArray, Array<Color>> {
        val f = FloatArray(stops.size)
        var last = -1f
        stops.forEachIndexed { i, s ->
            var v = map(s.offset).toFloat().coerceIn(0f, 1f)
            if (v <= last) v = minOf(1f, last + 1e-4f)
            if (v <= last) v = last // at 1.0 already: AWT needs strictly increasing, handled below
            f[i] = v
            last = v
        }
        // Drop stops that could not be made strictly increasing.
        val keep = f.indices.filter { it == 0 || f[it] > f[it - 1] }
        return FloatArray(keep.size) { f[keep[it]] } to Array(keep.size) { Color(stops[keep[it]].argb, true) }
    }

    private fun awtPaint(p: Paint): java.awt.Paint? = when (p) {
        is Paint.Solid -> Color(p.argb, true)
        is Paint.Linear -> {
            if (p.stops.size == 1) Color(p.stops[0].argb, true)
            else if (p.x0 == p.x1 && p.y0 == p.y1) null
            else {
                val (f, c) = stops(p.stops)
                if (f.size < 2) Color(c[0].rgb, true)
                else LinearGradientPaint(Point2D.Double(p.x0, p.y0), Point2D.Double(p.x1, p.y1), f, c, MultipleGradientPaint.CycleMethod.NO_CYCLE)
            }
        }
        is Paint.Radial -> {
            if (p.stops.size == 1 || p.r1 <= 0) Color(p.stops.last().argb, true)
            else {
                val (f, c) = stops(p.stops) { t -> (p.r0 + t * (p.r1 - p.r0)) / p.r1 }
                if (f.size < 2) Color(c[0].rgb, true)
                else RadialGradientPaint(
                    Point2D.Double(p.x1, p.y1), p.r1.toFloat(), Point2D.Double(p.x1, p.y1), f, c,
                    MultipleGradientPaint.CycleMethod.NO_CYCLE,
                )
            }
        }
        is Paint.Conic -> Color(p.stops.first().argb, true)
    }

    private fun awtStroke(s: StrokeStyle) = BasicStroke(
        s.width.toFloat(),
        when (s.cap) { "round" -> BasicStroke.CAP_ROUND; "square" -> BasicStroke.CAP_SQUARE; else -> BasicStroke.CAP_BUTT },
        when (s.join) { "round" -> BasicStroke.JOIN_ROUND; "bevel" -> BasicStroke.JOIN_BEVEL; else -> BasicStroke.JOIN_MITER },
        maxOf(1f, s.miter.toFloat()),
        s.dash.takeIf { d -> d.isNotEmpty() && d.any { it > 0 } }?.map { it.toFloat() }?.toFloatArray(),
        s.dashOffset.toFloat(),
    )

    override fun fill(path: PathData, paint: Paint, evenOdd: Boolean, st: DrawState) {
        val p = awtPaint(paint) ?: return
        val g = graphics(st)
        g.paint = p
        g.fill(shape(path, evenOdd))
        g.dispose()
    }

    override fun stroke(path: PathData, paint: Paint, stroke: StrokeStyle, st: DrawState) {
        val p = awtPaint(paint) ?: return
        val g = graphics(st)
        g.paint = p
        g.stroke = awtStroke(stroke)
        g.draw(shape(path))
        g.dispose()
    }

    private fun awtFont(f: FontSpec): Font {
        val name = when (f.generic) { "serif" -> Font.SERIF; "monospace" -> Font.MONOSPACED; else -> Font.SANS_SERIF }
        val style = (if (f.weight >= 600) Font.BOLD else Font.PLAIN) or (if (f.italic) Font.ITALIC else 0)
        return Font(name, style, 1).deriveFont(f.sizePx.toFloat())
    }

    override fun text(text: String, x: Double, y: Double, font: FontSpec, paint: Paint, stroke: StrokeStyle?, st: DrawState) {
        val p = awtPaint(paint) ?: return
        val g = graphics(st)
        g.paint = p
        val layout = TextLayout(text, awtFont(font), g.fontRenderContext)
        if (stroke == null) {
            layout.draw(g, x.toFloat(), y.toFloat())
        } else {
            g.stroke = awtStroke(stroke)
            g.draw(layout.getOutline(AffineTransform.getTranslateInstance(x, y)))
        }
        g.dispose()
    }

    override fun measure(text: String, font: FontSpec): TextMetrics {
        if (text.isEmpty()) return TextMetrics(0.0, font.sizePx * 0.8, font.sizePx * 0.2)
        val layout = TextLayout(text, awtFont(font), frc)
        return TextMetrics(layout.advance.toDouble(), layout.ascent.toDouble(), layout.descent.toDouble())
    }

    override fun clear(path: PathData, st: DrawState) {
        val g = graphics(st)
        g.composite = AlphaComposite.Clear
        g.fill(shape(path))
        g.dispose()
    }

    override fun clip(path: PathData, evenOdd: Boolean, matrix: Matrix) {
        val dev = AffineTransform(matrix.a, matrix.b, matrix.c, matrix.d, matrix.e, matrix.f)
            .createTransformedShape(shape(path, evenOdd))
        clip = clip?.let { Area(it).apply { intersect(Area(dev)) } } ?: dev
    }

    override fun save() { clips.addLast(clip) }
    override fun restore() { if (clips.isNotEmpty()) clip = clips.removeLast() }

    override fun read(x: Int, y: Int, w: Int, h: Int): ByteArray {
        val out = ByteArray(maxOf(0, w * h * 4))
        for (j in 0 until h) for (i in 0 until w) {
            val px = x + i; val py = y + j
            if (px !in 0 until width || py !in 0 until height) continue
            val c = image.getRGB(px, py) // non-premultiplied ARGB
            val o = (j * w + i) * 4
            out[o] = (c shr 16).toByte(); out[o + 1] = (c shr 8).toByte(); out[o + 2] = c.toByte(); out[o + 3] = (c ushr 24).toByte()
        }
        return out
    }

    override fun write(rgba: ByteArray, x: Int, y: Int, w: Int, h: Int) {
        for (j in 0 until h) for (i in 0 until w) {
            val px = x + i; val py = y + j
            if (px !in 0 until width || py !in 0 until height) continue
            val o = (j * w + i) * 4
            fun b(k: Int) = rgba[o + k].toInt() and 0xff
            image.setRGB(px, py, (b(3) shl 24) or (b(0) shl 16) or (b(1) shl 8) or b(2))
        }
    }

    override fun drawSelf(sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, st: DrawState) {
        val copy = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        copy.createGraphics().apply { drawImage(image, 0, 0, null); dispose() }
        val g = graphics(st)
        g.drawImage(
            copy, dx.toInt(), dy.toInt(), (dx + dw).toInt(), (dy + dh).toInt(),
            sx.toInt(), sy.toInt(), (sx + sw).toInt(), (sy + sh).toInt(), null,
        )
        g.dispose()
    }
}
