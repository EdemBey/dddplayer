package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscLogicTest {

    @Test
    fun `images are discs anywhere, folders only where they can be listed`() {
        assertTrue(DiscLogic.isDisc("https", "Film.ISO"))
        assertTrue(DiscLogic.isDisc("file", "BDMV"))
        assertTrue(DiscLogic.isDisc("smb", "video_ts"))
        assertFalse(DiscLogic.isDisc("https", "BDMV"))
        assertFalse(DiscLogic.isDisc("file", "BDMV.mkv"))
        assertFalse(DiscLogic.isDisc("file", null))
    }

    @Test
    fun `a disc folder is named by the folder around it`() {
        assertEquals("Film.2010.BDMV", DiscLogic.fileName("BDMV", "Film.2010"))
        assertEquals("BDMV", DiscLogic.fileName("BDMV", ""))
        assertEquals("a.mkv", DiscLogic.fileName("a.mkv", "Film"))
    }

    @Test
    fun `disc folders are shown as videos, usual ones as folders`() {
        assertTrue(FileEntry("VIDEO_TS", "/a/VIDEO_TS", true, isDisc = true).isVideo)
        // Without its tables the folder is opened to play separate files
        assertFalse(FileEntry("VIDEO_TS", "/a/VIDEO_TS", true).isVideo)
        assertTrue(DiscLogic.hasIndex(listOf("video_ts.ifo", "VTS_01_1.VOB")))
        assertTrue(DiscLogic.hasIndex(listOf("PLAYLIST", "STREAM")))
        assertFalse(DiscLogic.hasIndex(listOf("VTS_01_1.VOB", "STREAM")))
        assertFalse(FileEntry("Films", "/a/Films", true).isVideo)
        assertTrue(FileEntry("film.iso", "/a/film.iso", false).isVideo)
    }
}
