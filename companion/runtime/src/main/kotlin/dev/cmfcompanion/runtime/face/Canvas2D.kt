package dev.cmfcompanion.runtime.face

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/**
 * Replays the commands recorded by `face-prelude.js` on a [Raster], with Canvas 2D semantics:
 * the state stack, the current transform, a path kept in device space (points are transformed
 * when added, as the spec says) and gradients whose stops can still change until they are used.
 */
class Canvas2D(val raster: Raster) {
    private data class State(
        var matrix: Matrix = Matrix.IDENTITY,
        var fill: Any = Paint.Solid(0xff000000.toInt()), // Paint or a gradient id (Int)
        var stroke: Any = Paint.Solid(0xff000000.toInt()),
        var lineWidth: Double = 1.0,
        var cap: String = "butt",
        var join: String = "miter",
        var miter: Double = 10.0,
        var dash: List<Double> = emptyList(),
        var dashOffset: Double = 0.0,
        var font: FontSpec = Css.DEFAULT_FONT,
        var align: String = "start",
        var baseline: String = "alphabetic",
        var alpha: Double = 1.0,
        var shadowBlur: Double = 0.0,
        var shadowColor: Int = 0,
        var shadowX: Double = 0.0,
        var shadowY: Double = 0.0,
    )

    private sealed class Gradient {
        val stops = ArrayList<Stop>()
        class Linear(val v: DoubleArray) : Gradient()
        class Radial(val v: DoubleArray) : Gradient()
        class Conic(val v: DoubleArray) : Gradient()
    }

    private var s = State()
    private val stack = ArrayList<State>()
    private val gradients = HashMap<Int, Gradient>()
    private var path = PathData() // device space
    private var hasCurrent = false
    private var curX = 0.0 // device space
    private var curY = 0.0
    private var subStartX = 0.0
    private var subStartY = 0.0

    val font: FontSpec get() = s.font
    val matrix: Matrix get() = s.matrix

    fun run(json: String) {
        val ops = Json.parseToJsonElement(json) as JsonArray
        for (op in ops) exec(op as JsonArray)
    }

    private fun JsonArray.d(i: Int): Double = (get(i) as JsonPrimitive).doubleOrNull ?: Double.NaN
    private fun JsonArray.str(i: Int): String = (get(i) as JsonPrimitive).contentOrNull ?: ""

    private fun exec(op: JsonArray) {
        when (op.str(0)) {
            "p" -> prop(op.str(1), op[2])
            "sv" -> { stack += s.copy(); raster.save() }
            "rs" -> if (stack.isNotEmpty()) { s = stack.removeAt(stack.size - 1); raster.restore() }
            "tf" -> s.matrix = s.matrix * Matrix(op.d(1), op.d(2), op.d(3), op.d(4), op.d(5), op.d(6))
            "st" -> s.matrix = Matrix(op.d(1), op.d(2), op.d(3), op.d(4), op.d(5), op.d(6))
            "bp" -> { path = PathData(); hasCurrent = false }
            "z" -> if (hasCurrent) { path.close(); curX = subStartX; curY = subStartY }
            "m" -> moveTo(op.d(1), op.d(2))
            "l" -> lineTo(op.d(1), op.d(2))
            "c" -> cubicTo(op.d(1), op.d(2), op.d(3), op.d(4), op.d(5), op.d(6))
            "q" -> quadTo(op.d(1), op.d(2), op.d(3), op.d(4))
            "a" -> ellipse(op.d(1), op.d(2), op.d(3), op.d(3), 0.0, op.d(4), op.d(5), op.bool(6))
            "e" -> ellipse(op.d(1), op.d(2), op.d(3), op.d(4), op.d(5), op.d(6), op.d(7), op.bool(8))
            "at" -> arcTo(op.d(1), op.d(2), op.d(3), op.d(4), op.d(5))
            "r" -> rect(op.d(1), op.d(2), op.d(3), op.d(4))
            "rr" -> roundRect(op.d(1), op.d(2), op.d(3), op.d(4), (op[5] as JsonArray).map { (it as JsonPrimitive).doubleOrNull ?: 0.0 })
            "f" -> fill(op.str(1) == "evenodd")
            "s" -> stroke()
            "clip" -> clip(op.str(1) == "evenodd")
            "fr" -> withRect(op) { raster.fill(it, paintOf(s.fill), false, drawState()) }
            "sr" -> withRect(op) { raster.stroke(it, paintOf(s.stroke), strokeStyle(), drawState()) }
            "cr" -> withRect(op) { raster.clear(it, DrawState(s.matrix, 1.0, NO_SHADOW)) }
            "ft" -> text(op.str(1), op.d(2), op.d(3), stroke = false)
            "stt" -> text(op.str(1), op.d(2), op.d(3), stroke = true)
            "dash" -> s.dash = (op[1] as JsonArray).map { (it as JsonPrimitive).double }
            "lg" -> gradients[(op[1] as JsonPrimitive).int] = Gradient.Linear(DoubleArray(4) { op.d(2 + it) })
            "rg" -> gradients[(op[1] as JsonPrimitive).int] = Gradient.Radial(DoubleArray(6) { op.d(2 + it) })
            "cg" -> gradients[(op[1] as JsonPrimitive).int] = Gradient.Conic(DoubleArray(3) { op.d(2 + it) })
            "gs" -> {
                val g = gradients[(op[1] as JsonPrimitive).int] ?: return
                val c = Css.color(op.str(3)) ?: return
                g.stops += Stop(op.d(2), c)
            }
            "di" -> raster.drawSelf(op.d(1), op.d(2), op.d(3), op.d(4), op.d(5), op.d(6), op.d(7), op.d(8), drawState())
            else -> Unit
        }
    }

