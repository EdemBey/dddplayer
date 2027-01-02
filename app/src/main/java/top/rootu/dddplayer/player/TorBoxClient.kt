package top.rootu.dddplayer.player

import android.os.SystemClock
import androidx.media3.datasource.HttpDataSource
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import top.rootu.dddplayer.utils.LegacyTls.withLegacyTrust
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import top.rootu.dddplayer.logic.TorBoxApiException
import top.rootu.dddplayer.logic.TorBoxCreateResult
import top.rootu.dddplayer.logic.TorBoxLogic
import top.rootu.dddplayer.logic.TorBoxTorrent
import top.rootu.dddplayer.logic.TorBoxUserInfo
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * HTTP client for TorBox API v1 (`https://api.torbox.app/v1/api`).
 *
 * Uses standard TLS verification so the API key is never sent over unverified connections,
 * and caches resolved direct CDN links in memory (TTL 2 hours; TorBox links remain valid for 3 hours).
 */
object TorBoxClient {

    private const val DOWNLOAD_URL_TTL_MS = 2L * 60 * 60 * 1000 // 2 hours
    private val TORRENT_MEDIA_TYPE = "application/x-bittorrent".toMediaType()

    private data class CachedUrl(val url: String, val expiresAtMs: Long)

    private val downloadUrlCache = ConcurrentHashMap<Pair<Int, Int>, CachedUrl>()

    /** CDN nodes that failed during playback; shared with PlayerViewModel, read on the loader thread. */
    val failedCdnHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .withLegacyTrust()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Verifies the API key via `GET /v1/api/user/me` and returns account info. */
    @Throws(IOException::class)
    fun validateApiKey(apiKey: String): TorBoxUserInfo {
        val key = requireKey(apiKey)
        val request = Request.Builder()
            .url("${TorBoxLogic.API_BASE}/user/me")
            .header("Authorization", "Bearer $key")
            .build()
        return TorBoxLogic.parseUserMe(execute(request))
    }

    /** Returns all torrents in the user's TorBox account. */
    @Throws(IOException::class)
    fun listTorrents(apiKey: String, bypassCache: Boolean = true): List<TorBoxTorrent> {
        val key = requireKey(apiKey)
        val url = "${TorBoxLogic.API_BASE}/torrents/mylist".toHttpUrl().newBuilder()
            .apply { if (bypassCache) addQueryParameter("bypass_cache", "true") }
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .build()
        return TorBoxLogic.parseMyList(execute(request))
    }

    /** Fetches a single torrent by [torrentId], or null if it no longer exists. */
    @Throws(IOException::class)
    fun getTorrent(apiKey: String, torrentId: Int, bypassCache: Boolean = true): TorBoxTorrent? {
        val key = requireKey(apiKey)
        val url = "${TorBoxLogic.API_BASE}/torrents/mylist".toHttpUrl().newBuilder()
            .addQueryParameter("id", torrentId.toString())
            .apply { if (bypassCache) addQueryParameter("bypass_cache", "true") }
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .build()
        return TorBoxLogic.parseMyList(execute(request)).firstOrNull { it.id == torrentId }
    }

    /** Adds a magnet link to the user's TorBox account. */
    @Throws(IOException::class)
    fun createTorrentFromMagnet(apiKey: String, magnetUri: String): TorBoxCreateResult {
        val key = requireKey(apiKey)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("magnet", magnetUri)
            .addFormDataPart("allow_zip", "false")
            .build()
        val request = Request.Builder()
            .url("${TorBoxLogic.API_BASE}/torrents/createtorrent")
            .header("Authorization", "Bearer $key")
            .post(body)
            .build()
        return TorBoxLogic.parseCreateTorrent(execute(request))
    }

    /** Uploads a `.torrent` file to the user's TorBox account. */
    @Throws(IOException::class)
    fun createTorrentFromBytes(
        apiKey: String,
        torrentBytes: ByteArray,
        fileName: String = "torrent.torrent"
    ): TorBoxCreateResult {
        val key = requireKey(apiKey)
        val safeName = fileName.ifBlank { "torrent.torrent" }
            .let { if (it.endsWith(".torrent", ignoreCase = true)) it else "$it.torrent" }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", safeName, torrentBytes.toRequestBody(TORRENT_MEDIA_TYPE))
            .addFormDataPart("allow_zip", "false")
            .build()
        val request = Request.Builder()
            .url("${TorBoxLogic.API_BASE}/torrents/createtorrent")
            .header("Authorization", "Bearer $key")
            .post(body)
            .build()
        return TorBoxLogic.parseCreateTorrent(execute(request))
    }

