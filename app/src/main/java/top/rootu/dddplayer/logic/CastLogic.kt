package top.rootu.dddplayer.logic

import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.util.UriUtil
import org.json.JSONArray
import org.json.JSONObject
import top.rootu.dddplayer.model.EndingOverlay
import top.rootu.dddplayer.model.MediaItem
import top.rootu.dddplayer.model.SkipSegment
import top.rootu.dddplayer.model.StereoInputType
import top.rootu.dddplayer.model.SubtitleItem
import top.rootu.dddplayer.model.TmdbRef
import top.rootu.dddplayer.model.UrlQuality
import top.rootu.dddplayer.model.Voiceover

/** What one device sends to another: the playlist with everything known about it. */
data class CastPlaylist(
    val items: List<MediaItem>,
    val index: Int,
    /** A torrent goes as its magnet link: the file to start with and the position in it. */
    val startUri: String? = null,
    val startPositionMs: Long = 0
)

/** Pure parts of playing on another device: the message and the addresses of the proxy. */
object CastLogic {

    // ==================== ADDRESSES ====================

    fun isHttp(url: String) = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    /** The link works only on this device: a server of an app on the phone (Lampa), a file, a folder with a saved password. */
    fun isLocalOnly(url: String, ownAddresses: Set<String>): Boolean {
        if (TorrentLogic.isMagnet(url)) return false
        if (!isHttp(url)) return true
        val host = url.toUri().host?.lowercase()?.removeSurrounding("[", "]") ?: return true
        return host == "localhost" || host.startsWith("127.") || host == "0.0.0.0" || host == "::1" || host in ownAddresses
    }

    /**
     * The address of [url] behind the proxy. The path keeps its shape (`/https/host/dir/file?query`), so relative links
     * in playlists work by themselves, and so do the parameters a player adds.
     */
    fun proxied(base: String, url: String): String {
        val uri = url.toUri()
        val authority = Uri.encode(uri.encodedAuthority ?: return url)
        val query = uri.encodedQuery?.let { "?$it" }.orEmpty()
        return "$base/${uri.scheme!!.lowercase()}/$authority${uri.encodedPath.orEmpty().ifEmpty { "/" }}$query${fragment(uri)}"
    }

    /** With "#": the film of a disc image that was chosen in its menu. */
    fun fragment(uri: Uri): String = uri.encodedFragment?.let { "#$it" }.orEmpty()

    /** The other way: [path] is what follows the base, with the query. */
    fun target(path: String): String? {
        val parts = path.removePrefix("/").split('/', limit = 3)
        if (parts.size < 3 || parts[0] !in setOf("http", "https") || parts[1].isEmpty()) return null
        return "${parts[0]}://${Uri.decode(parts[1])}/${parts[2]}"
    }

    /** Whether [uri] was given by the proxy with this [token]. */
    fun isBehindProxy(uri: Uri, token: String) = uri.pathSegments.firstOrNull() == token

    private val IP_HOST = Regex("""(\d{1,3}(\.\d{1,3}){3}|\[[0-9a-fA-F:.]+])(:\d+)?""")

    /** Our apps come by the address. A name may be a web page that has pointed its own domain at us. */
    fun isIpHost(host: String?) = host != null && IP_HOST.matches(host)

    private val HLS_URI = Regex("URI=\"([^\"]*)\"")

