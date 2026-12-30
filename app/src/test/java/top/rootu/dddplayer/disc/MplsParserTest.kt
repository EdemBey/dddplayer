package top.rootu.dddplayer.disc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MplsParserTest {
    @Test
    fun sintelMainPlaylist() {
        val p = MplsParser.parse(TestDiscs.resource("00000.mpls"))
        assertNotNull(p)
        assertEquals(1, p!!.playItems.size)
        val item = p.playItems[0]
        assertEquals("00000", item.clip)
        assertEquals(27_000_000L, item.inTime)
        assertEquals(66_960_000L, item.outTime)
        assertEquals(888_000_000L, MplsParser.ticksToUs(item.outTime - item.inTime))
        assertEquals(listOf(MplsStream(0x1100, "eng")), p.audio)
        assertEquals(10, p.subtitles.size)
        assertEquals(0x1200, p.subtitles.first().pid)
        assertEquals("ger", p.subtitles.first().language)
        assertEquals("vie", p.subtitles.last().language)
        assertEquals(8, p.chaptersUs.size)
        assertEquals(0L, p.chaptersUs.first())
        assertTrue(p.chaptersUs.all { it in 0..888_000_000L })
        assertTrue(p.chaptersUs == p.chaptersUs.sorted())
    }

    @Test
    fun secondSintelPlaylistParses() {
        val p = MplsParser.parse(TestDiscs.resource("01900.mpls"))
        assertNotNull(p)
        assertEquals(1, p!!.playItems.size)
        assertEquals("01900", p.playItems[0].clip)
        assertEquals(0, p.audio.size)
        assertEquals(0, p.subtitles.size)
    }

    @Test
    fun malformedPlaylistsGiveNull() {
        assertNull(MplsParser.parse(ByteArray(0)))
        assertNull(MplsParser.parse("MPLS0200".toByteArray()))
        assertNull(MplsParser.parse(ByteArray(100)))
        val good = TestDiscs.resource("00000.mpls")
        assertNull(MplsParser.parse(good.copyOf(40)))
        val mutated = good.copyOf()
        // Huge play item count.
        mutated[0x40] = 0xff.toByte()
        mutated[0x41] = 0xff.toByte()
        assertNull(MplsParser.parse(mutated))
    }

    @Test
    fun chaptersAreRelativeToTitleStart() {
        val bytes = TestDiscs.buildMpls(
            items = listOf(Triple("00000", 45_000L, 135_000L)),
            audio = listOf(0x1100 to "eng"),
            pg = listOf(0x1200 to "eng"),
            marks = listOf(0 to 45_000L, 0 to 90_000L)
        )
        val p = MplsParser.parse(bytes)
        assertNotNull(p)
        assertEquals(listOf(0L, 1_000_000L), p!!.chaptersUs)
        assertEquals(listOf(MplsStream(0x1100, "eng")), p.audio)
        assertEquals(listOf(MplsStream(0x1200, "eng")), p.subtitles)
    }
}
