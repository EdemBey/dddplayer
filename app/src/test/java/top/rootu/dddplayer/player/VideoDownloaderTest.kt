package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import top.rootu.dddplayer.logic.CastLogic
import top.rootu.dddplayer.model.SubtitleItem
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
class VideoDownloaderTest {

    @get:Rule val folder = TemporaryFolder()

    private val requests = CopyOnWriteArrayList<HttpRequest>()
    private val waits = CopyOnWriteArrayList<Long>()
    private var handler: (HttpRequest) -> HttpReply = { HttpReply(404) }
    private val server = MiniHttpServer(0) { requests += it; handler(it) }
    private val base get() = "http://127.0.0.1:${server.port}"
    private val movie = Random(1).nextBytes(300_000).also { byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()).copyInto(it) }

    @After fun tearDown() = server.close()

    private fun downloader(
        url: String, master: HlsMultivariantPlaylist? = null, audio: String? = null, subtitles: List<SubtitleItem> = emptyList()
    ): VideoDownloader {
        val request = DownloadRequest(
            "Film", Uri.parse(url), null, mapOf("Referer" to "https://site/"), subtitles, 60_000, master, null, audio
        )
        return VideoDownloader(
            request, PlaybackHttp.sourceFactory(RuntimeEnvironment.getApplication(), request.headers), folder.root, { _, _ -> }, { waits += it }
        )
    }

    private fun ranged(data: ByteArray, request: HttpRequest): HttpReply {
        val start = CastLogic.parseRange(request.headers["range"])?.first?.toInt() ?: return HttpReply(200, emptyMap(), data)
        return HttpReply(206, mapOf("Content-Range" to "bytes $start-${data.size - 1}/${data.size}"), data.copyOfRange(start, data.size))
    }

    /** Promises the whole length and drops the connection after [count] bytes. */
    private fun brokenOff(data: ByteArray, count: Int) = HttpReply(200, emptyMap(), ByteArrayInputStream(data, 0, count), data.size.toLong())

    @Test
    fun `a stream that is cut off goes on from the same byte with the headers of the video`() {
        handler = { if (requests.size == 1) brokenOff(movie, 100_000) else ranged(movie, it) }
        val file = downloader("$base/get?id=1").run()
        assertEquals("Film.mkv", file.name)
        assertArrayEquals(movie, file.readBytes())
        assertEquals(2, requests.size)
        assertEquals("bytes=100000-", requests[1].headers["range"])
        assertTrue(requests.all { it.headers["referer"] == "https://site/" })
        assertEquals(listOf("Film.mkv"), folder.root.list()!!.toList())
    }

    @Test
    fun `gives up when nothing comes and goes on when it is run again`() {
        handler = { if (requests.size == 1) brokenOff(movie, 100_000) else HttpReply(403) }
        val downloader = downloader("$base/film")
        assertThrows(java.io.IOException::class.java) { downloader.run() }
        handler = { ranged(movie, it) }
        assertArrayEquals(movie, downloader.run().readBytes())
        assertEquals("bytes=100000-", requests.last().headers["range"])
    }

    @Test
    fun `another file by the same link is not joined to the old one`() {
        handler = { if (requests.size == 1) brokenOff(movie, 100_000) else HttpReply(403) }
        val downloader = downloader("$base/film")
        assertThrows(java.io.IOException::class.java) { downloader.run() }
        val longer = movie + movie
        handler = { ranged(longer, it) }
        assertArrayEquals(longer, downloader.run().readBytes())
    }

    @Test
    fun `subtitles that broke off are not left next to the video`() {
        handler = { if (it.target == "/ru.srt") brokenOff(movie, 1000) else ranged(movie, it) }
        val downloader = downloader("$base/film", subtitles = listOf(SubtitleItem(Uri.parse("$base/ru.srt"), "ru")))
        downloader.run()
        assertEquals(listOf("Film.mkv"), folder.root.list()!!.toList())
        assertEquals(onDisk(), downloader.files.toSet())
    }

    @Test
    fun `a page about a block is not a video`() {
        handler = { HttpReply(200, emptyMap(), "<html>blocked</html>".toByteArray()) }
        val downloader = downloader("$base/film")
        assertThrows(java.io.IOException::class.java) { downloader.run() }
        downloader.discard()
        assertEquals(0, folder.root.list()!!.size)
    }

    @Test
    fun `subtitles are saved next to the video`() {
        handler = { if (it.target == "/ru.srt") HttpReply(200, emptyMap(), "1".toByteArray()) else ranged(movie, it) }
        val downloader = downloader("$base/film", subtitles = listOf(SubtitleItem(Uri.parse("$base/ru.srt"), "Русские")))
        downloader.run()
        assertEquals(setOf("Film.mkv", "Film.Русские.srt"), folder.root.list()!!.toSet())
        assertEquals(onDisk(), downloader.files.toSet())
    }

    @Test
    fun `two downloads with the same title do not touch each other`() {
        handler = { HttpReply(403) }
        val first = downloader("$base/1")
        assertThrows(java.io.IOException::class.java) { first.run() }
        val other = movie.copyOf().also { it[5000]++ }
        handler = { if (it.target == "/1") ranged(movie, it) else brokenOff(other, 1000) }
        val second = downloader("$base/2")
        assertThrows(java.io.IOException::class.java) { second.run() }
        assertEquals("Film.mkv", first.run().name)
        handler = { ranged(other, it) }
        val file = second.run()
        assertEquals("Film (2).mkv", file.name)
        assertArrayEquals(other, file.readBytes())
        // Cancelled while it was being saved
        second.discard()
        assertEquals(listOf("Film.mkv"), folder.root.list()!!.toList())
        assertArrayEquals(movie, java.io.File(folder.root, "Film.mkv").readBytes())
    }

    @Test
    fun `a saved file with the name in another case is not replaced`() {
        folder.newFile("FILM.mkv").writeText("old")
        handler = { ranged(movie, it) }
        assertEquals("Film (2).mkv", downloader("$base/film").run().name)
        assertEquals("old", java.io.File(folder.root, "FILM.mkv").readText())
    }

    /** What "Delete from the device" has to delete. */
    private fun onDisk() = folder.root.walk().filter { it.isFile }.toSet()

    private fun master(text: String) =
        HlsPlaylistParser().parse(Uri.parse("$base/master.m3u8"), text.byteInputStream()) as HlsMultivariantPlaylist

    private fun serveFiles(files: Map<String, ByteArray>) {
        handler = { request -> files[request.target.removePrefix("/")]?.let { HttpReply(200, emptyMap(), it) } ?: HttpReply(404) }
    }

    private fun segment(seed: Int) = Random(seed).nextBytes(1000).also { it[0] = 0x47 }

    @Test
    fun `an encrypted HLS of the best quality becomes one file`() {
        val key = Random(9).nextBytes(16)
        fun encrypted(data: ByteArray, number: Int) = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16).also { it[15] = number.toByte() }))
            doFinal(data)
        }
        serveFiles(
            mapOf(
                "hd/index.m3u8" to ("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:5\n#EXT-X-KEY:METHOD=AES-128,URI=\"/key\"\n" +
                    "#EXTINF:6,\n1.ts\n#EXTINF:6,\n2.ts\n#EXT-X-ENDLIST\n").toByteArray(),
                "key" to key, "hd/1.ts" to encrypted(segment(1), 5), "hd/2.ts" to encrypted(segment(2), 6)
            )
        )
        val master = master(
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100,RESOLUTION=640x360\nsd/index.m3u8\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=900,RESOLUTION=1920x1080\nhd/index.m3u8\n"
        )
        val file = downloader("$base/master.m3u8", master).run()
        assertEquals("Film.ts", file.name)
        assertArrayEquals(segment(1) + segment(2), file.readBytes())
    }

    @Test
    fun `an fMP4 gets an index`() {
        // The real file is cut into what a server would send
        val source = javaClass.getResourceAsStream("/unindexed/frag.mp4")!!.readBytes()
        val boxes = generateSequence(0) { it + ByteBuffer.wrap(source).getInt(it) }.takeWhile { it < source.size - 8 }.toList()
        fun type(at: Int) = String(source, at + 4, 4)
        val starts = boxes.filter { type(it) == "moof" }
        val ends = starts.drop(1) + (boxes.firstOrNull { it > starts.last() && type(it) != "mdat" } ?: source.size)
        val segments = starts.zip(ends) { from, to -> source.copyOfRange(from, to) }
        val seconds = 90.0 / segments.size
        serveFiles(
            mapOf(
                "v.m3u8" to ("#EXTM3U\n#EXT-X-TARGETDURATION:60\n#EXT-X-MAP:URI=\"init.mp4\"\n" +
                    segments.indices.joinToString("") { "#EXTINF:$seconds,\n$it.m4s\n" } + "#EXT-X-ENDLIST\n").toByteArray(),
                "init.mp4" to source.copyOf(starts[0])
            ) + segments.mapIndexed { i, data -> "$i.m4s" to data }
        )
        val file = downloader("$base/master.m3u8", master("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900\nv.m3u8\n")).run()
        val data = file.readBytes()
        assertEquals("Film.mp4", file.name)
        // Nothing else has changed
        val media = data.size - segments.sumOf { it.size }
        assertArrayEquals(source.copyOfRange(starts[0], ends.last()), data.copyOfRange(media, data.size))

        var map: SeekMap? = null
        val stream = data.inputStream()
        val input = DefaultExtractorInput({ target, offset, length -> stream.read(target, offset, length) }, 0, data.size.toLong())
        val extractor = FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED)
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int) = DiscardingTrackOutput()
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) { map = seekMap }
        })
        while (extractor.read(input, PositionHolder()) != Extractor.RESULT_END_OF_INPUT) Unit
        assertTrue(map!!.isSeekable)
        assertEquals(90.0, map!!.durationUs / 1e6, 2.0)
        val marks = top.rootu.dddplayer.logic.ContainerMarks.FragmentedMp4().apply { readHead(data, media) }
        for (second in 0..85 step 5) {
            val point = map!!.getSeekPoints(second * 1_000_000L).first
            val timeUs = marks.timeAt(data, point.position.toInt(), data.size)
            assertEquals("at $second", point.timeUs, timeUs)
            assertTrue("at $second: $timeUs", timeUs <= maxOf(second * 1_000_000L, marks.timeAt(data, media, data.size)))
        }
    }

    @Test
    fun `separate audio is kept as a local HLS with the voice that was playing`() {
        fun list(name: String) =
            ("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MAP:URI=\"$name-init.mp4\"\n#EXTINF:6,\n$name-1.m4s\n#EXTINF:4.5,\n$name-2.m4s\n#EXT-X-ENDLIST\n").toByteArray()
        val files = listOf("video", "ru", "en").flatMapIndexed { i, name ->
            listOf("$name.m3u8" to list(name), "$name-init.mp4" to segment(i * 10), "$name-1.m4s" to segment(i * 10 + 1), "$name-2.m4s" to segment(i * 10 + 2))
        }.toMap()
        serveFiles(files)
        val master = master(
            "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Русский\",DEFAULT=YES,URI=\"ru.m3u8\"\n" +
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=900,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\",AUDIO=\"a\"\nvideo.m3u8\n"
        )
        val downloader = downloader("$base/master.m3u8", master, audio = "1:a:English")
        val file = downloader.run()
        assertEquals(onDisk(), downloader.files.toSet())
        assertEquals("Film/Film.m3u8", file.relativeTo(folder.root).invariantSeparatorsPath)
        assertTrue(requests.none { it.target.startsWith("/ru") })

        val uri = Uri.parse("file:///" + file.invariantSeparatorsPath.removePrefix("/")) // Uri.fromFile keeps the backslashes of Windows
        val saved = HlsPlaylistParser().parse(uri, file.inputStream()) as HlsMultivariantPlaylist
        assertEquals("English", saved.audios.single().name)
        assertEquals(1080, saved.variants.single().format.height)
        for ((url, seeds) in listOf(saved.variants[0].url to 0, saved.audios[0].url!! to 20)) {
            val media = HlsPlaylistParser(saved, null).parse(url, java.io.File(url.path!!).inputStream()) as HlsMediaPlaylist
            assertTrue(media.hasEndTag)
            assertEquals(10_500_000, media.durationUs)
            val data = java.io.File(java.io.File(url.path!!).parentFile, media.segments[0].url).readBytes()
            fun cut(s: HlsMediaPlaylist.SegmentBase) = data.copyOfRange(s.byteRangeOffset.toInt(), (s.byteRangeOffset + s.byteRangeLength).toInt())
            assertArrayEquals(segment(seeds), cut(media.segments[0].initializationSegment!!))
            assertArrayEquals(segment(seeds + 1), cut(media.segments[0]))
            assertArrayEquals(segment(seeds + 2), cut(media.segments[1]))
        }
    }

    @Test
    fun `a segment that always breaks off is not asked for forever`() {
        val list = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n1.ts\n#EXTINF:6,\n2.ts\n#EXT-X-ENDLIST\n".toByteArray()
        handler = {
            when (it.target) {
                "/v.m3u8" -> HttpReply(200, emptyMap(), list)
                "/1.ts" -> HttpReply(200, emptyMap(), segment(1))
                "/2.ts" -> if (requests.size > 100) HttpReply(200, emptyMap(), segment(2)) else brokenOff(segment(2), if (requests.size % 2 == 0) 300 else 600)
                else -> HttpReply(404)
            }
        }
        val downloader = downloader("$base/v.m3u8", master("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n"))
        assertThrows(java.io.IOException::class.java) { downloader.run() }
        handler = { HttpReply(200, emptyMap(), if (it.target == "/v.m3u8") list else segment(2)) }
        assertArrayEquals(segment(1) + segment(2), downloader.run().readBytes())
    }

    @Test
    fun `a live stream is refused`() {
        serveFiles(mapOf("live.m3u8" to "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n1.ts\n".toByteArray()))
        val error = assertThrows(DownloadException::class.java) {
            downloader("$base/live.m3u8", master("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlive.m3u8\n")).run()
        }
        assertEquals(DownloadException.Reason.LIVE, error.reason)
    }
}
