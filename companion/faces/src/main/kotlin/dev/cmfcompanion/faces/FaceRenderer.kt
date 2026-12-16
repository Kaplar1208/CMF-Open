package dev.cmfcompanion.faces

import android.graphics.Bitmap
import dev.cmfcompanion.core.watchface.PhotoDial
import dev.cmfcompanion.core.watchface.Rgba
import dev.cmfcompanion.runtime.face.FaceHost
import dev.cmfcompanion.runtime.face.FaceManifest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** A face drawn for the watch: the full screen image and what to upload. */
class RenderedFace(val manifest: FaceManifest, val bitmap: Bitmap) {
    /** The photo dial container: the 466 px image plus its 270 px thumbnail, RGB565 with the round mask. */
    fun dialBlob(): ByteArray {
        val thumb = Bitmap.createScaledBitmap(bitmap, FaceRenderer.THUMB, FaceRenderer.THUMB, true)
        return PhotoDial.build(rgba(bitmap), rgba(thumb)).also { thumb.recycle() }
    }

    /** What the watch will show: RGB565 with the round mask, back to a bitmap for previews. */
    fun preview(): Bitmap {
        val img = PhotoDial.fromRgb565(PhotoDial.toRgb565(rgba(bitmap)), bitmap.width, bitmap.height)
        val px = IntArray(img.width * img.height) { i ->
            val o = i * 4
            fun b(k: Int) = img.data[o + k].toInt() and 0xff
            (0xff shl 24) or (b(0) shl 16) or (b(1) shl 8) or b(2)
        }
        return Bitmap.createBitmap(px, img.width, img.height, Bitmap.Config.ARGB_8888)
    }

    companion object {
        fun rgba(b: Bitmap): Rgba {
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            val out = Rgba(b.width, b.height)
            for (i in px.indices) {
                val c = px[i]
                val o = i * 4
                out.data[o] = (c shr 16).toByte(); out.data[o + 1] = (c shr 8).toByte()
                out.data[o + 2] = c.toByte(); out.data[o + 3] = (c ushr 24).toByte()
            }
            return out
        }
    }
}

/**
 * Draws cmfkit JS watch faces (the contract of the faces in web/public/faces) with the Canvas 2D shim of
 * `runtime` over android.graphics. Design: custom/companion/DESIGN.md, section 3.5.
 */
object FaceRenderer {
    const val SIZE = FaceHost.SIZE
    const val THUMB = 270

    suspend fun render(
        source: String,
        settings: Map<String, JsonElement> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
        data: JsonObject = JsonObject(emptyMap()),
    ): RenderedFace {
        val raster = AndroidRaster(SIZE, SIZE)
        val m = FaceHost.render(source, raster, settings, nowMs, data)
        return RenderedFace(m, raster.bitmap)
    }
}
