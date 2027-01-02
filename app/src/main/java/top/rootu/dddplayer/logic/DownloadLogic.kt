package top.rootu.dddplayer.logic

import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import java.nio.ByteBuffer
import java.util.Locale

/** Pure parts of the video download: names, pace, the choice of an HLS quality and the local HLS playlist. */
object DownloadLogic {

    private val FORBIDDEN = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")
    private const val MAX_NAME_BYTES = 150

    /** A file name without an extension that every file system takes (ext4 counts bytes: Cyrillic is 2 per letter). */
    fun fileName(title: String): String {
        var name = title.replace(FORBIDDEN, " ").replace(Regex("\\s+"), " ").trim(' ', '.')
        if (FileBrowserLogic.isVideo(name) || FileBrowserLogic.isPlaylist(name)) name = name.substringBeforeLast('.')
        while (name.toByteArray().size > MAX_NAME_BYTES) name = name.dropLast(1)
        // Cut in the middle of an emoji
        if (name.isNotEmpty() && name.last().isHighSurrogate()) name = name.dropLast(1)
        return name.trim(' ', '.').ifEmpty { "video" }
    }

    /** "17.3% · 735.5 MB"; only the size for a stream of an unknown length. */
    fun progress(percent: Float, bytes: Long, units: List<String>): String {
        val size = FileBrowserLogic.formatSize(bytes, units)
        return if (percent > 0) String.format(Locale.US, "%.1f%% · %s", percent, size) else size
    }

    /** The container by its first bytes: links of online services rarely have a true extension. */
    fun extensionOf(head: ByteArray): String? = when {
        head.size < 12 -> null
        head.startsWith(0x1A, 0x45, 0xDF, 0xA3) -> "mkv"
        String(head, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "moov", "moof", "styp") -> "mp4"
        head[0] == 0x47.toByte() -> "ts"
        head[4] == 0x47.toByte() -> "m2ts"
        String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" -> if (String(head, 8, 4, Charsets.ISO_8859_1) == "WAVE") "wav" else "avi"
        String(head, 0, 3, Charsets.ISO_8859_1) == "FLV" -> "flv"
        else -> null
    }

    private fun ByteArray.startsWith(vararg bytes: Int) = bytes.indices.all { this[it] == bytes[it].toByte() }

    /** The quality the user picked ([formatId] of the playing track) or the best one. */
    fun pickVariant(master: HlsMultivariantPlaylist, formatId: String?): HlsMultivariantPlaylist.Variant? =
        // Merged with external subtitles, the player puts "0:" before the id
        master.variants.firstOrNull { formatId != null && it.format.id == formatId.substringAfterLast(':') }
            ?: master.variants.maxWithOrNull(compareBy({ it.format.height }, { it.format.bitrate }))

    /** The separate audio of [variant]: the one that is playing, else the default one. Null: the sound is in the video. */
    fun pickAudio(
        master: HlsMultivariantPlaylist, variant: HlsMultivariantPlaylist.Variant, formatId: String?
    ): HlsMultivariantPlaylist.Rendition? {
        val group = master.audios.filter { it.groupId == variant.audioGroupId && it.url != null }
        return group.firstOrNull { formatId != null && formatId.endsWith(":${it.name}") }
            ?: group.firstOrNull { it.format.selectionFlags and androidx.media3.common.C.SELECTION_FLAG_DEFAULT != 0 }
            ?: group.firstOrNull()
    }

    /** A piece of a downloaded track inside its single file. */
    class Piece(val durationUs: Long, val offset: Long, val length: Long, val discontinuity: Int, val init: Init?)
    data class Init(val offset: Long, val length: Long)

    /** The size of the index of an fMP4 with so many pieces. Null: more than the format can count. */
    fun indexSize(pieces: Int): Int? = if (pieces in 1..0xFFFF) 40 + 12 * pieces else null

    /** Keeps the place of the index until all the pieces are known. */
    fun emptyIndex(pieces: Int): ByteArray? = indexSize(pieces)?.let { ByteBuffer.allocate(it).putInt(it).put("free".toByteArray()).array() }

