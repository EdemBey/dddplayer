package top.rootu.dddplayer.disc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IfoParserTest {
    @Test
    fun titleTable() {
        val entries = IfoParser.parseTitleTable(TestDiscs.resource("dvd_VIDEO_TS.IFO"))
        assertNotNull(entries)
        assertEquals(2, entries!!.size)
        assertEquals(1, entries[0].titleNumber)
        assertEquals(1, entries[0].titleSetNr)
        assertEquals(1, entries[0].vtsTitleNr)
        assertEquals(1, entries[0].chapters)
        assertEquals(2, entries[1].titleNumber)
        assertEquals(2, entries[1].vtsTitleNr)
        assertEquals(3, entries[1].chapters)
        assertNull(IfoParser.parseTitleTable(ByteArray(100)))
    }

    @Test
    fun dvdVtsTitles() {
        val vts = IfoParser.parseVts(
            TestDiscs.resource("dvd_VTS_01_0.IFO"),
            1,
            listOf("VIDEO_TS/VTS_01_1.VOB")
        )
        assertNotNull(vts)
        assertEquals(2, vts!!.size)
        val short = vts.first { it.vtsTitleNr == 1 }
        assertEquals(1, short.pgcNumber)
        assertEquals(DiscKind.DVD, short.title.kind)
        assertEquals(10_000_000L, short.title.durationUs)
        val s1 = short.title.segments.single()
        assertEquals(listOf("VIDEO_TS/VTS_01_1.VOB"), s1.paths)
        assertEquals(listOf(0L..(431L * 2048 - 1)), s1.ranges)
        assertNull(s1.startUs)
        assertEquals(listOf(0L), short.title.chaptersUs)
        assertEquals(
            listOf(
                DiscTrack(0x80, "en"),
                DiscTrack(0xA0, "ru"),
                DiscTrack(0x81, "de")
            ),
            short.title.audio
        )
        assertEquals(emptyList<DiscTrack>(), short.title.subtitles)
        assertEquals(16, short.title.palette!!.size)

        val main = vts.first { it.vtsTitleNr == 2 }
        assertEquals(2, main.pgcNumber)
        assertEquals(60_000_000L, main.title.durationUs)
        val seg = main.title.segments.single()
        assertEquals(3, seg.ranges.size)
        assertEquals(431L * 2048, seg.ranges[0].first)
        assertEquals(7081L * 2048 - 1, seg.ranges[0].last)
        assertEquals(7081L * 2048, seg.ranges[1].first)
        assertEquals(13996L * 2048, seg.ranges[2].first)
        assertEquals(20785L * 2048 - 1, seg.ranges[2].last)
        assertEquals(listOf(0L, 19_800_000L, 40_200_000L), main.title.chaptersUs)
        assertEquals(3, main.title.audio.size)
        assertEquals(listOf(DiscTrack(0x20, "en")), main.title.subtitles)
        assertEquals(0xFFFFFF, main.title.palette!![0])
        assertEquals(0x000000, main.title.palette!![1])
    }

    @Test
    fun realDvdTitle8SubpictureMapping() {
        val table = IfoParser.parseTitleTable(TestDiscs.resource("real_VIDEO_TS.IFO"))
        assertNotNull(table)
        assertEquals(12, table!!.size)
        val title8 = table.first { it.titleNumber == 8 }
        assertEquals(4, title8.titleSetNr)
        assertEquals(1, title8.vtsTitleNr)
        assertEquals(20, title8.chapters)
        val vts = IfoParser.parseVts(
            TestDiscs.resource("real_VTS_04_0.IFO"),
            4,
            listOf("VIDEO_TS/VTS_04_1.VOB")
        )
        assertNotNull(vts)
        val t8 = vts!!.first { it.vtsTitleNr == 1 }
        assertEquals(20, t8.title.chaptersUs.size)
        assertEquals(0L, t8.title.chaptersUs.first())
        assertEquals(
            listOf(
                DiscTrack(0x80, "en"),
                DiscTrack(0x81, "pt"),
                DiscTrack(0x82, "en")
            ),
            t8.title.audio
        )
        assertEquals(
            listOf(
                DiscTrack(0x20, "en"),
                DiscTrack(0x22, "pt"),
                DiscTrack(0x24, "en"),
                DiscTrack(0x26, "pt")
            ),
            t8.title.subtitles
        )
        assertTrue(t8.title.segments.isNotEmpty())
    }

    @Test
    fun angleBlockKeepsOnlyFirstCell() {
        val ifo = TestDiscs.resource("dvd_VTS_01_0.IFO")
        // Title 2 PGC 2 starts at sector 2 block offset 306; cell playback at +256.
        val pgcAbs = 2 * 2048 + 306
        val cells = pgcAbs + 256
        // Turn cell 2 into the middle cell of an angle block (block_mode=2, block_type=1).
        ifo[cells + 24] = ((2 shl 6) or (1 shl 4)).toByte()
        val vts = IfoParser.parseVts(ifo, 1, listOf("VIDEO_TS/VTS_01_1.VOB"))
        assertNotNull(vts)
        val main = vts!!.first { it.vtsTitleNr == 2 }.title
        assertEquals(39_600_000L, main.durationUs)
        assertEquals(2, main.segments.size)
    }

    @Test
    fun tinyPieceIsLeftOut() {
        val ifo = TestDiscs.resource("dvd_VTS_01_0.IFO")
        val cells = 2 * 2048 + 306 + 256
        // Cell 1 of one sector: it is a piece of its own, as cell 2 does not follow it any more
        ifo.copyInto(ifo, cells + 20, cells + 8, cells + 12)
        val main = IfoParser.parseVts(ifo, 1, listOf("VIDEO_TS/VTS_01_1.VOB"))!!.first { it.vtsTitleNr == 2 }.title
        assertEquals(7081L * 2048, main.segments.single().ranges.first().first)
        assertEquals(40_200_000L, main.durationUs)
        assertEquals(listOf(0L, 0L, 20_400_000L), main.chaptersUs)
    }

    @Test
    fun malformedIfoGivesNull() {
        assertNull(IfoParser.parseVts(ByteArray(10), 1))
        assertNull(IfoParser.parseVts(TestDiscs.resource("dvd_VTS_01_0.IFO").copyOf(1024), 1))
        assertNull(IfoParser.parseTitleTable(ByteArray(5000)))
    }
}
