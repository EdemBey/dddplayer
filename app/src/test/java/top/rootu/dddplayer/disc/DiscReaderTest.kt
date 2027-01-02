package top.rootu.dddplayer.disc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DiscReaderTest {
    private val samples = File("C:/Users/ban/Developer/disc-samples")

    private fun imageFiles(file: File): IsoFiles = IsoFiles(LocalBytes(file))

    @Test
    fun sintelBlurayIso() {
        val iso = File(samples, "Sintel-Bluray.iso")
        Assume.assumeTrue(iso.isFile)
        val files = imageFiles(iso)
        try {
            val title = DiscReader.readMainTitle(files)
            assertNotNull(title)
            assertEquals(DiscKind.BLURAY, title!!.kind)
            assertEquals(888_000_000L, title.durationUs)
            val seg = title.segments.single()
            assertEquals(listOf("BDMV/STREAM/00000.m2ts"), seg.paths)
            assertEquals(600_000_000L, seg.startUs)
            assertEquals(888_000_000L, seg.durationUs)
            val clip = files.open("BDMV/STREAM/00000.m2ts")
            assertNotNull(clip)
            val clipSize = clip!!.size
            clip.close()
            assertEquals(listOf(0L until clipSize), seg.ranges)
            assertEquals(listOf(DiscTrack(0x1100, "eng")), title.audio)
            assertEquals(10, title.subtitles.size)
            assertEquals((0..9).map { 0x1200 + it }, title.subtitles.map { it.streamId })
            assertEquals("ger", title.subtitles.first().language)
            assertEquals("vie", title.subtitles.last().language)
            assertEquals(8, title.chaptersUs.size)
            assertEquals(0L, title.chaptersUs.first())
            assertFalse(DiscReader.isEncrypted(files, title))
        } finally {
            files.close()
        }
    }

    @Test
    fun dvdFolderAndIso() {
        val folder = File(samples, "dvd")
        val iso = File(samples, "dvd.iso")
        Assume.assumeTrue(folder.isDirectory && iso.isFile)
        val local = LocalFiles(folder)
        try {
            val title = DiscReader.readMainTitle(local)
            checkDvdTitle(title, "folder", local)
            assertFalse(DiscReader.isEncrypted(local, title!!))
        } finally {
            local.close()
        }
        val image = imageFiles(iso)
        try {
            val title = DiscReader.readMainTitle(image)
            checkDvdTitle(title, "iso", image)
            assertFalse(DiscReader.isEncrypted(image, title!!))
        } finally {
            image.close()
        }
    }

    private fun checkDvdTitle(title: DiscTitle?, label: String, files: DiscFiles) {
        assertNotNull("$label title", title)
        assertEquals("$label kind", DiscKind.DVD, title!!.kind)
        assertEquals("$label duration", 60_000_000L, title.durationUs)
        val seg = title.segments.single()
        assertEquals(listOf("VIDEO_TS/VTS_01_1.VOB"), seg.paths)
        assertNull(seg.startUs)
        assertEquals(3, seg.ranges.size)
        assertEquals(431L * 2048, seg.ranges[0].first)
        assertEquals(20785L * 2048 - 1, seg.ranges[2].last)
        assertEquals(listOf(0L, 19_800_000L, 40_200_000L), title.chaptersUs)
        assertEquals(
            listOf(
                DiscTrack(0x80, "en"),
                DiscTrack(0xA0, "ru"),
                DiscTrack(0x81, "de")
            ),
            title.audio
        )
        assertEquals(listOf(DiscTrack(0x20, "en")), title.subtitles)
        assertEquals(16, title.palette!!.size)
        assertEquals(0xFFFFFF, title.palette!![0])
        val vob = files.open("VIDEO_TS/VTS_01_1.VOB")
        assertNotNull(vob)
        vob!!.close()
    }

    @Test
    fun realDvdStructureIso() {
        val iso = File(samples, "dvdnav_sub_mapping_title8.iso")
        Assume.assumeTrue(iso.isFile)
        val files = imageFiles(iso)
        try {
            val title = DiscReader.readMainTitle(files)
            assertNotNull(title)
            assertEquals(DiscKind.DVD, title!!.kind)
            assertTrue(title.durationUs > 500_000_000L)
            assertTrue(title.segments.isNotEmpty())
            val ifo = files.open("VIDEO_TS/VTS_04_0.IFO")
            assertNotNull(ifo)
            val bytes = ByteArray(ifo!!.size.toInt())
            var off = 0
            while (off < bytes.size) {
                val n = ifo.read(off.toLong(), bytes, off, bytes.size - off)
                if (n <= 0) break
                off += n
            }
            ifo.close()
            val vts = IfoParser.parseVts(bytes, 4, listOf("VIDEO_TS/VTS_04_1.VOB"))
            assertNotNull(vts)
            val t8 = vts!!.first { it.vtsTitleNr == 1 }
            assertEquals(20, t8.title.chaptersUs.size)
            assertEquals(4, t8.title.subtitles.size)
            assertEquals(0x20, t8.title.subtitles[0].streamId)
            assertEquals(0x22, t8.title.subtitles[1].streamId)
            assertEquals(0x24, t8.title.subtitles[2].streamId)
            assertEquals(0x26, t8.title.subtitles[3].streamId)
        } finally {
            files.close()
        }
    }

    @Test
    fun shrekBlurayFolder() {
        val bdmv = File(samples, "shrek/BDMV")
        Assume.assumeTrue(File(bdmv, "PLAYLIST/00800.mpls").isFile)
        for (root in listOf(File(samples, "shrek"), bdmv)) {
            val files = LocalFiles(root)
            try {
                val title = DiscReader.readMainTitle(files)
                assertNotNull("root=$root", title)
                assertEquals(DiscKind.BLURAY, title!!.kind)
                assertEquals(1, title.segments.size)
                val seg = title.segments.single()
                assertEquals(1, seg.paths.size)
                assertTrue(seg.paths[0].endsWith("STREAM/00800.m2ts"))
                assertEquals(5_408_444_688L, title.durationUs)
                assertEquals(
                    listOf(
                        DiscTrack(0x1100, "eng"),
                        DiscTrack(0x1101, "ces"),
                        DiscTrack(0x1102, "hun"),
                        DiscTrack(0x1103, "pol"),
                        DiscTrack(0x1104, "rus")
                    ),
                    title.audio
                )
                assertEquals(12, title.subtitles.size)
                assertEquals(0x1200, title.subtitles.first().streamId)
                assertEquals("ces", title.subtitles.first().language)
                assertEquals(0x120b, title.subtitles.last().streamId)
                assertEquals("pol", title.subtitles.last().language)
                assertEquals(21, title.chaptersUs.size)
                val vob = files.open(seg.paths[0])
                assertNotNull(vob)
                vob!!.close()
            } finally {
                files.close()
            }
        }
    }

    @Test
    fun missingClipsDoNotBreakMainTitle() {
        val dir = Files.createTempDirectory("ddd-bd-missing").toFile()
        try {
            val playlistDir = File(dir, "BDMV/PLAYLIST").apply { mkdirs() }
            val streamDir = File(dir, "BDMV/STREAM").apply { mkdirs() }
            // Two clips; only the first exists.
            File(playlistDir, "00000.mpls").writeBytes(
                TestDiscs.buildMpls(
                    listOf(
                        Triple("00000", 0L, 450_000L),
                        Triple("00001", 450_000L, 900_000L)
                    )
                )
            )
            File(streamDir, "00000.m2ts").writeBytes(ByteArray(4096))
            val files = LocalFiles(dir)
            val title = DiscReader.readMainTitle(files)
            assertNotNull(title)
            assertEquals(2, title!!.segments.size)
            assertEquals(listOf(0L until 4096L), title.segments[0].ranges)
            assertTrue(title.segments[1].ranges.isEmpty())
            assertEquals(20_000_000L, title.durationUs)
            files.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fakeLongPlaylistIsIgnoredAndTieBreaks() {
        val dir = Files.createTempDirectory("ddd-bd-select").toFile()
        try {
            val playlistDir = File(dir, "BDMV/PLAYLIST").apply { mkdirs() }
            val streamDir = File(dir, "BDMV/STREAM").apply { mkdirs() }
            File(streamDir, "00000.m2ts").writeBytes(ByteArray(1024))
            File(streamDir, "00001.m2ts").writeBytes(ByteArray(1024))
            // 00000 repeats the same item 10 times (raw 100s, unique 10s).
            File(playlistDir, "00000.mpls").writeBytes(
                TestDiscs.buildMpls(List(10) { Triple("00000", 0L, 450_000L) })
            )
            // 00001 is 60s with 2 chapters and an audio track.
            File(playlistDir, "00001.mpls").writeBytes(
                TestDiscs.buildMpls(
                    listOf(Triple("00000", 0L, 2_700_000L)),
                    audio = listOf(0x1100 to "eng"),
                    pg = listOf(0x1200 to "eng"),
                    marks = listOf(0 to 0L, 0 to 1_350_000L)
                )
            )
            val files = LocalFiles(dir)
            val title = DiscReader.readMainTitle(files)
            assertNotNull(title)
            assertEquals(60_000_000L, title!!.durationUs)
            assertEquals(listOf(DiscTrack(0x1100, "eng")), title.audio)
            assertEquals(2, title.chaptersUs.size)
            files.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sector(streamId: Int, flags: Int) = ByteArray(2048).also { it[17] = streamId.toByte(); it[20] = flags.toByte() }

    @Test
    fun failedReadIsNotAnEmptyDisc() {
        val broken = object : DiscFiles {
            override fun list(path: String): List<DiscEntry>? = throw java.io.IOException("lost")
            override fun open(path: String): DiscBytes? = throw java.io.IOException("lost")
            override fun close() = Unit
        }
        assertTrue(runCatching { DiscReader.readMainTitle(broken) }.exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun encryptedDetection() {
        val dir = Files.createTempDirectory("ddd-bd-enc").toFile()
        try {
            val playlistDir = File(dir, "BDMV/PLAYLIST").apply { mkdirs() }
            val streamDir = File(dir, "BDMV/STREAM").apply { mkdirs() }
            File(playlistDir, "00000.mpls").writeBytes(
                TestDiscs.buildMpls(listOf(Triple("00000", 0L, 450_000L)))
            )
            val clip = File(streamDir, "00000.m2ts")
            // Packets with the copy permission bits, then the same without the readable sync bytes
            val open = ByteArray(32 * 192) { i -> if (i % 192 == 4) 0x47 else if (i % 192 == 0) 0xC0.toByte() else 1 }
            clip.writeBytes(open.copyOf().also { it.fill(1, 16) })
            val files = LocalFiles(File(dir, "BDMV"))
            val title = DiscReader.readMainTitle(files)!!
            assertTrue(DiscReader.isEncrypted(files, title))
            // The bits are left on a disc without the protection
            clip.writeBytes(open)
            assertFalse(DiscReader.isEncrypted(files, title))
            files.close()
        } finally {
            dir.deleteRecursively()
        }

        val dvdDir = Files.createTempDirectory("ddd-dvd-enc").toFile()
        try {
            val videoTs = File(dvdDir, "VIDEO_TS").apply { mkdirs() }
            File(videoTs, "VIDEO_TS.IFO").writeBytes(TestDiscs.resource("dvd_VIDEO_TS.IFO"))
            File(videoTs, "VTS_01_0.IFO").writeBytes(TestDiscs.resource("dvd_VTS_01_0.IFO"))
            val vob = File(videoTs, "VTS_01_1.VOB")
            vob.writeBytes(sector(0xE0, 0xB0))
            val files = LocalFiles(dvdDir)
            val title = DiscReader.readMainTitle(files)!!
            assertTrue(DiscReader.isEncrypted(files, title))
            vob.writeBytes(sector(0xE0, 0x80) + sector(0xBE, 0xFF))
            assertFalse(DiscReader.isEncrypted(files, title))
            files.close()
            // The VIDEO_TS folder itself is also a valid disc root.
            val inner = LocalFiles(videoTs)
            assertNotNull(DiscReader.readMainTitle(inner))
            inner.close()
        } finally {
            dvdDir.deleteRecursively()
        }
    }

    @Test
    fun aPlaylistChosenInTheMenuIsReadInsteadOfTheMainFilm() {
        val dir = Files.createTempDirectory("ddd-bd-wanted").toFile()
        try {
            val playlistDir = File(dir, "BDMV/PLAYLIST").apply { mkdirs() }
            val streamDir = File(dir, "BDMV/STREAM").apply { mkdirs() }
            File(streamDir, "00000.m2ts").writeBytes(ByteArray(1024))
            File(streamDir, "00001.m2ts").writeBytes(ByteArray(1024))
            File(playlistDir, "00800.mpls").writeBytes(TestDiscs.buildMpls(listOf(Triple("00000", 0L, 2_700_000L))))
            File(playlistDir, "00007.mpls").writeBytes(TestDiscs.buildMpls(listOf(Triple("00001", 0L, 450_000L))))
            LocalFiles(dir).use { files ->
                assertEquals(800, DiscReader.readMainTitle(files)!!.playlist)
                val chosen = DiscReader.readMainTitle(files, 7)!!
                assertEquals(7, chosen.playlist)
                assertEquals(10_000_000L, chosen.durationUs)
                assertEquals(null, DiscReader.readMainTitle(files, 8))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