    private fun JsonArray.bool(i: Int) = (getOrNull(i) as? JsonPrimitive)?.booleanOrNull ?: false

    private fun prop(name: String, v: JsonElement) {
        val str = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
        val n = (v as? JsonPrimitive)?.doubleOrNull
        when (name) {
            "fillStyle", "strokeStyle" -> {
                val value: Any = when {
                    v is JsonObject -> (v["g"] as? JsonPrimitive)?.int ?: return
                    str != null -> Paint.Solid(Css.color(str) ?: return)
                    else -> return
                }
                if (name == "fillStyle") s.fill = value else s.stroke = value
            }
            "lineWidth" -> n?.let { s.lineWidth = it }
            "lineCap" -> str?.takeIf { it in setOf("butt", "round", "square") }?.let { s.cap = it }
            "lineJoin" -> str?.takeIf { it in setOf("miter", "round", "bevel") }?.let { s.join = it }
            "miterLimit" -> n?.let { s.miter = it }
            "lineDashOffset" -> n?.let { s.dashOffset = it }
            "font" -> str?.let { Css.font(it) }?.let { s.font = it }
            "textAlign" -> str?.let { s.align = it }
            "textBaseline" -> str?.let { s.baseline = it }
            "globalAlpha" -> n?.let { s.alpha = it }
            "shadowBlur" -> n?.let { s.shadowBlur = it }
            "shadowColor" -> str?.let { Css.color(it) }?.let { s.shadowColor = it }
            "shadowOffsetX" -> n?.let { s.shadowX = it }
            "shadowOffsetY" -> n?.let { s.shadowY = it }
            else -> Unit // composite modes, filters, smoothing: not used by the faces
        }
    }

    private fun paintOf(style: Any): Paint {
        if (style is Paint) return style
        val g = gradients[style as Int] ?: return Paint.Solid(0)
        val stops = g.stops.sortedBy { it.offset }.ifEmpty { return Paint.Solid(0) }
        return when (g) {
            is Gradient.Linear -> Paint.Linear(g.v[0], g.v[1], g.v[2], g.v[3], stops)
            is Gradient.Radial -> Paint.Radial(g.v[0], g.v[1], g.v[2], g.v[3], g.v[4], g.v[5], stops)
            is Gradient.Conic -> Paint.Conic(g.v[0], g.v[1], g.v[2], stops)
        }
    }

    private fun drawState() = DrawState(
        s.matrix, s.alpha.coerceIn(0.0, 1.0),
        Shadow(s.shadowBlur, s.shadowColor, s.shadowX, s.shadowY).let { if (it.visible) it else NO_SHADOW },
    )

    private fun strokeStyle() = StrokeStyle(s.lineWidth, s.cap, s.join, s.miter, s.dash, s.dashOffset)

    /** The current path in user space, or null when the transform cannot be inverted. */
    private fun userPath(): PathData? = s.matrix.inverse()?.let { path.transformed(it) }

    private fun fill(evenOdd: Boolean) {
        val p = userPath() ?: return
        if (!p.isEmpty()) raster.fill(p, paintOf(s.fill), evenOdd, drawState())
    }

