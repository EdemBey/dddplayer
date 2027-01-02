package top.rootu.dddplayer.logic

import android.view.KeyEvent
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
    fun `a folder with a disc is the film itself unless it has other videos`() {
        assertEquals("BDMV", DiscLogic.discInside(listOf("CERTIFICATE", "BDMV"), listOf("cover.jpg")))
        assertEquals("video_ts", DiscLogic.discInside(listOf("video_ts"), emptyList()))
        assertEquals(null, DiscLogic.discInside(listOf("BDMV"), listOf("extras.mkv")))
        assertEquals(null, DiscLogic.discInside(listOf("Season 1"), emptyList()))
        // Bonus films next to the disc must stay within reach
        assertEquals(null, DiscLogic.discInside(listOf("BDMV", "Extras"), emptyList()))
        assertEquals(null, DiscLogic.discInside(listOf("BDMV"), listOf("soundtrack.flac")))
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

    @Test
    fun `keys of the remote are the keys of the disc menu`() {
        assertEquals(5, DiscLogic.menuKey(KeyEvent.KEYCODE_5))
        assertEquals(12, DiscLogic.menuKey(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(16, DiscLogic.menuKey(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(null, DiscLogic.menuKey(KeyEvent.KEYCODE_BACK))
    }

    @Test
    fun `a playlist in the address is read back as its number`() {
        assertEquals("00007", DiscLogic.playlistFragment(7))
        assertEquals(800, DiscLogic.playlistFragment(800).toIntOrNull())
    }
}
