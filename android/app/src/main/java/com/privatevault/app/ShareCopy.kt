package com.privatevault.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

    fun watermarkText(handle: String, code: String, nowMs: Long = System.currentTimeMillis()): String =
        "@$handle  ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(nowMs))}  $code"

    // Step 3: repeated diagonal text over the whole picture, a dark stroke
    // offset under a light one so it reads on any background and cannot be
    // cropped away.
    fun watermark(b: Bitmap, text: String) {
        val c = Canvas(b)
        val size = max(b.width, b.height) / 36f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            typeface = Typeface.DEFAULT_BOLD
        }
        val w = paint.measureText(text)
        c.save()
        c.rotate(-30f, b.width / 2f, b.height / 2f)
        val stepY = size * 4.5f
        val stepX = w + size * 2
        var row = 0
        var y = -b.height.toFloat()
        while (y < b.height * 2f) {
            var x = -b.width.toFloat() + (row % 2) * stepX / 2
            while (x < b.width * 2f) {
                paint.color = Color.argb(70, 0, 0, 0)
                c.drawText(text, x + 2, y + 2, paint)
                paint.color = Color.argb(110, 255, 255, 255)
                c.drawText(text, x, y, paint)
                x += stepX
            }
            y += stepY
            row++
        }
        c.restore()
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
    fun finish(prepared: Prepared, handle: String, code: String, nowMs: Long = System.currentTimeMillis()): ByteArray {
        watermark(prepared.bitmap, watermarkText(handle, code, nowMs))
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