    private fun stroke() {
        val p = userPath() ?: return
        if (!p.isEmpty()) raster.stroke(p, paintOf(s.stroke), strokeStyle(), drawState())
    }

    private fun clip(evenOdd: Boolean) {
        val p = userPath() ?: return
        raster.clip(p, evenOdd, s.matrix)
    }

    private inline fun withRect(op: JsonArray, draw: (PathData) -> Unit) {
        val x = op.d(1); val y = op.d(2); val w = op.d(3); val h = op.d(4)
        if (w == 0.0 && h == 0.0) return
        val p = PathData()
        p.move(x, y); p.line(x + w, y); p.line(x + w, y + h); p.line(x, y + h); p.close()
        draw(p)
    }

    // ---- path building (device space) -----------------------------------------------------

    private fun dev(x: Double, y: Double) = s.matrix.mapX(x, y) to s.matrix.mapY(x, y)

    private fun moveTo(x: Double, y: Double) {
        val (dx, dy) = dev(x, y)
        path.move(dx, dy)
        curX = dx; curY = dy; subStartX = dx; subStartY = dy
        hasCurrent = true
    }

    private fun lineTo(x: Double, y: Double) {
        if (!hasCurrent) return moveTo(x, y)
        val (dx, dy) = dev(x, y)
        path.line(dx, dy)
        curX = dx; curY = dy
    }

    private fun cubicTo(x1: Double, y1: Double, x2: Double, y2: Double, x: Double, y: Double) {
        if (!hasCurrent) moveTo(x1, y1)
        val (a, b) = dev(x1, y1)
        val (c, d) = dev(x2, y2)
        val (e, f) = dev(x, y)
        path.cubic(a, b, c, d, e, f)
        curX = e; curY = f
    }

    private fun quadTo(cx: Double, cy: Double, x: Double, y: Double) {
        if (!hasCurrent) moveTo(cx, cy)
        val inv = s.matrix.inverse() ?: return
        val px = inv.mapX(curX, curY)
        val py = inv.mapY(curX, curY)
        cubicTo(px + 2.0 / 3 * (cx - px), py + 2.0 / 3 * (cy - py), x + 2.0 / 3 * (cx - x), y + 2.0 / 3 * (cy - y), x, y)
    }

    private fun rect(x: Double, y: Double, w: Double, h: Double) {
        moveTo(x, y); lineTo(x + w, y); lineTo(x + w, y + h); lineTo(x, y + h)
        path.close()
        moveTo(x, y)
    }

    private fun roundRect(x: Double, y: Double, w: Double, h: Double, radii: List<Double>) {
        val r = when (radii.size) {
            0 -> listOf(0.0, 0.0, 0.0, 0.0)
            1 -> List(4) { radii[0] }
            2 -> listOf(radii[0], radii[1], radii[0], radii[1])
            3 -> listOf(radii[0], radii[1], radii[2], radii[1])
            else -> radii.take(4)
        }.map { abs(it) }
        // Scale radii down when they do not fit, as the spec does.
        val f = listOf(
            abs(w) / (r[0] + r[1]), abs(w) / (r[2] + r[3]), abs(h) / (r[0] + r[3]), abs(h) / (r[1] + r[2]),
        ).filter { it.isFinite() }.minOrNull()?.coerceAtMost(1.0) ?: 1.0
        val (tl, tr, br, bl) = r.map { it * f }
        moveTo(x + tl, y)
        lineTo(x + w - tr, y)
        if (tr > 0) ellipse(x + w - tr, y + tr, tr, tr, 0.0, -PI / 2, 0.0, false)
        lineTo(x + w, y + h - br)
        if (br > 0) ellipse(x + w - br, y + h - br, br, br, 0.0, 0.0, PI / 2, false)
        lineTo(x + bl, y + h)
        if (bl > 0) ellipse(x + bl, y + h - bl, bl, bl, 0.0, PI / 2, PI, false)
        lineTo(x, y + tl)
        if (tl > 0) ellipse(x + tl, y + tl, tl, tl, 0.0, PI, 1.5 * PI, false)
        path.close()
        moveTo(x, y)
    }

    private fun ellipse(cx: Double, cy: Double, rx: Double, ry: Double, rot: Double, start: Double, end: Double, ccw: Boolean) {
        val tau = 2 * PI
        val sweep = if (!ccw) {
            val d = end - start
            if (d >= tau) tau else ((d % tau) + tau) % tau
        } else {
            val d = start - end
            if (d >= tau) -tau else -(((d % tau) + tau) % tau)
        }
        arcSegments(cx, cy, rx, ry, rot, start, sweep, connect = true)
    }

