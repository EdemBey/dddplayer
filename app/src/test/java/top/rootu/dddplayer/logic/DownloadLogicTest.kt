package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadLogicTest {

    @Test
    fun `a title becomes a safe file name`() {
        assertEquals("Фильм 1 2", DownloadLogic.fileName("Фильм: 1/2."))
        assertEquals("movie", DownloadLogic.fileName("movie.mkv"))
        assertEquals("video", DownloadLogic.fileName("../"))
        assertTrue(DownloadLogic.fileName("ы".repeat(500)).toByteArray().size <= 150)
    }

    @Test
    fun `the progress has no percent when the length is unknown`() {
        val units = listOf("B", "KB", "MB", "GB")
        assertEquals("17.3% · 735.5 MB", DownloadLogic.progress(17.34f, 771_227_648, units))
        assertEquals("10.0 MB", DownloadLogic.progress(0f, 10L shl 20, units))
    }

    @Test
    fun `the container is known by its head`() {
        assertEquals("mkv", DownloadLogic.extensionOf(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)))
        assertEquals("mp4", DownloadLogic.extensionOf("\u0000\u0000\u0000 ftypisom".toByteArray()))
        assertEquals("ts", DownloadLogic.extensionOf(ByteArray(12).also { it[0] = 0x47 }))
        assertEquals("avi", DownloadLogic.extensionOf("RIFF0000AVI ".toByteArray()))
        assertEquals("wav", DownloadLogic.extensionOf("RIFF0000WAVE".toByteArray()))
        assertEquals(null, DownloadLogic.extensionOf(ByteArray(12)))
    }

    @Test
    fun `the pace holds the speed and slows down after a break`() {
        var now = 0L
        val pace = DownloadLogic.Pace { now }
        assertEquals(1000, pace.advance(100_000.0)) // 100 s of video at 100x
        now = 1000
        assertEquals(0, pace.advance(0.0))
        pace.slowDown()
        assertEquals(30, pace.speed)
        assertEquals(1000, pace.advance(30_000.0))
        repeat(10) { pace.slowDown() }
        assertEquals(2, pace.speed)
    }

    @Test
    fun `a slow network does not give the right to a burst`() {
        var now = 0L
        val pace = DownloadLogic.Pace { now }
        now = 60_000
        assertEquals(0, pace.advance(1000.0))
        assertEquals(1000, pace.advance(100_000.0))
    }
}
