package top.rootu.dddplayer.player

import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import top.rootu.dddplayer.model.MediaItem
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** The proxy of the phone over real sockets. */
@RunWith(RobolectricTestRunner::class)
class CastServiceTest {

    @get:Rule val folder = TemporaryFolder()

    private val seen = CopyOnWriteArrayList<HttpRequest>()
    private val movie = Random(1).nextBytes(200_000)
    private val origin = MiniHttpServer(0) { request ->
        seen += request
        when (request.target) {
            "/list.m3u8" -> HttpReply(200, mapOf("Content-Type" to "text/plain"), "#EXTM3U\n#EXTINF:6,\n/seg.ts?a=1\n".toByteArray())
            "/seg.ts?a=1" -> HttpReply(200, emptyMap(), movie)
            else -> HttpReply(403)
        }
    }
    private val deep = MiniHttpServer(0) { HttpReply(200, org.json.JSONArray(String(it.body)).toString()) }
    private val device = CastDevice("TV", "127.0.0.1", 1)
    private val proxy = CastService.openProxy(RuntimeEnvironment.getApplication(), device, "Film", "127.0.0.1")
    private val http = OkHttpClient()

    @After fun tearDown() {
        origin.close()
        deep.close()
    }

    private fun get(url: String, range: String? = null): Response =
        http.newCall(Request.Builder().url(url).apply { range?.let { header("Range", it) } }.build()).execute()

    @Test
    fun `a server of the phone is reached with the headers of the video`() {
        val url = "http://127.0.0.1:${origin.port}/list.m3u8"
        val item = MediaItem(uri = Uri.parse(url), headers = mapOf("Referer" to "https://site/"))
        val list = get(proxy.link(item, url)!!).body.string()
        val segment = list.lines()[2]
        assertTrue(segment, segment.contains(proxy.token))
        assertArrayEquals(movie, get(segment).body.bytes())
        assertEquals(listOf("/list.m3u8", "/seg.ts?a=1"), seen.map { it.target })
        assertTrue(seen.all { it.headers["referer"] == "https://site/" })
        assertEquals(403, get(segment.replace("seg.ts", "other.ts")).code)
    }

    @Test
    fun `a file of the phone is given by ranges`() {
        val file = folder.newFile("Мой фильм.mkv").apply { writeBytes(movie) }
        val uri = Uri.parse("file:///" + file.invariantSeparatorsPath.removePrefix("/")) // Uri.fromFile keeps the backslashes of Windows
        val link = proxy.link(MediaItem(uri = uri), uri.toString())!!
        assertEquals("Мой фильм.mkv", Uri.parse(link).lastPathSegment)
        assertArrayEquals(movie, get(link).body.bytes())
        get(link, "bytes=1000-1999").let {
            assertEquals(206, it.code)
            assertArrayEquals(movie.copyOfRange(1000, 2000), it.body.bytes())
        }
        get(link, "bytes=199000-").let {
            assertEquals("bytes 199000-199999/200000", it.header("Content-Range"))
            assertEquals(1000, it.body.bytes().size)
        }
    }

    @Test
    fun `a downloaded HLS with separate audio is given with its files`() {
        folder.newFile("Film.m3u8").writeText("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n.video.m3u8\n")
        folder.newFile(".video.m3u8").writeText("#EXTM3U\n#EXTINF:6,\n#EXT-X-BYTERANGE:1000@0\n.video.mp4\n#EXTINF:6,\n.video.mp4\n")
        folder.newFile(".video.mp4").writeBytes(movie)
        val uri = Uri.parse("file:///" + folder.root.invariantSeparatorsPath.removePrefix("/") + "/Film.m3u8")
        val main = get(proxy.link(MediaItem(uri = uri), uri.toString())!!).body.string()
        val media = get(main.lines()[2]).body.string().lines()
        assertEquals(media[3], media[5])
        assertArrayEquals(movie.copyOf(1000), get(media[3], "bytes=0-999").body.bytes())
    }

    @Test
    fun `a message nested too deep does not crash the app`() {
        val request = Request.Builder().url("http://127.0.0.1:${deep.port}/").post("[".repeat(60_000).toRequestBody()).build()
        assertEquals(503, http.newCall(request).execute().code)
    }

    @Test
    fun `a stranger gets nothing`() {
        val port = Uri.parse(proxy.base(0)).port
        proxy.link(MediaItem(uri = Uri.parse("http://a/")), "http://a/")
        assertEquals(404, get("http://127.0.0.1:$port/wrong/0/http/127.0.0.1%3A${origin.port}/list.m3u8").code)
        // "Receive video" is off
        val play = Request.Builder().url("http://127.0.0.1:$port/ddd/play").header(CastService.HEADER, "1").post("{}".toRequestBody()).build()
        assertEquals(403, http.newCall(play).execute().code)
        assertEquals(0, seen.size)
    }
}