    /** Appends an elliptical arc as cubic Béziers (≤ 90° each), user-space parameters. */
    private fun arcSegments(cx: Double, cy: Double, rx: Double, ry: Double, rot: Double, start: Double, sweep: Double, connect: Boolean) {
        val cr = cos(rot)
        val sr = sin(rot)
        fun px(t: Double, ux: Double = cos(t), uy: Double = sin(t)) = cx + rx * ux * cr - ry * uy * sr
        fun py(t: Double, ux: Double = cos(t), uy: Double = sin(t)) = cy + rx * ux * sr + ry * uy * cr
        val x0 = px(start)
        val y0 = py(start)
        if (connect && hasCurrent) lineTo(x0, y0) else moveTo(x0, y0)
        if (sweep == 0.0) return
        val n = ceil(abs(sweep) / (PI / 2) - 1e-9).toInt().coerceAtLeast(1)
        val step = sweep / n
        val k = 4.0 / 3.0 * tan(step / 4)
        var a = start
        repeat(n) {
            val b = a + step
            val ca = cos(a); val sa = sin(a); val cb = cos(b); val sb = sin(b)
            val c1x = ca - k * sa; val c1y = sa + k * ca
            val c2x = cb + k * sb; val c2y = sb - k * cb
            cubicTo(
                px(0.0, c1x, c1y), py(0.0, c1x, c1y),
                px(0.0, c2x, c2y), py(0.0, c2x, c2y),
                px(b), py(b),
            )
            a = b
        }
    }

    private fun arcTo(x1: Double, y1: Double, x2: Double, y2: Double, r: Double) {
        if (!hasCurrent) moveTo(x1, y1)
        val inv = s.matrix.inverse() ?: return
        val x0 = inv.mapX(curX, curY)
        val y0 = inv.mapY(curX, curY)
        val v1x = x0 - x1; val v1y = y0 - y1
        val v2x = x2 - x1; val v2y = y2 - y1
        val l1 = hypot(v1x, v1y); val l2 = hypot(v2x, v2y)
        val cross = v1x * v2y - v1y * v2x
        if (r == 0.0 || l1 == 0.0 || l2 == 0.0 || abs(cross) < 1e-12) return lineTo(x1, y1)
        val cosT = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1.0, 1.0)
        val theta = acos(cosT)
        val dist = r / tan(theta / 2)
        val t1x = x1 + v1x / l1 * dist; val t1y = y1 + v1y / l1 * dist
        val t2x = x1 + v2x / l2 * dist; val t2y = y1 + v2y / l2 * dist
        val bx = v1x / l1 + v2x / l2; val by = v1y / l1 + v2y / l2
        val bl = hypot(bx, by)
        val cd = r / sin(theta / 2)
        val cx = x1 + bx / bl * cd; val cy = y1 + by / bl * cd
        val a1 = atan2(t1y - cy, t1x - cx)
        val a2 = atan2(t2y - cy, t2x - cx)
        var d = a2 - a1
        while (d > PI) d -= 2 * PI
        while (d <= -PI) d += 2 * PI
        lineTo(t1x, t1y)
        arcSegments(cx, cy, r, r, 0.0, a1, d, connect = true)
    }

    // ---- text ---------------------------------------------------------------------------

    private fun text(t: String, x: Double, y: Double, stroke: Boolean) {
        if (t.isEmpty()) return
        val m = raster.measure(t, s.font)
        val ax = when (s.align) {
            "center" -> x - m.width / 2
            "right", "end" -> x - m.width
            else -> x
        }
        val ay = when (s.baseline) {
            "middle" -> y + (m.ascent - m.descent) / 2
            "top" -> y + m.ascent
            "hanging" -> y + m.ascent * 0.8
            "bottom", "ideographic" -> y - m.descent
            else -> y
        }
        val paint = paintOf(if (stroke) s.stroke else s.fill)
        raster.text(t, ax, ay, s.font, paint, if (stroke) strokeStyle() else null, drawState())
    }

    fun measureJson(font: FontSpec, text: String): String {
        val m = raster.measure(text, font)
        return """{"width":${m.width},"ascent":${m.ascent},"descent":${m.descent}}"""
    }

    companion object {
        val NO_SHADOW = Shadow(0.0, 0, 0.0, 0.0)
    }
}
