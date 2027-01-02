package top.rootu.dddplayer.logic

import android.net.Uri
import org.json.JSONObject
import androidx.core.net.toUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import top.rootu.dddplayer.model.EndingOverlay
import top.rootu.dddplayer.model.MediaItem
import top.rootu.dddplayer.model.SkipSegment
import top.rootu.dddplayer.model.StereoInputType
import top.rootu.dddplayer.model.SubtitleItem
import top.rootu.dddplayer.model.TmdbRef
import top.rootu.dddplayer.model.UrlQuality
import top.rootu.dddplayer.model.Voiceover

@RunWith(RobolectricTestRunner::class)
class CastLogicTest {

    private val base = "http://192.168.1.5:38383/token/0"

    private fun item(uri: String) = MediaItem(uri = Uri.parse(uri))

    @Test
    fun `everything known about a video survives the way`() {
        val item = MediaItem(
            uri = Uri.parse("https://cdn/film.m3u8?t=1&x=%20"), title = "Фильм", filename = "film.mkv", posterUri = Uri.parse("https://cdn/p.jpg"),
            group = "Кино", headers = mapOf("Referer" to "https://site/", "Cookie" to "a=b; c=\"d\""),
            subtitles = listOf(SubtitleItem(Uri.parse("https://cdn/ru.srt"), "Русские", "ru.srt", "application/x-subrip")),
            startPositionMs = 734_000, stereoType = StereoInputType.entries.last(), urlQualities = listOf(UrlQuality("1080p", "https://cdn/1080")),
            qualitySourceUrl = "https://api/q", voiceoverSourceUrl = "https://api/v",
            voiceovers = listOf(Voiceover("1", "Дубляж", "https://cdn/v", true, listOf(UrlQuality("720p", "https://cdn/720")))),
            resumeKey = "key", knownPositionMs = 5, endingOverlay = EndingOverlay("https://m", "https://s"),
            skipSegments = listOf(SkipSegment("op", 1, 2)), skipSegmentsUrls = listOf("https://seg"), skipAniskipUrls = listOf("https://ani"),
            audioNames = listOf("Рус", ""), audioPick = 1, tmdb = TmdbRef(1396, 2, 3)
        )
        val json = JSONObject(CastLogic.encode(CastPlaylist(listOf(item), 0)) { _, url -> url }.toString())
        val back = CastLogic.decode(json)!!
        assertEquals(item, back.items.single().copy(uuid = item.uuid))
    }

    @Test
    fun `videos that the other device cannot open are left out and the index follows`() {
        val list = CastPlaylist(listOf(item("http://127.0.0.1:9118/1"), item("https://cdn/2"), item("file:///3.mkv")), 1)
        val link = { _: MediaItem, url: String -> url.takeIf { !CastLogic.isLocalOnly(it, emptySet()) } }
        val sent = CastLogic.decode(CastLogic.encode(list, link = link)!!)!!
        assertEquals("https://cdn/2", sent.items[sent.index].uri.toString())
        assertEquals(1, sent.items.size)
        assertNull(CastLogic.encode(list.copy(index = 0), link = link))
    }

    @Test
    fun `links to local files are not accepted from the network`() {
        fun message(uri: String) = JSONObject("""{"items":[{"uri":"$uri"}],"index":0}""")
        for (uri in listOf("file:///data/data/x", "content://x/1", "smb://host/a", "torbox://1/2/x")) assertNull(CastLogic.decode(message(uri)))
        assertEquals(1, CastLogic.decode(message("magnet:?xt=urn:btih:00"))!!.items.size)
        assertNull(CastLogic.decode(message("https://a").put("index", 7)))
    }

    @Test
    fun `which links live only on this device`() {
        val own = setOf("192.168.1.5")
        for (url in listOf("http://127.0.0.1:9118/x", "http://localhost/x", "http://192.168.1.5:80/x", "http://[::1]/x", "content://a/b", "smb://nas/a")) {
            assertTrue(url, CastLogic.isLocalOnly(url, own))
        }
        for (url in listOf("https://cdn.site/x", "http://192.168.1.50/x", "magnet:?xt=urn:btih:00")) assertFalse(url, CastLogic.isLocalOnly(url, own))
    }

