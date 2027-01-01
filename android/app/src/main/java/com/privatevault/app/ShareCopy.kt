package com.privatevault.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// The copy a recipient sees (docs/PHASE5C1_DESIGN.md Section 8.3, D-080):
// the photo decoded from the vault and scaled to the 2560 limit while the
// approval screen is open (the vault is needed), then the watermark and the
// JPEG encoding after Allow (no vault). The platform encoder writes no APP1
// segment, so the copy carries no EXIF. Nothing here logs.
object ShareCopy {
    const val MAX_SIDE = 2560
    const val JPEG_QUALITY = 85

    class Prepared(val bitmap: Bitmap, val sourceWidth: Int, val sourceHeight: Int)

    sealed class Prepare {
        class Ok(val prepared: Prepared) : Prepare()
        class Failed(val reason: String) : Prepare()
    }

    // Steps 1 and 2: decrypt into guarded memory, decode at most 2560 on the
    // long side with the EXIF orientation applied, the header turn by a
    // Matrix when there is no tag. The guarded buffer is freed before return.
    fun prepare(vault: Vault, id: ByteArray): Prepare {
        val load = vault.viewerLoad(id, PhotoLoader.SIZE_CAP)
        if (load.status != NativeBridge.OK) return Prepare.Failed(NativeBridge.nativeErrorName(load.status))
        load.use { l ->
            val item = l.item ?: return Prepare.Failed("not an item")
            val payload = l.payload ?: return Prepare.Failed("no buffer")
            if (item.mediaType != NativeBridge.MEDIA_JPEG) return Prepare.Failed(item.typeName())
            val exif = JpegExif.orientation(payload)
            val turn = if (exif >= 2) 0 else item.rotation
            return try {
                val d = decodeScaled(payload, turn)
                Prepare.Ok(d)
            } catch (e: ImageDecoder.DecodeException) {
                Prepare.Failed("DecodeException")
            } catch (e: OutOfMemoryError) {
                Prepare.Failed("out of memory")
            } catch (e: java.io.IOException) {
                Prepare.Failed(e.javaClass.simpleName)
            }
        }
    }

    // The same from bytes held in memory (tests and the fixture sample).
    fun prepare(jpeg: ByteArray, headerRotation: Int = 0): Prepared {
        val buf = ByteBuffer.wrap(jpeg)
        val exif = JpegExif.orientation(buf)
        val turn = if (exif >= 2) 0 else headerRotation
        return decodeScaled(buf, turn)
    }

