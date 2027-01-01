package com.privatevault.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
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
// tag, no thumbnail, the watermark visible, and the watermark geometry of
// Section 8.3. Metadata is checked with a segment walk (no EXIF library,
// D-089): Exif lives in APP1, and the copy has no APP segment but JFIF. The
// samples are written to the app files, handed to a shell script pushed to
// /data/local/tmp before the run (it copies them out for a look), and
// deleted again: the leak scan checks the app files. Without the script
// nothing is copied.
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
        val copy = ShareCopy.finish(prepared, "someone", "ABCDEF")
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
        // The watermark changes at least 1 percent of the sampled pixels by
        // more than 24 levels summed over the channels (the mark is light,
        // alpha 56 and 48; Milestone E measured 3.8 percent on the fixture).
        var differ = 0
        var sampled = 0
        for (y in 0 until shown.height step 4) for (x in 0 until shown.width step 4) {
            sampled++
            val a = plain.getPixel(x, y)
            val b = shown.getPixel(x, y)
            if (Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b)) + Math.abs(Color.blue(a) - Color.blue(b)) > 24) differ++
        }
        Log.i("PrivateVault", "ShareCopyTest: $differ of $sampled sampled pixels differ")
        assertTrue("$differ of $sampled differ", differ * 100 >= sampled)
        handOut(copy, "watermark_sample.jpg")
        assertTrue("copy ${copy.size} bytes", copy.size < 3 shl 20)
        plain.recycle()
        shown.recycle()
    }

    // Writes the bytes to the app files, lets the shell script copy them out,
    // and deletes them again.
    private fun handOut(bytes: ByteArray, name: String) {
        val out = File(context.filesDir, name)
        out.writeBytes(bytes)
        assertTrue(out.length() > 10_000)
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("sh /data/local/tmp/pv-copy-sample.sh $name")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        assertTrue(out.delete())
        assertFalse(out.exists())
    }

    @Test
    fun watermarkTextNamesHandleAndCode() {
        assertEquals("@someone  ABCDEF", ShareCopy.watermarkText("someone", "ABCDEF"))
    }

    // The mark on a plain white and a plain light yellow copy, for the look
    // after JPEG 85 and scaling (Milestone E); nothing is asserted beyond the
    // encode.
    @Test
    fun plainSamplesForTheLook() {
        for ((name, color) in listOf("watermark_white.jpg" to Color.WHITE, "watermark_yellow.jpg" to Color.rgb(255, 250, 205))) {
            val b = Bitmap.createBitmap(1920, 2560, Bitmap.Config.ARGB_8888)
            b.eraseColor(color)
            val copy = ShareCopy.finish(ShareCopy.Prepared(b, 1920, 2560), "someone", "ABCDEF")
            assertTrue(b.isRecycled)
            handOut(copy, name)
        }
    }

    // Any crop of one third of the width and one third of the height holds a
    // whole view code, with a 20 character handle of ordinary letters, on a
    // portrait, a landscape and a square copy. A handle of only wide letters
    // (20 times m) misses on a portrait copy (Section 8.3). The code boxes
    // come from the layout itself, so the test is the geometry of Section 8.3.
    @Test
    fun everyThirdCropHoldsOneCode() {
        val code = "ABCDEF"
        val text = ShareCopy.watermarkText("abcdefghijklmnopqrst", code)
        assertEquals(29, text.length)
        for ((w, h) in listOf(1920 to 2560, 2560 to 1920, 2560 to 2560)) {
            val boxes = ShareCopy.markCodeBoxes(w, h, text, code)
            val cw = w / 3
            val ch = h / 3
            var crops = 0
            var misses = 0
            var firstMiss = ""
            var x0 = 0
            while (x0 <= w - cw) {
                var y0 = 0
                while (y0 <= h - ch) {
                    crops++
                    if (boxes.none { inside(it, x0, y0, cw, ch) }) {
                        misses++
                        if (firstMiss.isEmpty()) firstMiss = "$x0,$y0"
                    }
                    y0 += 8
                }
                x0 += 8
            }
            Log.i("PrivateVault", "ShareCopyTest: $w x $h, ${boxes.size} codes, $misses of $crops crops without a whole code")
            assertEquals("$w x $h: $misses of $crops crops without a whole code, first at $firstMiss", 0, misses)
        }
    }

    private fun inside(box: FloatArray, x0: Int, y0: Int, cw: Int, ch: Int): Boolean {
        for (i in 0 until 4) {
            val x = box[2 * i]
            val y = box[2 * i + 1]
            if (x < x0 || x > x0 + cw || y < y0 || y > y0 + ch) return false
        }
        return true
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
