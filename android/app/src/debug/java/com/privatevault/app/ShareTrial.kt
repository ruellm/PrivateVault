package com.privatevault.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Debug
import android.util.Log
//noinspection ExifInterface
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

// Stage 5C1 Milestone A trial, debug build only (docs/PHASE5C1_BRIEF.md
// Section 8). share_copy_trial: makes the watermarked copy the design sends
// to a recipient, from the largest photo in the vault, and prints the time
// and memory of every step. approval_trial: the screen reached after the PIN
// when a push arrived while the vault was locked. Lines carry object ids,
// sizes, times, counts and marker names; no image data.
object ShareTrial {

    const val TAG = "PrivateVault"
    const val MAX_SIDE = 2560
    const val JPEG_QUALITY = 85
    private const val SAMPLE_GRID = 64
    private const val CHANNEL_ID = "requests"
    private const val NOTIFICATION_ID = 5802
    private val random = SecureRandom()

    private fun pendingFile(filesDir: File) = File(File(filesDir, "debug"), "trial_pending.txt")

    private class Mem(val javaKb: Long, val nativeKb: Long, val pssKb: Long) {
        override fun toString() = "java=${javaKb}K native=${nativeKb}K pss=${pssKb}K"
    }

    private fun mem(): Mem {
        val rt = Runtime.getRuntime()
        return Mem((rt.totalMemory() - rt.freeMemory()) / 1024, Debug.getNativeHeapAllocatedSize() / 1024, Debug.getPss())
    }

    // The largest JPEG item of the vault by plaintext size, or the one named.
    private fun pick(vault: Vault, arg: String): Vault.ObjectEntry? {
        if (arg.length == 32) return vault.listObjects().firstOrNull { it.hex == arg }
        var best: Vault.ObjectEntry? = null
        var bestSize = -1L
        for (e in vault.listObjects()) {
            if (e.size > PhotoLoader.SIZE_CAP) continue
            val peek = vault.itemHeader(e.id)
            if (peek.status != NativeBridge.OK || peek.item?.mediaType != NativeBridge.MEDIA_JPEG) continue
            if (peek.plaintextLen > bestSize) {
                bestSize = peek.plaintextLen
                best = e
            }
        }
        return best
    }