    private fun decodeScaled(payload: ByteBuffer, turn: Int): Prepared {
        var srcW = 0
        var srcH = 0
        var scaled = ImageDecoder.decodeBitmap(ImageDecoder.createSource(payload)) { decoder, info, _ ->
            srcW = info.size.width
            srcH = info.size.height
            val scale = min(1.0, MAX_SIDE.toDouble() / max(srcW, srcH))
            decoder.setTargetSize(max(1, (srcW * scale).toInt()), max(1, (srcH * scale).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
        }
        if (turn != 0) {
            val m = Matrix().apply { postRotate(turn.toFloat()) }
            val turned = Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, m, false)
            if (turned !== scaled) PhotoLoader.dispose(scaled)
            scaled = turned
        }
        return Prepared(scaled, srcW, srcH)
    }

    // The watermark (Section 8.3). The values name a copy with a 2560 px long
    // side; every size scales with the long side of the copy. The view code
    // leads to the date in the owner's record, so the text carries none.
    const val MARK_BASE = 2560f
    const val MARK_TEXT = 40f
    const val MARK_ROW = 230f
    const val MARK_GAP = 110f
    const val MARK_EDGE = 1f
    const val MARK_ANGLE = -30f
    const val MARK_TEXT_ALPHA = 56
    const val MARK_EDGE_ALPHA = 48

    fun watermarkText(handle: String, code: String): String = "@$handle  $code"

    fun markPaint(w: Int, h: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = max(w, h) * MARK_TEXT / MARK_BASE
        typeface = Typeface.DEFAULT
    }

    // The baseline start of every placement of the text, in the frame turned
    // by MARK_ANGLE about the centre of a w by h picture: rows MARK_ROW apart,
    // repeats MARK_GAP apart, every second row shifted by half a repeat,
    // enough rows and repeats to cover the turned picture.
    fun markPlacements(w: Int, h: Int, textWidth: Float, place: (Float, Float) -> Unit) {
        val s = max(w, h) / MARK_BASE
        val cx = w / 2f
        val cy = h / 2f
        val r = hypot(w.toFloat(), h.toFloat()) / 2f + MARK_TEXT * s
        val row = MARK_ROW * s
        val repeat = textWidth + MARK_GAP * s
        val rows = ceil(r / row).toInt()
        val first = ceil((r + textWidth) / repeat)
        for (k in -rows..rows) {
            val y = cy + k * row
            var x = cx - first * repeat + Math.floorMod(k, 2) * repeat / 2f
            while (x < cx + r) {
                place(x, y)
                x += repeat
            }
        }
    }

    // Step 3: the text at every placement, a dark copy offset by MARK_EDGE
    // under a light one, so it reads on light and on dark areas.
    fun watermark(b: Bitmap, text: String) {
        val c = Canvas(b)
        val paint = markPaint(b.width, b.height)
        val edge = MARK_EDGE * max(b.width, b.height) / MARK_BASE
        val width = paint.measureText(text)
        c.save()
        c.rotate(MARK_ANGLE, b.width / 2f, b.height / 2f)
        markPlacements(b.width, b.height, width) { x, y ->
            paint.color = Color.argb(MARK_EDGE_ALPHA, 0, 0, 0)
            c.drawText(text, x + edge, y + edge, paint)
            paint.color = Color.argb(MARK_TEXT_ALPHA, 255, 255, 255)
            c.drawText(text, x, y, paint)
        }
        c.restore()
    }

    // The four corners of the code glyphs of every placement, in picture
    // coordinates, eight floats a box (x0, y0, x1, y1, x2, y2, x3, y3). The
    // crop test of Section 13 reads them. The text must end with the code.
    fun markCodeBoxes(w: Int, h: Int, text: String, code: String): List<FloatArray> {
        val paint = markPaint(w, h)
        val edge = MARK_EDGE * max(w, h) / MARK_BASE
        val width = paint.measureText(text)
        val start = paint.measureText(text, 0, text.length - code.length)
        val bounds = Rect()
        paint.getTextBounds(code, 0, code.length, bounds)
        val m = Matrix().apply { setRotate(MARK_ANGLE, w / 2f, h / 2f) }
        val boxes = ArrayList<FloatArray>()
        markPlacements(w, h, width) { x, y ->
            val l = x + start + bounds.left
            val t = y + bounds.top
            val rr = x + start + bounds.right + edge
            val bb = y + bounds.bottom + edge
            val pts = floatArrayOf(l, t, rr, t, rr, bb, l, bb)
            m.mapPoints(pts)
            boxes.add(pts)
        }
        return boxes
    }

    // Step 4: the JPEG bytes. The bitmap is erased and recycled by the caller.
    // The encoder adds an ICC profile (APP2); every APP segment but the JFIF
    // header and every comment is dropped, so the copy carries no metadata.
    fun encode(b: Bitmap): ByteArray {
        val out = ByteArrayOutputStream(2 shl 20)
        b.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        return stripMetadata(out.toByteArray())
    }

    fun stripMetadata(jpeg: ByteArray): ByteArray {
        if (jpeg.size < 4 || (jpeg[0].toInt() and 0xff) != 0xff || (jpeg[1].toInt() and 0xff) != 0xd8) return jpeg
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(jpeg, 0, 2)
        var i = 2
        while (i + 4 <= jpeg.size && (jpeg[i].toInt() and 0xff) == 0xff) {
            val marker = jpeg[i + 1].toInt() and 0xff
            if (marker == 0xda) break
            val len = ((jpeg[i + 2].toInt() and 0xff) shl 8) or (jpeg[i + 3].toInt() and 0xff)
            val end = minOf(jpeg.size, i + 2 + len)
            val drop = (marker in 0xe1..0xef) || marker == 0xfe
            if (!drop) out.write(jpeg, i, end - i)
            i = end
        }
        out.write(jpeg, i, jpeg.size - i)
        return out.toByteArray()
    }

    // Steps 3 to 5 together, for the approval flow and the sample.
    fun finish(prepared: Prepared, handle: String, code: String): ByteArray {
        watermark(prepared.bitmap, watermarkText(handle, code))
        val bytes = encode(prepared.bitmap)
        PhotoLoader.dispose(prepared.bitmap)
        return bytes
    }

    // The recipient's decode at screen size (Section 10): software, mutable,
    // erased by the viewer when the view ends.
    fun decodeForScreen(copy: ByteArray, targetW: Int, targetH: Int): Bitmap {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(copy))) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = minOf(max(1, targetW).toDouble() / w, max(1, targetH).toDouble() / h, 1.0)
            decoder.setTargetSize(max(1, (w * scale).toInt()), max(1, (h * scale).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = true
        }
    }
}
