package top.rootu.dddplayer.player

import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ParserException
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.TsExtractor
import top.rootu.dddplayer.disc.DiscTrack
import java.io.EOFException
import kotlin.math.max
import kotlin.math.min

/**
 * Plays .m2ts files of a Blu-ray disc: 192-byte packets (4-byte TP_extra_header + 188 bytes) with HDMV stream types.
 *
 * It runs the stock [TsExtractor] over an input that hides the 4-byte headers, so PCR, duration and seeking come
 * from Media3. All positions the stock extractor sees (reads, seek requests, seek points) are in 188-byte space and
 * are mapped back to the file here. Plain 188-byte files are not claimed by [sniff], they keep the stock extractor.
 *
 * [tsFlags] are [androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory] flags. [tracks] give the language by PID.
 */
@UnstableApi
class BlurayTsExtractor(
    subtitleParserFactory: SubtitleParser.Factory,
    tsFlags: Int,
    timestampSearchBytes: Int,
    tracks: List<DiscTrack> = emptyList()
) : Extractor {

    private val languages = SparseArray<String>().also { map -> tracks.forEach { t -> t.language?.let { map.put(t.streamId, it) } } }
    private val readers = HdmvPayloadReaderFactory(tsFlags)
    private val ts = TsExtractor(
        TsExtractor.MODE_SINGLE_PMT, 0, subtitleParserFactory, TimestampAdjuster(0), readers, timestampSearchBytes
    )
    private val view = HdmvInput()
    private val holder = PositionHolder()
    private var base = 0L

    override fun sniff(input: ExtractorInput): Boolean {
        val buffer = ByteArray(PACKET * SNIFF_PACKETS)
        input.peekFully(buffer, 0, buffer.size)
        for (start in 0 until PACKET) {
            // Sync byte at offset 4 of five packets in a row; plain 188-byte TS has no 0x47 at this spacing
            if ((0 until SNIFF_PACKETS).all { i -> start + HEADER + i * PACKET < buffer.size && buffer[start + HEADER + i * PACKET] == SYNC }) {
                input.skipFully(start)
                base = input.position
                return true
            }
        }
        return false
    }

    override fun init(output: ExtractorOutput) {
        ts.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val pid = id and PID_MASK
                // Picture-in-picture video would be a second video track the player cannot choose between
                if (type == C.TRACK_TYPE_VIDEO && pid in SECONDARY_VIDEO_PIDS) return DiscardingTrackOutput()
                val track = output.track(id, type)
                return languages.get(pid)?.let { LanguageTrackOutput(track, it) } ?: track
            }

            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(MappedSeekMap(seekMap) { toFile(it) })
        })
    }

    override fun seek(position: Long, timeUs: Long) = ts.seek(logical(position), timeUs)

    override fun release() = ts.release()

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        view.source = input
        // The stock readers may fail on damaged bytes with a plain exception; the player must get an error, not a crash
        val result = try {
            ts.read(view, holder)
        } catch (e: RuntimeException) {
            throw ParserException.createForMalformedContainer("Damaged packet", e)
        }
        if (result == Extractor.RESULT_SEEK) seekPosition.position = toFile(holder.position)
        if (result == Extractor.RESULT_END_OF_INPUT) readers.inputEnded()
        return result
    }

    /** File offset -> offset in 188-byte space; the 4 header bytes of a packet map to the packet's start. */
    private fun logical(position: Long): Long {
        val rel = max(0L, position - base)
        return rel / PACKET * TS_PACKET + max(0L, rel % PACKET - HEADER)
    }

    /** Offset in 188-byte space -> file offset; a packet start maps to its header so seeks stay exact and aligned. */
    private fun toFile(position: Long): Long {
        val rest = position % TS_PACKET
        return base + position / TS_PACKET * PACKET + if (rest == 0L) 0L else HEADER + rest
    }

    /** The file as the stock extractor sees it: only the 188-byte packets. */
    private inner class HdmvInput : ExtractorInput {
        lateinit var source: ExtractorInput
        private var scratch = ByteArray(PACKET)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = transfer(buffer, offset, length, false)
        override fun peek(buffer: ByteArray, offset: Int, length: Int): Int = transfer(buffer, offset, length, true)

        private fun transfer(buffer: ByteArray, offset: Int, length: Int, peek: Boolean): Int {
            if (length == 0) return 0
            val want = min(length, MAX_CHUNK)
            while (true) {
                val from = if (peek) source.peekPosition else source.position
                val span = (toFile(logical(from) + want) - from).toInt()
                if (scratch.size < span) scratch = ByteArray(span)
                val read = if (peek) source.peek(scratch, 0, span) else source.read(scratch, 0, span)
                if (read == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
                var out = 0
                var i = 0
                var inPacket = ((from - base) % PACKET).toInt()
                // Whole packets: byte by byte it is too slow for the bitrate of a disc on a weak device
                while (i < read) {
                    if (inPacket < HEADER) {
                        i += HEADER - inPacket
                        inPacket = HEADER
                        continue
                    }
                    val count = min(PACKET - inPacket, read - i)
                    System.arraycopy(scratch, i, buffer, offset + out, count)
                    out += count
                    i += count
                    inPacket = 0
                }
                if (out > 0) return out
            }
        }

        override fun readFully(buffer: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean =
            fully(buffer, offset, length, allowEndOfInput, false)

        override fun readFully(buffer: ByteArray, offset: Int, length: Int) {
            readFully(buffer, offset, length, false)
        }

        override fun peekFully(buffer: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean =
            fully(buffer, offset, length, allowEndOfInput, true)

        override fun peekFully(buffer: ByteArray, offset: Int, length: Int) {
            peekFully(buffer, offset, length, false)
        }

        private fun fully(buffer: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean, peek: Boolean): Boolean {
            var done = 0
            while (done < length) {
                val n = transfer(buffer, offset + done, length - done, peek)
                if (n == C.RESULT_END_OF_INPUT) {
                    if (allowEndOfInput && done == 0) return false
                    throw EOFException()
                }
                done += n
            }
            return true
        }

        override fun skip(length: Int): Int {
            while (true) {
                val from = source.position
                val skipped = source.skip((toFile(logical(from) + length) - from).toInt())
                if (skipped == C.RESULT_END_OF_INPUT) return C.RESULT_END_OF_INPUT
                val moved = (logical(from + skipped) - logical(from)).toInt()
                if (moved > 0 || length == 0) return moved
            }
        }

        override fun skipFully(length: Int, allowEndOfInput: Boolean): Boolean {
            val from = source.position
            return source.skipFully((toFile(logical(from) + length) - from).toInt(), allowEndOfInput)
        }

        override fun skipFully(length: Int) {
            skipFully(length, false)
        }

        override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean): Boolean {
            val from = source.peekPosition
            return source.advancePeekPosition((toFile(logical(from) + length) - from).toInt(), allowEndOfInput)
        }

        override fun advancePeekPosition(length: Int) {
            advancePeekPosition(length, false)
        }

        override fun resetPeekPosition() = source.resetPeekPosition()
        override fun getPeekPosition(): Long = logical(source.peekPosition)
        override fun getPosition(): Long = logical(source.position)
        override fun getLength(): Long {
            val length = source.length
            return if (length == C.LENGTH_UNSET.toLong()) length else logical(length)
        }

        override fun <E : Throwable> setRetryPosition(position: Long, e: E) = source.setRetryPosition(toFile(position), e)
    }

    private class LanguageTrackOutput(private val delegate: TrackOutput, private val language: String) : TrackOutput by delegate {
        override fun format(format: Format) = delegate.format(format.buildUpon().setLanguage(language).build())
    }

    private class MappedSeekMap(private val inner: SeekMap, private val map: (Long) -> Long) : SeekMap {
        override fun isSeekable() = inner.isSeekable
        override fun getDurationUs() = inner.durationUs
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val points = inner.getSeekPoints(timeUs)
            return if (points.first === points.second) SeekMap.SeekPoints(convert(points.first)) else SeekMap.SeekPoints(convert(points.first), convert(points.second))
        }

        private fun convert(p: SeekPoint) = SeekPoint(p.timeUs, map(p.position))
    }

    companion object {
        private const val HEADER = 4
        private const val TS_PACKET = TsExtractor.TS_PACKET_SIZE
        private const val PACKET = HEADER + TS_PACKET
        private const val SNIFF_PACKETS = 5
        private const val SYNC = TsExtractor.TS_SYNC_BYTE.toByte()
        private const val PID_MASK = 0x1FFF
        private const val MAX_CHUNK = 1 shl 16
        private val SECONDARY_VIDEO_PIDS = 0x1B00..0x1B1F
    }
}
