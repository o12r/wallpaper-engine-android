package com.weworkshop.app.scene

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Header parsing of `.tex` files, LZ4 and DXT. Still images end in android.graphics.Bitmap, which
 * plain JVM tests can't create, so the decoder is checked through video textures, which don't.
 */
class TexDecoderTest {
    private class Le {
        val out = ByteArrayOutputStream()
        fun int(v: Int) = apply { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun cstr(s: String) = apply { out.write(s.toByteArray()); out.write(0) }
        fun bytes(b: ByteArray) = apply { out.write(b) }
    }

    private fun header(container: String, imgW: Int = 1920, imgH: Int = 1080) =
        Le().cstr("TEXV0005").cstr("TEXI0001")
            .int(0) // format
            .int(0) // flags
            .int(2048).int(2048) // texture size
            .int(imgW).int(imgH)
            .int(0) // unknown
            .cstr(container)
            .int(1) // image count

    private inline fun assertIoError(contains: String, block: () -> Unit) {
        try {
            block()
            fail("expected an IOException containing \"$contains\"")
        } catch (e: IOException) {
            assertTrue("\"${e.message}\" should contain \"$contains\"", e.message.orEmpty().contains(contains))
        }
    }

    private val mp4 = "....ftypisom fake video".toByteArray()

    @Test
    fun aTexb0004VideoTextureGivesItsMp4() {
        val data = header("TEXB0004")
            .int(-1).int(1) // free image format unknown, is MP4
            .int(1) // mipmap count
            .int(1).int(2).cstr("{}").int(1) // v4 params and condition json
            .int(1920).int(1080) // mip size
            .int(0).int(0) // not LZ4
            .int(mp4.size).bytes(mp4)
            .out.toByteArray()

        val video = TexDecoder.decode(data, 1024) as TexImage.Video
        assertArrayEquals(mp4, video.mp4)
        assertEquals(1920, video.width)
        assertEquals(1080, video.height)
    }

    @Test
    fun aTexb0003VideoMipIsLz4Decompressed() {
        val packed = literalsOnlyLz4(mp4)
        val data = header("TEXB0003", 640, 360)
            .int(35) // FIF_MP4
            .int(1) // mipmap count
            .int(640).int(360)
            .int(1).int(mp4.size) // LZ4, unpacked size
            .int(packed.size).bytes(packed)
            .out.toByteArray()

        val video = TexDecoder.decode(data, 1024) as TexImage.Video
        assertArrayEquals(mp4, video.mp4)
        assertEquals(640, video.width)
        assertEquals(360, video.height)
    }

    @Test
    fun unknownMagicIsRefused() {
        val data = Le().cstr("TEXV0004").cstr("TEXI0001").bytes(ByteArray(64)).out.toByteArray()
        assertIoError("Unknown texture (TEXV0004/TEXI0001)") { TexDecoder.decode(data, 1024) }
    }

    @Test
    fun unknownContainerIsRefused() {
        val data = header("TEXB0009").bytes(ByteArray(64)).out.toByteArray()
        assertIoError("Unknown container TEXB0009") { TexDecoder.decode(data, 1024) }
    }

    @Test
    fun aMipmapLongerThanTheFileIsRefused() {
        val data = header("TEXB0003")
            .int(35).int(1)
            .int(4).int(4)
            .int(0).int(0)
            .int(1000).bytes(ByteArray(10))
            .out.toByteArray()
        assertIoError("mipmap size 1000") { TexDecoder.decode(data, 1024) }
    }

    @Test
    fun aTextureWithoutMipmapsIsRefused() {
        val data = header("TEXB0003").int(35).int(0).out.toByteArray()
        assertIoError("no mipmaps") { TexDecoder.decode(data, 1024) }
    }

    // region LZ4

    /** One LZ4 sequence holding only [literals] (a valid final block). */
    private fun literalsOnlyLz4(literals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (literals.size < 15) {
            out.write(literals.size shl 4)
        } else {
            out.write(0xF0)
            var rest = literals.size - 15
            while (rest >= 255) { out.write(255); rest -= 255 }
            out.write(rest)
        }
        out.write(literals)
        return out.toByteArray()
    }

    @Test
    fun lz4LiteralsOnly() {
        val text = "hello".toByteArray()
        assertArrayEquals(text, Lz4.decompressBlock(literalsOnlyLz4(text), text.size))
    }

    @Test
    fun lz4LongLiteralRunsUseExtraLengthBytes() {
        val text = ByteArray(300) { (it % 251).toByte() } // 15 + 255 + 30: two extra length bytes
        assertArrayEquals(text, Lz4.decompressBlock(literalsOnlyLz4(text), text.size))
    }

    @Test
    fun lz4OverlappingMatchRepeatsTheLastByte() {
        // "ab", then a match of 8 at offset 1 ("bbbbbbbb"), then the final literal "c".
        val block = byteArrayOf(
            ((2 shl 4) or (8 - 4)).toByte(), 'a'.code.toByte(), 'b'.code.toByte(), 1, 0,
            (1 shl 4).toByte(), 'c'.code.toByte(),
        )
        assertEquals("abbbbbbbbbc", String(Lz4.decompressBlock(block, 11)))
    }

