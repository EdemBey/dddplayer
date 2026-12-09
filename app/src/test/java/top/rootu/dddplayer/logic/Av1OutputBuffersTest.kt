package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Av1OutputBuffersTest {
    private val heap256 = 256L shl 20

    @Test
    fun `bit depth from av1C`() {
        // marker+version, profile/level, tier|high_bitdepth|..., ...
        assertEquals(false, Av1OutputBuffers.highBitDepth(byteArrayOf(0x81.toByte(), 0x08, 0x0C, 0x00)))
        assertEquals(true, Av1OutputBuffers.highBitDepth(byteArrayOf(0x81.toByte(), 0x08, 0x4C, 0x00)))
        assertNull(Av1OutputBuffers.highBitDepth(byteArrayOf(0x01, 0x08, 0x4C, 0x00)))
        assertNull(Av1OutputBuffers.highBitDepth(null))
    }

    @Test
    fun `1080p 8 bit on a 256 MB heap gets the full queue`() {
        assertEquals(Av1OutputBuffers.MAX, Av1OutputBuffers.count(1920, 1080, false, heap256))
    }

    @Test
    fun `10 bit or unknown depth gets less, 4K never drops below the old six`() {
        assertEquals(10, Av1OutputBuffers.count(1920, 1080, true, heap256))
        assertEquals(10, Av1OutputBuffers.count(1920, 1080, null, heap256))
        assertEquals(Av1OutputBuffers.MIN, Av1OutputBuffers.count(3840, 2160, false, heap256))
        assertEquals(Av1OutputBuffers.MIN, Av1OutputBuffers.count(0, 0, false, heap256))
    }
}