    /**
     * Requests a direct CDN streaming URL for a file via `GET /v1/api/torrents/requestdl`.
     * TorBox requires the API key as the `token` query parameter for this endpoint.
     */
    @Throws(IOException::class)
    fun requestDownloadUrl(
        apiKey: String,
        torrentId: Int,
        fileId: Int,
        forceRefresh: Boolean = false
    ): String {
        val key = requireKey(apiKey)
        val cacheKey = torrentId to fileId
        val now = SystemClock.elapsedRealtime()
        if (!forceRefresh) {
            downloadUrlCache[cacheKey]?.takeIf { now < it.expiresAtMs }?.let { return avoidFailedCdnHost(it.url) }
        }
        val url = "${TorBoxLogic.API_BASE}/torrents/requestdl".toHttpUrl().newBuilder()
            .addQueryParameter("token", key)
            .addQueryParameter("torrent_id", torrentId.toString())
            .addQueryParameter("file_id", fileId.toString())
            .build()
        val request = Request.Builder().url(url).build()
        val directUrl = avoidFailedCdnHost(TorBoxLogic.parseRequestDl(execute(request)))
        downloadUrlCache[cacheKey] = CachedUrl(directUrl, SystemClock.elapsedRealtime() + DOWNLOAD_URL_TTL_MS)
        return directUrl
    }

    /** Saves a small file to [target]. Hundreds of them may be asked for at once, TorBox allows 300 requests a minute. */
    @Throws(IOException::class)
    fun download(apiKey: String, torrentId: Int, fileId: Int, target: File) {
        for (pause in longArrayOf(2_000, 10_000, 30_000, 0)) {
            try {
                client.newCall(Request.Builder().url(requestDownloadUrl(apiKey, torrentId, fileId)).build()).execute().use { response ->
                    if (!response.isSuccessful) throw TorBoxApiException("HTTP ${response.code}")
                    target.outputStream().use { response.body.byteStream().copyTo(it) }
                }
                return
            } catch (e: IOException) {
                linkFailed(torrentId, fileId, e)
                if (pause == 0L || Thread.currentThread().isInterrupted) throw e
                try {
                    Thread.sleep(pause)
                } catch (_: InterruptedException) {
                    throw InterruptedIOException()
                }
            }
        }
    }

    /** Returns a non-expired cached CDN URL without making a network call (used by ChapterLoader). */
    fun getCachedDownloadUrl(torrentId: Int, fileId: Int): String? {
        val entry = downloadUrlCache[torrentId to fileId] ?: return null
        return if (SystemClock.elapsedRealtime() < entry.expiresAtMs) entry.url else null
    }

    // requestdl keeps handing out the same node for a file, even one the network can't reach
    private fun avoidFailedCdnHost(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        val host = TorBoxLogic.replacementCdnHost(parsed.host, failedCdnHosts) ?: return url
        return parsed.newBuilder().host(host).build().toString()
    }

    /** The next request gets a new link, and from another node if this one did not answer. */
    fun linkFailed(torrentId: Int, fileId: Int, error: IOException) {
        val causes = generateSequence<Throwable>(error) { it.cause }.take(10).toList()
        // Stopped by the player itself
        if (causes.any { it is InterruptedIOException && it !is SocketTimeoutException }) return
        if (causes.none { it is TorBoxApiException || it is HttpDataSource.InvalidResponseCodeException }) {
            val host = getCachedDownloadUrl(torrentId, fileId)?.toHttpUrlOrNull()?.host
            if (host != null && TorBoxLogic.isCdnHost(host)) failedCdnHosts.add(host)
        }
        invalidateDownloadUrl(torrentId, fileId)
    }

    fun invalidateDownloadUrl(torrentId: Int, fileId: Int) {
        downloadUrlCache.remove(torrentId to fileId)
    }

    fun clearCache() {
        downloadUrlCache.clear()
    }

    private fun requireKey(apiKey: String): String {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) throw TorBoxApiException("API key is empty", "NO_API_KEY")
        return trimmed
    }

    @Throws(IOException::class)
    private fun execute(request: Request): String {
        client.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) {
                throw TorBoxLogic.parseErrorDetail(body, "HTTP ${response.code}")
            }
            return body
        }
    }
}
