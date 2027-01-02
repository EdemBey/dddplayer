package top.rootu.dddplayer.player

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import top.rootu.dddplayer.logic.ContainerMarks
import top.rootu.dddplayer.logic.DownloadLogic
import top.rootu.dddplayer.logic.FileBrowserLogic
import top.rootu.dddplayer.model.SubtitleItem
import top.rootu.dddplayer.utils.MediaFormatHelper
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.math.BigInteger
import java.util.UUID
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What to download: the playing video with the chosen quality and audio. [master] - an HLS stream, null - a plain file. */
@UnstableApi
class DownloadRequest(
    val title: String,
    val uri: Uri,
    val filename: String?,
    val headers: Map<String, String>,
    val subtitles: List<SubtitleItem>,
    val durationMs: Long,
    val master: HlsMultivariantPlaylist?,
    val videoFormatId: String?,
    val audioFormatId: String?
)

/** Nothing will change on a retry by itself. */
class DownloadException(val reason: Reason) : IOException(reason.name) {
    enum class Reason { NO_SPACE, PROTECTED, LIVE }
}

/**
 * Downloads a video the way the player loads it: one request at a time, in the order of playback, with the same headers.
 * [run] may be called again after an error and goes on from the same place.
 */
@UnstableApi
class VideoDownloader(
    private val request: DownloadRequest,
    private val sources: DataSource.Factory,
    private val dir: File,
    private val onProgress: (fraction: Float, bytes: Long) -> Unit,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) }
) {
    private val pace = DownloadLogic.Pace { SystemClock.elapsedRealtime() }
    // Only this download writes and deletes these files, whatever else has the same title
    private val token = UUID.randomUUID().toString()
    @Volatile private var cancelled = false
    private var bytes = 0L
    // Kept between runs: "continue" must notice that the link gives another file now
    private var total = C.LENGTH_UNSET.toLong()
    private val saved = linkedSetOf<File>()
    private var hlsFolder: File? = null

    /** Everything the finished download has left on the disk. */
    val files: List<File> get() = saved.toList()

    private class Track(var playlist: HlsMediaPlaylist, val file: File, val extension: String) {
        val pieces = mutableListOf<DownloadLogic.Piece>()
        var next = 0
        var size = 0L
        var init: HlsMediaPlaylist.Segment? = null
        var initPiece: DownloadLogic.Init? = null
        var inits = 0
        // Where the place for the index is, -1: there is none
        var indexAt = -1L
    }

    private var tracks: List<Track> = emptyList()
    private var variant: HlsMultivariantPlaylist.Variant? = null
    private var audio: HlsMultivariantPlaylist.Rendition? = null
    private val keys = HashMap<Uri, ByteArray>()

    fun cancel() {
        cancelled = true
    }

    /** Drops everything of a cancelled download, also what it had time to save. */
    fun discard() {
        (listOf(part("video"), part("audio")) + saved).forEach { it.delete() }
        hlsFolder?.delete()
    }

    /** Blocks until the video is saved. @return what to open in the player */
    fun run(): File {
        pace.restart()
        val saved = if (request.master != null) downloadHls(request.master) else downloadFile()
        saveSubtitles(saved)
        return saved
    }

    private fun part(track: String) = File(dir, ".$token.$track$PART")

    /** Asked when the video is complete: another download may have taken the name meanwhile. */
    private fun freeName(): String {
        val wanted = DownloadLogic.fileName(request.title)
        val taken = dir.list().orEmpty()
        return generateSequence(1) { it + 1 }.map { if (it == 1) wanted else "$wanted ($it)" }
            // The shared storage of Android does not tell DUNE from Dune
            .first { name -> taken.none { it.equals(name, ignoreCase = true) || it.startsWith("$name.", ignoreCase = true) } }
    }

    // ==================== A PLAIN FILE ====================

    private fun downloadFile(): File {
        val part = part("video")
        retrying {
            val source = sources.createDataSource()
            try {
                var position = part.length()
                val length = source.open(DataSpec.Builder().setUri(request.uri).setPosition(position).build())
                if (length != C.LENGTH_UNSET.toLong()) {
                    if (total != C.LENGTH_UNSET.toLong() && total != position + length) {
                        // Another file by the same link
                        part.delete()
                        total = C.LENGTH_UNSET.toLong()
                        throw IOException("The file has changed")
                    }
                    total = position + length
                    requireSpace(length)
                }
                val buffer = ByteArray(BUFFER)
                FileOutputStream(part, true).use { out ->
                    while (true) {
                        checkCancelled()
                        val read = source.read(buffer, 0, buffer.size)
                        if (read == C.RESULT_END_OF_INPUT) break
                        if (position == 0L) refuseWebPage(buffer)
                        if (total == C.LENGTH_UNSET.toLong()) requireSpace(0)
                        out.write(buffer, 0, read)
                        position += read
                        bytes = position
                        val share = if (total > 0) read.toDouble() / total else 0.0
                        // No size or no duration: as a video of 10 Mbit/s
                        val mediaMs = if (share > 0 && request.durationMs > 0) share * request.durationMs else read / 1250.0
                        onProgress(if (total > 0) position.toFloat() / total else 0f, position)
                        pace.advance(mediaMs).let { if (it > 0) sleep(it) }
                    }
                }
                if (total > 0 && position < total) throw IOException("Broken off at $position of $total")
            } finally {
                runCatching { source.close() }
            }
        }
        val known = listOfNotNull(request.filename, request.uri.lastPathSegment)
            .firstOrNull { FileBrowserLogic.isVideo(it) || FileBrowserLogic.isAudio(it) }?.substringAfterLast('.')?.lowercase()
        val head = ByteArray(12)
        part.inputStream().use { it.read(head) }
        val file = File(dir, "${freeName()}.${DownloadLogic.extensionOf(head)?.takeIf { it != "mp4" || known !in MP4_KIN } ?: known ?: "mp4"}")
        move(part, file)
        return file
    }

    // ==================== HLS ====================

    private fun downloadHls(master: HlsMultivariantPlaylist): File {
        // Again after an error: the links may have expired
        retrying { if (tracks.isEmpty()) openTracks(master) else refreshTracks() }
        val totalUs = tracks.sumOf { it.playlist.durationUs }.coerceAtLeast(1)
        while (true) {
            // Video and audio side by side, as in a player
            val track = tracks.filter { it.next < it.playlist.segments.size }
                .minByOrNull { it.playlist.segments[it.next].relativeStartTimeUs } ?: break
            var attempt = 0
            retrying {
                if (attempt++ >= REFRESH_AFTER) runCatching { refreshTracks() }
                loadSegment(track)
            }
            val segment = track.playlist.segments[track.next++]
            val doneUs = tracks.sumOf { t -> t.playlist.segments.getOrNull(t.next)?.relativeStartTimeUs ?: t.playlist.durationUs }
            onProgress(doneUs.toFloat() / totalUs, bytes)
            // One timeline for both tracks: only the first one moves the "viewer"
            if (track === tracks[0]) pace.advance(segment.durationUs / 1000.0).let { if (it > 0) sleep(it) }
        }
        return saveHls()
    }

    private fun openTracks(master: HlsMultivariantPlaylist) {
        val variant = DownloadLogic.pickVariant(master, request.videoFormatId) ?: throw IOException("No video in the playlist")
        val audio = DownloadLogic.pickAudio(master, variant, request.audioFormatId)
        val playlists = listOfNotNull(variant.url, audio?.url).map { loadPlaylist(master, it) }
        this.variant = variant
        this.audio = audio
        tracks = playlists.mapIndexed { i, playlist ->
            val first = playlist.segments.first()
            val path = first.url.substringBefore('?').substringAfterLast('.', "").lowercase()
            val extension = if (first.initializationSegment != null) "mp4" else path.takeIf { it in PACKED_AUDIO } ?: "ts"
            Track(playlist, part(if (i == 0) "video" else "audio"), extension).also { it.file.delete() }
        }
    }

    private fun refreshTracks() {
        val master = parse(HlsPlaylistParser(), request.uri) as? HlsMultivariantPlaylist
        // A single quality has no list of qualities, its own address is the same
        val urls = if (master == null) listOf(request.uri) else {
            val fresh = DownloadLogic.pickVariant(master, variant?.format?.id)
            listOfNotNull(fresh?.url, fresh?.let { DownloadLogic.pickAudio(master, it, audio?.let { a -> ":${a.name}" }) }?.url)
        }
        if (urls.size != tracks.size) return
        val playlists = urls.map { loadPlaylist(master ?: request.master!!, it) }
        if (playlists.zip(tracks).all { (new, track) -> new.segments.size == track.playlist.segments.size }) {
            playlists.zip(tracks).forEach { (new, track) -> track.playlist = new }
        }
    }

    private fun loadPlaylist(master: HlsMultivariantPlaylist, url: Uri): HlsMediaPlaylist {
        val playlist = parse(HlsPlaylistParser(master, null), url) as? HlsMediaPlaylist
            ?: throw IOException("Not a media playlist")
        if (!playlist.hasEndTag) throw DownloadException(DownloadException.Reason.LIVE)
        if (playlist.protectionSchemes != null || playlist.segments.any { it.drmInitData != null }) {
            throw DownloadException(DownloadException.Reason.PROTECTED)
        }
        if (playlist.segments.isEmpty()) throw IOException("Empty playlist")
        return playlist
    }

    private fun loadSegment(track: Track) {
        val segment = track.playlist.segments[track.next]
        if (segment.hasGapTag) return
        // Without the failed attempts: a segment that always breaks off is not progress
        bytes = tracks.sumOf { it.size }
        requireSpace(0)
        // The tail of a segment that was broken off
        RandomAccessFile(track.file, "rw").use { it.setLength(track.size) }
        FileOutputStream(track.file, true).use { out ->
            val init = segment.initializationSegment
            val last = track.init
            if (init != null && (last == null || init.url != last.url || init.byteRangeOffset != last.byteRangeOffset)) {
                val length = copySegment(track, init, out)
                track.initPiece = DownloadLogic.Init(track.size, length)
                track.init = init
                track.inits++
                track.size += length
                if (track.inits == 1 && tracks.size == 1) DownloadLogic.emptyIndex(track.playlist.segments.size)?.let {
                    out.write(it)
                    track.indexAt = length
                    track.size += it.size
                }
            }
            val length = copySegment(track, segment, out)
            track.pieces += DownloadLogic.Piece(
                segment.durationUs, track.size, length, segment.relativeDiscontinuitySequence, track.initPiece
            )
            track.size += length
        }
    }

    private fun copySegment(track: Track, segment: HlsMediaPlaylist.SegmentBase, out: FileOutputStream): Long {
        val spec = DataSpec.Builder().setUri(UriUtil.resolveToUri(track.playlist.baseUri, segment.url))
            .setPosition(segment.byteRangeOffset).setLength(segment.byteRangeLength).build()
        // The key first, as the player does
        val cipher = segment.fullSegmentEncryptionKeyUri?.let { uri ->
            val key = keys.getOrPut(UriUtil.resolveToUri(track.playlist.baseUri, uri)) {
                open(UriUtil.resolveToUri(track.playlist.baseUri, uri)).use { it.readBytes() }
            }
            Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivOf(segment.encryptionIV)))
            }
        }
        var length = 0L
        open(spec, sources.createDataSource()).use { raw ->
            val input = if (cipher != null) CipherInputStream(raw, cipher) else raw
            val buffer = ByteArray(BUFFER)
            while (true) {
                checkCancelled()
                val read = input.read(buffer)
                if (read < 0) break
                if (length == 0L) refuseWebPage(buffer)
                out.write(buffer, 0, read)
                length += read
                bytes += read
            }
        }
        if (length == 0L) throw IOException("Empty segment")
        return length
    }

    private fun ivOf(hex: String?): ByteArray {
        val value = BigInteger(hex.orEmpty().removePrefix("0x").removePrefix("0X").ifEmpty { "0" }, 16).toByteArray()
        return ByteArray(16).also { iv ->
            val count = minOf(value.size, 16)
            System.arraycopy(value, value.size - count, iv, 16 - count, count)
        }
    }

    /** One clean track becomes an ordinary file. Separate audio or glued pieces need a playlist: a folder with its files hidden. */
    private fun saveHls(): File {
        val video = tracks[0]
        val isPlain = tracks.size == 1 && video.inits <= 1 && video.pieces.distinctBy { it.discontinuity }.size == 1
        if (isPlain) {
            try {
                writeIndex(video)
            } catch (e: IOException) {
                // Plays without it, only the seeks are slower
                android.util.Log.w("VideoDownloader", "No index: ${e.message}")
            }
            return File(dir, "${freeName()}.${video.extension}").also { move(video.file, it) }
        }

        // The same one if it is run again after an error here
        val folder = hlsFolder ?: File(dir, freeName()).also { hlsFolder = it }
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("No folder $folder")
        fun save(track: Track, title: String): String {
            val media = ".$title.${track.extension}"
            File(folder, media).let { if (it !in saved) move(track.file, it) }
            return DownloadLogic.mediaPlaylist(media, track.pieces)
        }
        val main = File(folder, "${folder.name}.m3u8")
        if (tracks.size == 1) {
            write(main, save(video, "video"))
        } else {
            write(File(folder, ".video.m3u8"), save(video, "video"))
            write(File(folder, ".audio.m3u8"), save(tracks[1], "audio"))
            val format = variant!!.format
            write(
                main, DownloadLogic.masterPlaylist(
                    ".video.m3u8", ".audio.m3u8", format.bitrate, format.width, format.height, format.codecs,
                    audio!!.name, audio!!.format.language
                )
            )
        }
        return main
    }

    /** By the times in the pieces themselves: those of the playlist are rounded. */
    private fun writeIndex(track: Track) {
        // Fewer if the playlist had gaps
        if (track.indexAt < 0 || track.pieces.size != track.playlist.segments.size) return
        RandomAccessFile(track.file, "rw").use { file ->
            val marks = ContainerMarks.FragmentedMp4()
            fun block(at: Long, size: Int) = ByteArray(minOf(size.toLong(), file.length() - at).toInt()).also {
                file.seek(at)
                file.readFully(it)
            }
            block(0, BUFFER).let { marks.readHead(it, it.size) }
            val starts = track.pieces.map { piece ->
                val head = block(piece.offset, 4096)
                val at = marks.find(head, 0, head.size)
                if (at < 0) return
                marks.timeAt(head, at, head.size)
            }
            val index = DownloadLogic.index(track.pieces, starts) ?: return
            file.seek(track.indexAt)
            file.write(index)
        }
    }

    // ==================== COMMON ====================

    private fun saveSubtitles(video: File) {
        val base = video.name.substringBeforeLast('.')
        request.subtitles.forEachIndexed { i, sub ->
            try {
                val named = listOfNotNull(sub.filename, sub.uri.lastPathSegment).firstOrNull {
                    MediaFormatHelper.getFileExtension(it) in SUBTITLES
                }
                val extension = named?.let { MediaFormatHelper.getFileExtension(it) } ?: "srt"
                val tag = DownloadLogic.fileName(sub.name ?: "${i + 1}").take(40)
                val file = File(video.parentFile, "$base.$tag.$extension").takeIf { !it.exists() }
                    ?: File(video.parentFile, "$base.$tag ${i + 1}.$extension")
                try {
                    open(sub.uri).use { input -> file.outputStream().use { input.copyTo(it) } }
                } catch (e: IOException) {
                    file.delete()
                    throw e
                }
                saved += file
            } catch (e: IOException) {
                // The video is worth more than its subtitles
                android.util.Log.w("VideoDownloader", "Subtitles not saved: ${e.message}")
            }
        }
    }

    private fun open(spec: DataSpec, source: DataSource): InputStream = DataSourceInputStream(source, spec).also {
        try {
            it.open()
        } catch (e: IOException) {
            runCatching { it.close() }
            throw e
        }
    }

    private fun open(uri: Uri): InputStream = open(DataSpec(uri), sources.createDataSource())

    private fun parse(parser: HlsPlaylistParser, url: Uri): HlsPlaylist {
        val source = sources.createDataSource()
        // Relative links count from the address after redirects
        return open(DataSpec(url), source).use { parser.parse(source.uri ?: url, it) }
    }

    /** "You are blocked" instead of the video. Not by Content-Type: some CDNs call their segments web pages on purpose. */
    private fun refuseWebPage(head: ByteArray) {
        if (head[0] == '<'.code.toByte()) throw IOException("A web page instead of the video")
    }

    private fun retrying(block: () -> Unit) {
        var failures = 0
        var loaded = bytes
        while (true) {
            checkCancelled()
            try {
                return block()
            } catch (e: DownloadException) {
                throw e
            } catch (e: IOException) {
                checkCancelled()
                if (bytes > loaded) failures = 0
                loaded = maxOf(loaded, bytes)
                if (++failures > MAX_FAILURES) throw e
                // No network is not the service's doing
                val isOffline = generateSequence<Throwable>(e) { it.cause }
                    .any { it is UnknownHostException || it is ConnectException || it is NoRouteToHostException }
                if (!isOffline) pace.slowDown()
                sleep((1000L shl failures).coerceAtMost(MAX_WAIT_MS))
                pace.restart()
            }
        }
    }

    private fun checkCancelled() {
        if (cancelled) throw CancellationException()
    }

    private fun requireSpace(needed: Long) {
        if (dir.usableSpace < needed + SPACE_RESERVE) throw DownloadException(DownloadException.Reason.NO_SPACE)
    }

    private fun move(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("Cannot save $to")
        saved += to
    }

    private fun write(file: File, text: String) {
        file.writeText(text)
        saved += file
    }

    companion object {
        const val PART = ".dddpart"
        private const val BUFFER = 64 * 1024
        private const val MAX_FAILURES = 6
        private const val REFRESH_AFTER = 2
        private const val MAX_WAIT_MS = 30_000L
        private const val SPACE_RESERVE = 50L * 1024 * 1024
        private val PACKED_AUDIO = setOf("aac", "mp3", "ac3", "ec3")
        private val MP4_KIN = setOf("m4v", "mov", "m4a", "3gp")
        private val SUBTITLES = setOf("srt", "vtt", "ass", "ssa", "ttml", "dfxp")
    }
}
