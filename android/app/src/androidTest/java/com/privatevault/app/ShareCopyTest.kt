package com.privatevault.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer

// T2: the watermarked copy (docs/PHASE5C1_DESIGN.md Section 8.3) from the
// committed synthetic fixture share_4000x3000.jpg (Make, Model, Orientation
// 6, GPS, thumbnail): long side 2560, orientation applied, no APP1, no EXIF
// tag, no thumbnail, the watermark visible. Metadata is checked with a
// segment walk (no EXIF library, D-089): Exif lives in APP1, and the copy
// has no APP segment but JFIF. The copy is written to the app files, handed
// to a shell script the developer pushed to /data/local/tmp (which copies it
// out for a look, Milestone D item 6), and deleted again: the leak scan
// checks the app files. Without the script nothing is copied.
@RunWith(AndroidJUnit4::class)
class ShareCopyTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets

    private fun fixture(): ByteArray = assets.open("share_4000x3000.jpg").use { it.readBytes() }

    private fun isRed(p: Int) = Color.red(p) > 150 && Color.green(p) < 110 && Color.blue(p) < 110

    @Test
    fun fixtureCarriesTheTags() {
        val bytes = fixture()
        assertEquals(6, JpegExif.orientation(ByteBuffer.wrap(bytes)))
        val app1 = segment(bytes, 0xE1)
        assertTrue(app1 != null && app1.size > 900)
        assertTrue(indexOf(app1!!, "PV Synthetic".toByteArray()) > 0)
        assertTrue(indexOf(app1, "Fixture Camera 5C1".toByteArray()) > 0)
        // The GPS IFD pointer tag and the thumbnail (a JPEG inside the segment).
        assertTrue(indexOf(app1, byteArrayOf(0x25, 0x88.toByte(), 4, 0)) > 0)
        assertTrue(indexOf(app1, byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())) > 0)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        assertEquals(4000, o.outWidth)
        assertEquals(3000, o.outHeight)
    }

    @Test
    fun copyIsScaledTurnedStrippedAndMarked() {
        val bytes = fixture()
        val prepared = ShareCopy.prepare(bytes, 0)
        // ImageDecoder applies the orientation: the source is reported as the picture shown.
        assertEquals(3000, prepared.sourceWidth)
        assertEquals(4000, prepared.sourceHeight)
        // Orientation 6 turns the 4000x3000 stored pixels into a 3000x4000 picture; 2560 on the long side.
        assertEquals(2560, prepared.bitmap.height)
        assertEquals(1920, prepared.bitmap.width)
        // The red square at the top left of the stored pixels lands at the top right.
        assertTrue(isRed(prepared.bitmap.getPixel(prepared.bitmap.width - 20, 20)))
        assertFalse(isRed(prepared.bitmap.getPixel(20, 20)))
        assertFalse(isRed(prepared.bitmap.getPixel(20, prepared.bitmap.height - 20)))
        val plain = prepared.bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val copy = ShareCopy.finish(prepared, "someone", "ABCDEF", 1_767_268_800_000L)
        assertTrue(prepared.bitmap.isRecycled)
        // No APP1 segment, no tag, no thumbnail.
        assertEquals(0, JpegExif.orientation(ByteBuffer.wrap(copy)))
        assertFalse(hasSegment(copy, 0xE1))
        for (m in 0xE1..0xEF) assertFalse("APP${m - 0xE0} present", hasSegment(copy, m))
        assertFalse(hasSegment(copy, 0xFE))
        assertEquals(-1, indexOf(copy, "PV Synthetic".toByteArray()))
        assertEquals(-1, indexOf(copy, "Exif".toByteArray()))
        assertEquals(-1, indexOf(copy, "2026:01:01".toByteArray()))
        // The metadata before the scan is the JFIF header and the tables only.
        assertTrue("headers ${scanOffset(copy)} bytes", scanOffset(copy) < 1200)
        val shown = BitmapFactory.decodeByteArray(copy, 0, copy.size)
        assertEquals(1920, shown.width)
        assertEquals(2560, shown.height)
        // The watermark changes at least 5 percent of the sampled pixels.
        var differ = 0
        var sampled = 0
        for (y in 0 until shown.height step 16) for (x in 0 until shown.width step 16) {
            sampled++
            val a = plain.getPixel(x, y)
            val b = shown.getPixel(x, y)
            if (Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b)) + Math.abs(Color.blue(a) - Color.blue(b)) > 60) differ++
        }
        assertTrue("$differ of $sampled differ", differ * 100 >= sampled * 5)
        val out = File(context.filesDir, "watermark_sample.jpg")
        out.writeBytes(copy)
        assertTrue(out.length() > 10_000)
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("sh /data/local/tmp/pv-copy-sample.sh")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        assertTrue(out.delete())
        assertFalse(out.exists())
        assertTrue("copy ${copy.size} bytes", copy.size < 3 shl 20)
        plain.recycle()
        shown.recycle()
    }

    @Test
    fun watermarkTextNamesHandleTimeAndCode() {
        val text = ShareCopy.watermarkText("someone", "ABCDEF", 1_767_268_800_000L)
        assertTrue(text, text.startsWith("@someone  "))
        assertTrue(text, text.endsWith("  ABCDEF"))
        assertTrue(text, Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}").containsMatchIn(text))
    }

    @Test
    fun smallPhotoIsNotEnlarged() {
        val bytes = assets.open("orient_6.jpg").use { it.readBytes() }
        val prepared = ShareCopy.prepare(bytes, 0)
        assertEquals(32, prepared.bitmap.width)
        assertEquals(64, prepared.bitmap.height)
        val copy = ShareCopy.finish(prepared, "x", "ABCDEF")
        val shown = BitmapFactory.decodeByteArray(copy, 0, copy.size)
        assertEquals(32, shown.width)
        assertEquals(64, shown.height)
    }

    // The payload of the first marker segment of this kind before the scan.
    private fun segment(jpeg: ByteArray, marker: Int): ByteArray? {
        var i = 2
        while (i + 4 <= jpeg.size && (jpeg[i].toInt() and 0xff) == 0xff) {
            val m = jpeg[i + 1].toInt() and 0xff
            if (m == 0xDA) return null
            val len = ((jpeg[i + 2].toInt() and 0xff) shl 8) or (jpeg[i + 3].toInt() and 0xff)
            if (m == marker) return jpeg.copyOfRange(i + 4, minOf(jpeg.size, i + 2 + len))
            i += 2 + len
        }
        return null
    }

    private fun hasSegment(jpeg: ByteArray, marker: Int): Boolean = segment(jpeg, marker) != null

    // Where the scan starts: everything before it is headers and tables.
    private fun scanOffset(jpeg: ByteArray): Int {
        var i = 2
        while (i + 4 <= jpeg.size && (jpeg[i].toInt() and 0xff) == 0xff) {
            val m = jpeg[i + 1].toInt() and 0xff
            if (m == 0xDA) return i
            i += 2 + (((jpeg[i + 2].toInt() and 0xff) shl 8) or (jpeg[i + 3].toInt() and 0xff))
        }
        return jpeg.size
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