    @Test
    fun `a link behind the proxy is restored byte for byte`() {
        for (url in listOf(
            "https://cdn.site:8443/a/b%20c/d.m3u8?sig=a%2Fb+c&e=1", "http://host/", "http://[::1]:90/x?u=https://other/y", "https://cdn/seg-\$Number\$.m4s"
        )) assertEquals(url, CastLogic.target(CastLogic.proxied(base, url).removePrefix(base)))
        assertNull(CastLogic.target("/file/x/etc"))
        // The film chosen in the menu of a disc
        assertEquals("$base/http/host/disc.iso?a=1#00012", CastLogic.proxied(base, "http://host/disc.iso?a=1#00012"))
    }

    @Test
    fun `all links of an HLS playlist go through the proxy`() {
        val text = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"/key?a=1\",IV=0x1\n#EXTINF:6,\nseg/1.ts?x=1\n#EXTINF:6,\nhttps://other/2.ts\n"
        assertEquals(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"$base/https/cdn/key?a=1\",IV=0x1\n#EXTINF:6,\n$base/https/cdn/v/seg/1.ts?x=1\n" +
                "#EXTINF:6,\n$base/https/other/2.ts\n",
            CastLogic.rewriteHls(text, "https://cdn/v/index.m3u8", base) { error(it) }
        )
    }

    @Test
    fun `a playlist opens only the files next to it`() {
        fun rewrite(link: String, playlist: String) = CastLogic.rewriteHls(link, playlist, base) { "local:$it" }
        assertEquals("local:file:///d/Film/.video.mp4", rewrite(".video.mp4", "file:///d/Film/Film.m3u8"))
        for (link in listOf("../other.mp4", "%2e%2e/other.mp4", "a%2F..%2F..%2Fother.mp4")) assertEquals(link, rewrite(link, "file:///d/Film/Film.m3u8"))
        assertEquals("file:///d/Film/x.mp4", rewrite("file:///d/Film/x.mp4", "https://cdn/v/index.m3u8"))
    }

    @Test
    fun `who is asking`() {
        assertTrue(CastLogic.isBehindProxy("http://192.168.1.5:38383/abc/0/https/cdn/x".toUri(), "abc"))
        for (token in listOf("", "ab", "0", "cdn")) assertFalse(CastLogic.isBehindProxy("http://192.168.1.5:38383/abc/0/https/cdn/x".toUri(), token))
        for (host in listOf("192.168.1.5:38383", "192.168.1.5", "[fe80::1]:38383")) assertTrue(CastLogic.isIpHost(host))
        for (host in listOf(null, "", "evil.site:38383", "1.2.3.4.evil.site")) assertFalse(CastLogic.isIpHost(host))
    }

    @Test
    fun `full links of DASH and JSON go through the proxy`() {
        assertEquals(
            "<MPD xmlns:x=\"http://www.w3.org/x\"><BaseURL>$base/https/cdn/v/</BaseURL><S media=\"$base/https/cdn/\$Number\$.m4s\"/>",
            CastLogic.rewriteDash("<MPD xmlns:x=\"http://www.w3.org/x\"><BaseURL>https://cdn/v/</BaseURL><S media=\"https://cdn/\$Number\$.m4s\"/>", base)
        )
        assertEquals("""{"url":"$base/http/127.0.0.1%3A9118/a"}""", CastLogic.rewriteJson("""{"url":"http:\/\/127.0.0.1:9118\/a"}""", base))
    }

    @Test
    fun ranges() {
        assertEquals(100L to null, CastLogic.parseRange("bytes=100-"))
        assertEquals(0L to 9L, CastLogic.parseRange("bytes=0-9"))
        for (bad in listOf(null, "bytes=-5", "bytes=9-1", "x", "bytes=0-1,5-6")) assertNull(CastLogic.parseRange(bad))
    }
}