    fun copyTrial(vault: Vault, arg: String, say: (String) -> Unit) {
        val e = pick(vault, arg)
        if (e == null) {
            say("share_copy_trial: no photo found")
            return
        }
        val m0 = mem()
        say("share_copy_trial ${e.hex}: file ${e.size} bytes, before $m0")
        val t0 = System.nanoTime()
        val load = vault.viewerLoad(e.id, PhotoLoader.SIZE_CAP)
        if (load.status != NativeBridge.OK) {
            say("share_copy_trial: decrypt ${NativeBridge.errorName(load.status)}")
            return
        }
        load.use { l ->
            val item = l.item
            val payload = l.payload
            if (item == null || payload == null || item.mediaType != NativeBridge.MEDIA_JPEG) {
                say("share_copy_trial: not a photo item")
                return
            }
            val t1 = System.nanoTime()
            val m1 = mem()
            say("share_copy_trial: decrypted ${l.plaintextLen} bytes in ${(t1 - t0) / 1_000_000} ms, header ${item.width}x${item.height} rotation ${item.rotation}, $m1")
            val exif = JpegExif.orientation(payload)
            val turn = if (exif >= 2) 0 else item.rotation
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
            val t2 = System.nanoTime()
            val m2 = mem()
            say("share_copy_trial: decoded ${srcW}x${srcH} to ${scaled.width}x${scaled.height} in ${(t2 - t1) / 1_000_000} ms, exif $exif, header turn applied $turn, $m2")
            if (turn != 0) {
                val m = Matrix().apply { postRotate(turn.toFloat()) }
                val turned = Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, m, false)
                if (turned !== scaled) PhotoLoader.dispose(scaled)
                scaled = turned
                say("share_copy_trial: turned to ${scaled.width}x${scaled.height} in ${(System.nanoTime() - t2) / 1_000_000} ms, ${mem()}")
            }
            val before = samplePixels(scaled)
            val t3 = System.nanoTime()
            val code = viewCode()
            val text = "@drulz_emu  ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())}  $code"
            drawWatermark(scaled, text)
            val t4 = System.nanoTime()
            val after = samplePixels(scaled)
            var changed = 0
            for (i in before.indices) if (before[i] != after[i]) changed++
            say("share_copy_trial: watermark drawn in ${(t4 - t3) / 1_000_000} ms, $changed of ${before.size} sampled pixels changed, ${mem()}")
            val out = ByteArrayOutputStream(2 shl 20)
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            val t5 = System.nanoTime()
            val bytes = out.toByteArray()
            val m5 = mem()
            say("share_copy_trial: encoded ${bytes.size} bytes at quality $JPEG_QUALITY in ${(t5 - t4) / 1_000_000} ms, $m5")
            say("share_copy_trial: markers ${markers(bytes)}; exif tags in copy: ${exifTagCount(bytes)}; exif tags in source: ${exifTagCount(payload)}")
            PhotoLoader.dispose(scaled)
            out.reset()
            val peakNative = maxOf(m0.nativeKb, m1.nativeKb, m2.nativeKb, m5.nativeKb)
            val peakPss = maxOf(m0.pssKb, m1.pssKb, m2.pssKb, m5.pssKb)
            say("share_copy_trial: total ${(t5 - t0) / 1_000_000} ms, peak native ${peakNative}K (+${peakNative - m0.nativeKb}K), peak pss ${peakPss}K (+${peakPss - m0.pssKb}K)")
        }
        say("share_copy_trial: after free ${mem()}")
    }

    // Six characters from an alphabet without look-alikes.
    fun viewCode(): String {
        val alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        val sb = StringBuilder()
        repeat(6) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
        return sb.toString()
    }

    // Repeated diagonal text over the whole picture, light and dark strokes
    // so it reads on any background.
    fun drawWatermark(b: Bitmap, text: String) {
        val c = Canvas(b)
        val size = max(b.width, b.height) / 36f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            typeface = android.graphics.Typeface.DEFAULT_BOLD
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

    private fun samplePixels(b: Bitmap): IntArray {
        val out = IntArray(SAMPLE_GRID * SAMPLE_GRID)
        var i = 0
        for (gy in 0 until SAMPLE_GRID) for (gx in 0 until SAMPLE_GRID) {
            out[i++] = b.getPixel(gx * (b.width - 1) / (SAMPLE_GRID - 1), gy * (b.height - 1) / (SAMPLE_GRID - 1))
        }
        return out
    }

    // The JPEG segment markers in order up to the scan, as hex names.
    private fun markers(bytes: ByteArray): String {
        val names = ArrayList<String>()
        var i = 2
        while (i + 3 < bytes.size) {
            if (bytes[i] != 0xFF.toByte()) break
            val marker = bytes[i + 1].toInt() and 0xFF
            names.add("FF%02X".format(marker))
            if (marker == 0xDA) break
            val len = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
            i += 2 + len
        }
        return names.joinToString(" ")
    }

    private fun exifTagCount(bytes: ByteArray): Int = try {
        val x = ExifInterface(ByteArrayInputStream(bytes))
        countTags(x)
    } catch (e: Exception) {
        -1
    }

    private fun exifTagCount(payload: java.nio.ByteBuffer): Int = try {
        countTags(ExifInterface(ByteBufferInputStream(payload.duplicate())))
    } catch (e: Exception) {
        -1
    }

    private fun countTags(x: ExifInterface): Int {
        var n = 0
        for (tag in listOf(
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_IMAGE_WIDTH, ExifInterface.TAG_IMAGE_LENGTH, ExifInterface.TAG_PIXEL_X_DIMENSION
        )) if (x.getAttribute(tag) != null) n++
        if (x.hasThumbnail()) n++
        return n
    }

    // The locked-phone notice: a push arrived and the vault is locked. The
    // notification opens the lock screen; after the PIN the trial screen
    // reports how long the way took.
    fun onWakeWhileLocked(context: Context, info: WakeInfo) {
        val app = PvApp.of(context)
        if (app.vaultSession.vault != null) return
        val f = pendingFile(context.filesDir)
        f.parentFile?.mkdirs()
        f.writeText("${info.sid.take(8)} ${System.currentTimeMillis()}")
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Requests", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle("PrivateVault")
            .setContentText("Someone is asking to view an item")
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        nm.notify(NOTIFICATION_ID, n)
        Log.i(TAG, "trial: request notification posted sid=${info.sid.take(8)}")
    }

    // After the PIN: the pending marker sends the vault screen to the trial action.
    fun afterUnlock(context: Context, next: Intent) {
        if (pendingFile(context.filesDir).isFile) next.putExtra("actions", "approval_trial")
    }

    fun approvalTrial(vault: Vault, say: (String) -> Unit) {
        val f = pendingFile(vault.dir.parentFile!!)
        if (!f.isFile) {
            say("approval_trial: no pending request marker")
            return
        }
        val parts = f.readText().trim().split(' ')
        val since = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        f.delete()
        say("approval_trial: screen reached for sid=${parts[0]} ${System.currentTimeMillis() - since} ms after the notification")
    }
}