    /** @param local a link for a neighbour of a playlist that is a file, not a page */
    fun rewriteHls(text: String, playlistUrl: String, base: String, local: (String) -> String): String {
        val folder = playlistUrl.substringBeforeLast('/') + "/"
        fun proxy(link: String): String {
            val full = UriUtil.resolve(playlistUrl, link)
            return when {
                isHttp(full) -> proxied(base, full)
                // Nothing else of this device, and nothing at all for a playlist from the internet
                !isHttp(playlistUrl) && full.startsWith(folder) && ".." !in Uri.decode(full).split('/') -> local(full)
                else -> link
            }
        }
        return text.lineSequence().joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                line.startsWith("#") -> HLS_URI.replace(line) { "URI=\"${proxy(it.groupValues[1])}\"" }
                else -> proxy(line.trim())
            }
        }
    }

    private val DASH_LINK = Regex("(<BaseURL[^>]*>\\s*|(?:media|initialization|sourceURL|index)=\")(https?://[^\"<\\s]+)")

    /** Only full links: the rest count from the address of the manifest, which is behind the proxy already. */
    fun rewriteDash(text: String, base: String): String =
        DASH_LINK.replace(text) {
            // $Number$ and the like must stay readable, and & is written as &amp; on both sides
            it.groupValues[1] + proxied(base, it.groupValues[2])
        }

    private val JSON_LINK = Regex("\"(https?:\\\\?/\\\\?/[^\"]+)\"")

    /** Lists of qualities and voiceovers, which the player asks by the links of the playlist. */
    fun rewriteJson(text: String, base: String): String =
        JSON_LINK.replace(text) { "\"${proxied(base, it.groupValues[1].replace("\\/", "/"))}\"" }

    // ==================== THE MESSAGE ====================

    /**
     * @param link what to send instead of a link of an item, null - the other device cannot open it
     * @return null if the current video cannot be sent
     */
    fun encode(playlist: CastPlaylist, withHeaders: Boolean = true, link: (item: MediaItem, url: String) -> String?): JSONObject? {
        val items = JSONArray()
        var index = -1
        playlist.items.forEachIndexed { i, item ->
            val json = encodeItem(item, withHeaders) { link(item, it) } ?: return@forEachIndexed
            if (i == playlist.index) index = items.length()
            items.put(json)
        }
        if (index < 0) return null
        return JSONObject().put("items", items).put("index", index)
            .putOpt("startUri", playlist.startUri).put("startPositionMs", playlist.startPositionMs)
    }

    private fun encodeItem(item: MediaItem, withHeaders: Boolean, link: (String) -> String?): JSONObject? {
        fun qualities(list: List<UrlQuality>) = JSONArray().apply {
            list.forEach { q -> link(q.url)?.let { put(JSONObject().put("name", q.name).put("url", it)) } }
        }
        fun links(list: List<String>) = JSONArray(list.mapNotNull(link))
        return JSONObject()
            .put("uri", link(item.uri.toString()) ?: return null)
            .putOpt("title", item.title)
            .putOpt("filename", item.filename)
            .putOpt("poster", item.posterUri?.let { link(it.toString()) })
            .putOpt("group", item.group)
            .putOpt("headers", if (withHeaders) JSONObject(item.headers) else null)
            .put("subtitles", JSONArray().apply {
                item.subtitles.forEach { sub ->
                    link(sub.uri.toString())?.let {
                        put(JSONObject().put("uri", it).putOpt("name", sub.name).putOpt("filename", sub.filename).putOpt("mime", sub.mimeType))
                    }
                }
            })
            .put("positionMs", item.startPositionMs)
            .put("stereo", item.stereoType.name)
            .put("qualities", qualities(item.urlQualities))
            .putOpt("qualitySource", item.qualitySourceUrl?.let(link))
            .putOpt("voiceoverSource", item.voiceoverSourceUrl?.let(link))
            .put("voiceovers", JSONArray().apply {
                item.voiceovers.forEach { v ->
                    link(v.url)?.let {
                        put(
                            JSONObject().put("id", v.id).put("name", v.name).put("url", it)
                                .put("selected", v.selected).put("qualities", qualities(v.qualities))
                        )
                    }
                }
            })
            // The link differs on the other device (and each time), and the saved position is found by it
            .put("key", item.resumeKey ?: item.uri.toString())
            .put("knownPositionMs", item.knownPositionMs)
            .putOpt("overlay", item.endingOverlay?.let { o ->
                val music = link(o.musicUrl)
                val segments = link(o.segmentsUrl)
                if (music == null || segments == null) null else JSONObject().put("music", music).put("segments", segments)
            })
            .put("segments", JSONArray().apply {
                item.skipSegments.forEach { put(JSONObject().put("type", it.type).put("startMs", it.startMs).put("endMs", it.endMs)) }
            })
            .put("segmentUrls", links(item.skipSegmentsUrls))
            .put("aniskip", links(item.skipAniskipUrls))
            .put("audioNames", JSONArray(item.audioNames))
            .putOpt("audioPick", item.audioPick)
            .putOpt("tmdb", item.tmdb?.let {
                JSONObject().put("id", it.id).putOpt("season", it.season).putOpt("episode", it.episode)
            })
    }

    /** The message comes from the network: links to files and apps of this device are not accepted. */
    fun decode(json: JSONObject): CastPlaylist? {
        val array = json.optJSONArray("items") ?: return null
        val wanted = json.optInt("index")
        var index = wanted
        val items = mutableListOf<MediaItem>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i)?.let(::decodeItem)
            if (item != null) items += item
            else if (i == wanted) return null
            else if (i < wanted) index--
        }
        if (index !in items.indices) return null
        return CastPlaylist(items, index, json.text("startUri"), json.optLong("startPositionMs"))
    }

    private fun isAllowed(url: String) = isHttp(url) || TorrentLogic.isMagnet(url)

    private fun JSONObject.text(name: String): String? = if (isNull(name)) null else optString(name).ifEmpty { null }
    private fun JSONObject.link(name: String): String? = text(name)?.takeIf(::isAllowed)
    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }

    private fun qualities(array: JSONArray?) = array.objects().mapNotNull { q -> q.link("url")?.let { UrlQuality(q.optString("name"), it) } }

    private fun decodeItem(json: JSONObject): MediaItem? {
        val uri = json.link("uri") ?: return null
        val headers = json.optJSONObject("headers")
        return MediaItem(
            uri = uri.toUri(),
            title = json.text("title"),
            filename = json.text("filename"),
            posterUri = json.link("poster")?.toUri(),
            group = json.text("group"),
            headers = headers?.keys()?.asSequence()?.associateWith { headers.optString(it) }.orEmpty(),
            subtitles = json.optJSONArray("subtitles").objects().mapNotNull { sub ->
                sub.link("uri")?.let { SubtitleItem(it.toUri(), sub.text("name"), sub.text("filename"), sub.text("mime")) }
            },
            startPositionMs = json.optLong("positionMs"),
            stereoType = StereoInputType.entries.firstOrNull { it.name == json.optString("stereo") } ?: StereoInputType.NONE,
            urlQualities = qualities(json.optJSONArray("qualities")),
            qualitySourceUrl = json.link("qualitySource"),
            voiceoverSourceUrl = json.link("voiceoverSource"),
            voiceovers = json.optJSONArray("voiceovers").objects().mapNotNull { v ->
                v.link("url")?.let {
                    Voiceover(v.optString("id"), v.optString("name"), it, v.optBoolean("selected"), qualities(v.optJSONArray("qualities")))
                }
            },
            resumeKey = json.text("key"),
            knownPositionMs = json.optLong("knownPositionMs"),
            endingOverlay = json.optJSONObject("overlay")?.let { o ->
                val music = o.link("music")
                val segments = o.link("segments")
                if (music == null || segments == null) null else EndingOverlay(music, segments)
            },
            skipSegments = json.optJSONArray("segments").objects().map { SkipSegment(it.optString("type"), it.optLong("startMs"), it.optLong("endMs")) },
            skipSegmentsUrls = json.optJSONArray("segmentUrls").strings().filter(::isHttp),
            skipAniskipUrls = json.optJSONArray("aniskip").strings().filter(::isHttp),
            audioNames = json.optJSONArray("audioNames").strings(),
            audioPick = if (json.has("audioPick")) json.optInt("audioPick") else null,
            tmdb = json.optJSONObject("tmdb")?.let { t ->
                TmdbRef(t.optInt("id"), if (t.has("season")) t.optInt("season") else null, if (t.has("episode")) t.optInt("episode") else null)
            }
        )
    }

    /** `bytes=100-` or `bytes=100-199` -> start and end (null - to the end of the file). */
    fun parseRange(header: String?): Pair<Long, Long?>? {
        val match = Regex("bytes=(\\d+)-(\\d*)").matchEntire(header?.trim() ?: return null) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].ifEmpty { null }?.let { it.toLongOrNull() ?: return null }
        return if (end != null && end < start) null else start to end
    }
}
