package top.rootu.dddplayer.disc

import java.io.Closeable
import java.io.IOException

/** Random access to a file: on the device, on a server, or inside a disc image. */
interface DiscBytes : Closeable {
    val size: Long

    /** Reads up to [length] bytes, returns how many were read or -1 at the end. */
    @Throws(IOException::class)
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

/** @param modified when the file was changed, 0 if it is not known */
data class DiscEntry(val name: String, val isDirectory: Boolean, val size: Long, val modified: Long = 0)

/** Files of a disc: a folder or an image. Paths are relative to the disc root, "/"-separated, case-insensitive. */
interface DiscFiles : Closeable {
    /** Null when there is no such folder. */
    @Throws(IOException::class)
    fun list(path: String): List<DiscEntry>?

    /** Null when there is no such file. */
    @Throws(IOException::class)
    fun open(path: String): DiscBytes?
}

enum class DiscKind { BLURAY, DVD }

/**
 * An elementary stream named by the disc.
 * [streamId] is the PID on Blu-ray. On DVD it is the substream id of private stream 1 (0x80 AC-3, 0x88 DTS,
 * 0xA0 LPCM, 0x20 subpicture) or the MPEG audio stream id (0xC0). [language] is ISO 639 or null.
 */
data class DiscTrack(val streamId: Int, val language: String?)

/**
 * A continuous piece of a title: timestamps do not jump inside it.
 * [paths] are read as one joined file (VTS_01_1.VOB, VTS_01_2.VOB...), [ranges] are the bytes of it to play, in order.
 * [startUs] is the timestamp of the piece's start in the stream itself, null if unknown.
 */
data class DiscSegment(
    val paths: List<String>,
    val ranges: List<LongRange>,
    val startUs: Long?,
    val durationUs: Long
)

data class DiscTitle(
    val kind: DiscKind,
    val segments: List<DiscSegment>,
    val audio: List<DiscTrack>,
    val subtitles: List<DiscTrack>,
    /** Chapter starts from the beginning of the title. */
    val chaptersUs: List<Long>,
    /** DVD subpicture palette: 16 colors 0xRRGGBB. */
    val palette: List<Int>? = null,
    /** The number of the Blu-ray playlist. */
    val playlist: Int? = null
) {
    val durationUs: Long get() = segments.sumOf { it.durationUs }
}