    @Test
    fun lz4LongMatchesUseExtraLengthBytes() {
        // "xy", then a match of 4 + 15 + 6 = 25 at offset 2, then the final literal "z".
        val block = byteArrayOf(
            ((2 shl 4) or 15).toByte(), 'x'.code.toByte(), 'y'.code.toByte(), 2, 0, 6,
            (1 shl 4).toByte(), 'z'.code.toByte(),
        )
        val expected = "xy" + "xy".repeat(13).take(25) + "z"
        assertEquals(expected, String(Lz4.decompressBlock(block, expected.length)))
    }

    @Test
    fun lz4MatchBeforeTheStartIsRefused() {
        val block = byteArrayOf(((1 shl 4) or 0).toByte(), 'a'.code.toByte(), 5, 0, 0x10, 'b'.code.toByte())
        assertIoError("Corrupt LZ4") { Lz4.decompressBlock(block, 16) }
    }

    // endregion

    // region DXT

    private fun dxtColors(c0: Int, c1: Int, indices: Int) = byteArrayOf(
        c0.toByte(), (c0 ushr 8).toByte(), c1.toByte(), (c1 ushr 8).toByte(),
        indices.toByte(), (indices ushr 8).toByte(), (indices ushr 16).toByte(), (indices ushr 24).toByte(),
    )

    private val red565 = 0xF800
    private val blue565 = 0x001F

    @Test
    fun dxt1OpaqueBlockUsesItsTwoEndpointsAndTheirMixes() {
        // Pixel i takes index i % 4: c0, c1, 2/3 c0 + 1/3 c1, 1/3 c0 + 2/3 c1.
        val indices = (0 until 16).fold(0) { acc, i -> acc or ((i % 4) shl (2 * i)) }
        val px = Dxt.decode(dxtColors(red565, blue565, indices), 4, 4, Dxt.Kind.DXT1)
        assertEquals(0xFFFF0000.toInt(), px[0])
        assertEquals(0xFF0000FF.toInt(), px[1])
        assertEquals(0xFFAA0055.toInt(), px[2])
        assertEquals(0xFF5500AA.toInt(), px[3])
    }

    @Test
    fun dxt1WithC0NotAboveC1HasTransparentBlack() {
        // c0 <= c1 switches to 3 colours + transparent: index 3 is transparent, index 2 the midpoint.
        val indices = 3 or (2 shl 2)
        val px = Dxt.decode(dxtColors(blue565, red565, indices), 4, 4, Dxt.Kind.DXT1)
        assertEquals(0, px[0])
        assertEquals(0xFF7F007F.toInt(), px[1])
        assertEquals(0xFF0000FF.toInt(), px[2]) // index 0 = c0 = blue
    }

    @Test
    fun dxt3TakesExplicitFourBitAlpha() {
        val alpha = ByteArray(8).also { it[0] = 0xF0.toByte() } // pixel 0: 0, pixel 1: 15 → 255, rest 0
        val px = Dxt.decode(alpha + dxtColors(red565, blue565, 0), 4, 4, Dxt.Kind.DXT3)
        assertEquals(0x00FF0000, px[0])
        assertEquals(0xFFFF0000.toInt(), px[1])
        assertEquals(0x00FF0000, px[2])
    }

    @Test
    fun dxt5InterpolatesAlpha() {
        // a0 = 255, a1 = 0 (8-step ramp); pixel 0 index 0 (255), pixel 1 index 1 (0), pixel 2 index 2 (6/7 * 255).
        val bits = 0L or (1L shl 3) or (2L shl 6)
        val alpha = byteArrayOf(255.toByte(), 0) + ByteArray(6) { (bits ushr (8 * it)).toByte() }
        val px = Dxt.decode(alpha + dxtColors(red565, blue565, 0), 4, 4, Dxt.Kind.DXT5)
        assertEquals(255, px[0] ushr 24)
        assertEquals(0, px[1] ushr 24)
        assertEquals(6 * 255 / 7, px[2] ushr 24)
        assertEquals(0xFF0000, px[0] and 0xFFFFFF)
    }

    @Test
    fun dxtCropsBlocksToTheImageSize() {
        val px = Dxt.decode(dxtColors(red565, blue565, 0), 2, 3, Dxt.Kind.DXT1)
        assertEquals(6, px.size)
        assertTrue(px.all { it == 0xFFFF0000.toInt() })
    }

    @Test
    fun dxtLeavesMissingBlocksBlank() {
        // A 8x4 image needs two blocks; only one is there.
        val px = Dxt.decode(dxtColors(red565, blue565, 0), 8, 4, Dxt.Kind.DXT1)
        assertEquals(0xFFFF0000.toInt(), px[0])
        assertEquals(0, px[4])
    }

    // endregion
}