    /**
     * The index (sidx) of an fMP4, which stands right before the first of the [pieces]: a player jumps at once and knows the duration.
     * [startsUs] are the times inside the pieces. Null if they do not go one after another.
     */
    fun index(pieces: List<Piece>, startsUs: List<Long>): ByteArray? {
        val size = indexSize(pieces.size) ?: return null
        val ends = startsUs.drop(1) + (startsUs.last() + pieces.last().durationUs)
        val lengths = pieces.mapIndexed { i, piece -> (pieces.getOrNull(i + 1)?.offset ?: (piece.offset + piece.length)) - piece.offset }
        val durations = ends.zip(startsUs) { end, start -> end - start }
        if (durations.any { it !in 1..0xFFFFFFFFL } || lengths.any { it !in 1..Int.MAX_VALUE }) return null
        val box = ByteBuffer.allocate(size).putInt(size).put("sidx".toByteArray())
            .putInt(1 shl 24) // version 1: 64-bit times
            .putInt(1).putInt(1_000_000).putLong(startsUs[0]).putLong(0).putShort(0).putShort(pieces.size.toShort())
        // Every piece begins with a keyframe
        for (i in pieces.indices) box.putInt(lengths[i].toInt()).putInt(durations[i].toInt()).putInt(0x90000000.toInt())
        return box.array()
    }

    /** An HLS playlist of one local file: the pieces keep their own timestamps and headers. */
    fun mediaPlaylist(fileName: String, pieces: List<Piece>): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n")
        append("#EXT-X-TARGETDURATION:${(pieces.maxOfOrNull { it.durationUs } ?: 0L).let { (it + 999_999) / 1_000_000 }}\n")
        append("#EXT-X-PLAYLIST-TYPE:VOD\n")
        var previous: Piece? = null
        for (piece in pieces) {
            if (previous != null && piece.discontinuity != previous.discontinuity) append("#EXT-X-DISCONTINUITY\n")
            if (piece.init != null && piece.init != previous?.init) {
                append("#EXT-X-MAP:URI=\"$fileName\",BYTERANGE=\"${piece.init.length}@${piece.init.offset}\"\n")
            }
            append(String.format(Locale.US, "#EXTINF:%.6f,\n", piece.durationUs / 1e6))
            append("#EXT-X-BYTERANGE:${piece.length}@${piece.offset}\n$fileName\n")
            previous = piece
        }
        append("#EXT-X-ENDLIST\n")
    }

    fun masterPlaylist(
        video: String, audio: String, bitrate: Int, width: Int, height: Int, codecs: String?, audioName: String, language: String?
    ): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n")
        append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"${audioName.replace('"', '\'')}\"")
        if (language != null) append(",LANGUAGE=\"$language\"")
        append(",DEFAULT=YES,AUTOSELECT=YES,URI=\"$audio\"\n")
        append("#EXT-X-STREAM-INF:BANDWIDTH=${bitrate.coerceAtLeast(1)}")
        if (width > 0 && height > 0) append(",RESOLUTION=${width}x$height")
        if (codecs != null) append(",CODECS=\"$codecs\"")
        append(",AUDIO=\"audio\"\n$video\n")
    }

    /**
     * The download goes as if the video was watched at [speed]. Services break off a stream that is pumped
     * with no regard to its playback, so after every break the "viewer" gets slower.
     */
    class Pace(private val now: () -> Long) {
        private var level = 0
        private var startedAt = now()
        private var watchedMs = 0.0
        val speed: Int get() = SPEEDS[level]

        /** [mediaMs] of the video are loaded. @return how long to wait before the next request */
        fun advance(mediaMs: Double): Long {
            watchedMs += mediaMs
            val wait = (watchedMs / speed).toLong() - (now() - startedAt)
            // Far behind on a slow network: no right to a burst later
            if (wait < -MAX_LAG_MS) restart()
            return wait.coerceAtLeast(0)
        }

        fun restart() {
            startedAt = now()
            watchedMs = 0.0
        }

        fun slowDown() {
            level = (level + 1).coerceAtMost(SPEEDS.lastIndex)
            restart()
        }
    }

    private val SPEEDS = intArrayOf(100, 30, 10, 4, 2)
    private const val MAX_LAG_MS = 10_000L
}
