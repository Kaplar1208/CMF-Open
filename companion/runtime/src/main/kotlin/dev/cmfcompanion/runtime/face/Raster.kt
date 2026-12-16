package dev.cmfcompanion.runtime.face

/** 2×3 affine matrix as in Canvas 2D: x' = a·x + c·y + e, y' = b·x + d·y + f. */
data class Matrix(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
    operator fun times(o: Matrix) = Matrix(
        a * o.a + c * o.b, b * o.a + d * o.b,
        a * o.c + c * o.d, b * o.c + d * o.d,
        a * o.e + c * o.f + e, b * o.e + d * o.f + f,
    )

    fun mapX(x: Double, y: Double) = a * x + c * y + e
    fun mapY(x: Double, y: Double) = b * x + d * y + f

    fun inverse(): Matrix? {
        val det = a * d - b * c
        if (det == 0.0 || !det.isFinite()) return null
        return Matrix(d / det, -b / det, -c / det, a / det, (c * f - d * e) / det, (b * e - a * f) / det)
    }

    companion object {
        val IDENTITY = Matrix(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
    }
}

/** A path in some coordinate space: verbs with their points. */
class PathData {
    enum class Verb { MOVE, LINE, CUBIC, CLOSE }

    val verbs = ArrayList<Verb>()
    val pts = ArrayList<Double>()

    fun isEmpty() = verbs.isEmpty()
    fun move(x: Double, y: Double) { verbs += Verb.MOVE; pts += x; pts += y }
    fun line(x: Double, y: Double) { verbs += Verb.LINE; pts += x; pts += y }
    fun cubic(x1: Double, y1: Double, x2: Double, y2: Double, x: Double, y: Double) {
        verbs += Verb.CUBIC; pts += x1; pts += y1; pts += x2; pts += y2; pts += x; pts += y
    }
    fun close() { verbs += Verb.CLOSE }

    fun transformed(m: Matrix): PathData {
        val out = PathData()
        out.verbs.addAll(verbs)
        for (i in pts.indices step 2) {
            out.pts += m.mapX(pts[i], pts[i + 1])
            out.pts += m.mapY(pts[i], pts[i + 1])
        }
        return out
    }

    /** Calls the visitor with points; [Verb.CUBIC] passes 6 values, MOVE/LINE 2, CLOSE none. */
    inline fun forEach(fn: (Verb, DoubleArray) -> Unit) {
        var p = 0
        for (v in verbs) {
            val n = when (v) { Verb.MOVE, Verb.LINE -> 2; Verb.CUBIC -> 6; Verb.CLOSE -> 0 }
            fn(v, DoubleArray(n) { pts[p + it] })
            p += n
        }
    }
}

data class Stop(val offset: Double, val argb: Int)

sealed interface Paint {
    data class Solid(val argb: Int) : Paint
    data class Linear(val x0: Double, val y0: Double, val x1: Double, val y1: Double, val stops: List<Stop>) : Paint
    data class Radial(
        val x0: Double, val y0: Double, val r0: Double,
        val x1: Double, val y1: Double, val r1: Double,
        val stops: List<Stop>,
    ) : Paint
    /** [angle] in radians from the x axis, clockwise, as createConicGradient. */
    data class Conic(val angle: Double, val x: Double, val y: Double, val stops: List<Stop>) : Paint
}

data class Shadow(val blur: Double, val argb: Int, val dx: Double, val dy: Double) {
    val visible get() = (argb ushr 24) != 0 && (blur > 0 || dx != 0.0 || dy != 0.0)
}

data class StrokeStyle(val width: Double, val cap: String, val join: String, val miter: Double, val dash: List<Double>, val dashOffset: Double)

data class FontSpec(val sizePx: Double, val weight: Int, val italic: Boolean, val family: String) {
    /** `serif`, `sans-serif` or `monospace`: the generic family the backends map to. */
    val generic: String get() = when {
        family.contains("mono", ignoreCase = true) || family.contains("courier", ignoreCase = true) -> "monospace"
        family.contains("sans", ignoreCase = true) -> "sans-serif"
        family.contains("serif", ignoreCase = true) || family.contains("times", ignoreCase = true) ||
            family.contains("georgia", ignoreCase = true) -> "serif"
        else -> "sans-serif"
    }
}

/** Everything a draw call needs besides the geometry. */
data class DrawState(val matrix: Matrix, val alpha: Double, val shadow: Shadow)

data class TextMetrics(val width: Double, val ascent: Double, val descent: Double)

/**
 * A pixel surface the Canvas 2D interpreter draws on. Paths and paints are in user space;
 * [DrawState.matrix] maps them to pixels. Implemented with android.graphics (faces module) and
 * java.awt (tests).
 */
interface Raster {
    val width: Int
    val height: Int

    fun fill(path: PathData, paint: Paint, evenOdd: Boolean, st: DrawState)
    fun stroke(path: PathData, paint: Paint, stroke: StrokeStyle, st: DrawState)
    /** Draws text with its alignment point at ([x], [y]) on the baseline already resolved. */
    fun text(text: String, x: Double, y: Double, font: FontSpec, paint: Paint, stroke: StrokeStyle?, st: DrawState)
    fun measure(text: String, font: FontSpec): TextMetrics
    /** Clears to transparent black. */
    fun clear(path: PathData, st: DrawState)

    /** Intersects the clip with [path] until the matching [restore]. */
    fun clip(path: PathData, evenOdd: Boolean, matrix: Matrix)
    fun save()
    fun restore()

    /** RGBA, not premultiplied; pixels outside the surface read as 0. */
    fun read(x: Int, y: Int, w: Int, h: Int): ByteArray
    /** Replaces pixels (no blending, no transform, no clip), as putImageData. */
    fun write(rgba: ByteArray, x: Int, y: Int, w: Int, h: Int)
    /** Draws a snapshot of the surface's own pixels, as drawImage(ctx.canvas, …). */
    fun drawSelf(sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, st: DrawState)
}
