/*
 * Based on Media3 1.9.0 PsExtractor, PsDurationReader and PsBinarySearchSeeker (Apache License 2.0):
 * https://github.com/androidx/media/blob/1.9.0/libraries/extractor/src/main/java/androidx/media3/extractor/ts/PsExtractor.java
 */
package androidx.media3.extractor.ts

import android.util.SparseArray
import androidx.core.util.forEach
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.SubtitleTranscodingExtractorOutput
import top.rootu.dddplayer.disc.DiscTrack
import java.io.EOFException

/**
 * Extracts a DVD-Video program stream (.VOB) in place of the stock PsExtractor, which feeds the whole
 * private stream 1 to one AC-3 reader: it mixes audio tracks and loses DTS, LPCM and subpictures.
 *
 * Streams are told apart by id: 0xE0 MPEG-2 video, 0xC0-0xDF MPEG audio and, in private stream 1,
 * substream 0x80-0x87 AC-3, 0x88-0x8F DTS, 0xA0-0xA7 LPCM (output as little-endian PCM), 0x20-0x3F subpictures
 * (application/vobsub, one sample per whole SPU).
 *
 * With [tracks] exactly these tracks and the video are created at once, otherwise they are discovered
 * in the first part of the stream. Timestamps start at zero and keep growing when a loose .vob joins
 * several titles and the clock jumps back. Encrypted (CSS) sectors fail with a [ParserException].
 */
@OptIn(UnstableApi::class)
class DvdPsExtractor @JvmOverloads constructor(
    private val subtitleParserFactory: SubtitleParser.Factory,
    private val tracks: List<DiscTrack> = emptyList(),
    palette: List<Int>? = null
) : Extractor {

    private val paletteLine = (palette?.takeIf { it.isNotEmpty() } ?: List(16) { it * 0x111111 })
        .joinToString(", ") { "%06x".format(it and 0xFFFFFF) }
    private val streams = SparseArray<Es>()
    private val packet = ParsableByteArray(PACK_HEADER_SIZE)
    private val durationReader = PsDurationReader()
    private var seeker: PsBinarySearchSeeker? = null
    private lateinit var output: SubtitleTranscodingExtractorOutput

    private var tracksStarted = false
    private var tracksEnded = false
    private var hasSeekMap = false
    private var provisionalDone = false
    private var subtitleFormatsSent = false
    private var flushed = false
    private var videoHeight = 0
    private var lastNewTrackPosition = 0L

    // Timestamps: time = startUs + (ts - base) / 90 kHz. Rebased when the SCR jumps back.
    private var base = C.TIME_UNSET
    private var startUs = 0L
    private var lastScr = C.TIME_UNSET
    private var ptsAheadOfScr = 0L // how far the first timestamp is from the clock of its pack
    private var maxUs = Long.MIN_VALUE
    private var afterJump = false
    private var afterSeek = true
    private var seekTimeUs = 0L

    override fun sniff(input: ExtractorInput): Boolean {
        val sector = ByteArray(SECTOR_SIZE)
        for (n in 0 until SNIFF_SECTORS) {
            try {
                if (!input.peekFully(sector, 0, SECTOR_SIZE, true)) return false
            } catch (e: EOFException) {
                return false
            }
            // A DVD is made of 2048-byte sectors, each starting with a pack
            if (u32(sector, 0) != PACK_START_CODE || (sector[4].toInt() and 0xC4) != 0x44) return false
            var o = 14 + (sector[13].toInt() and 7)
            while (o + 10 < SECTOR_SIZE && u32(sector, o) ushr 8 == 1) {
                val id = sector[o + 3].toInt() and 0xFF
                if (id == NAV_ID) return true
                if (id == PRIVATE_1 && (sector[o + 6].toInt() and 0xC0) == 0x80) {
                    val at = o + 9 + (sector[o + 8].toInt() and 0xFF)
                    if (at < SECTOR_SIZE && sector[at].toInt() and 0xFF in DVD_SUBSTREAMS) return true
                }
                o += 6 + u16(sector, o + 4)
            }
        }
        return false
    }

    override fun init(output: ExtractorOutput) {
        this.output = SubtitleTranscodingExtractorOutput(output, subtitleParserFactory)
    }

    override fun seek(position: Long, timeUs: Long) {
        output.resetSubtitleParsers()
        seeker?.setSeekTargetUs(timeUs)
        streams.forEach { _, es -> es.seek() }
        lastScr = C.TIME_UNSET
        afterSeek = true
        seekTimeUs = timeUs
        flushed = false
        maxUs = Long.MIN_VALUE
        afterJump = false
        // Until the first timestamp is seen the stream is placed at the seek time
        if (base == C.TIME_UNSET) startUs = timeUs
    }

    override fun release() {}

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!tracksStarted) startTracks()
        val length = input.length
        if (length != C.LENGTH_UNSET.toLong() && !durationReader.isDurationReadFinished) {
            return durationReader.readDuration(input, seekPosition)
        }
        if (!hasSeekMap) {
            hasSeekMap = true
            val durationUs = durationReader.durationUs
            // The clock of the last pack is not the end of the file if it restarted (a joined VOB): then the
            // span is shorter than the bytes can carry at the highest DVD rate
            val plausible = durationUs != C.TIME_UNSET && durationUs * 126 / 100 >= length * 9 / 10
            seeker = if (plausible) {
                PsBinarySearchSeeker(durationReader.scrTimestampAdjuster, durationUs, length)
            } else null
            output.seekMap(seeker?.seekMap ?: SeekMap.Unseekable(C.TIME_UNSET))
        }
        seeker?.let { if (it.isSeeking) return it.handlePendingSeek(input, seekPosition) }
        return try {
            readPacket(input)
        } catch (e: EOFException) {
            finish()
        }
    }

    private fun readPacket(input: ExtractorInput): Int {
        input.resetPeekPosition()
        packet.reset(PACK_HEADER_SIZE)
        if (!input.peekFully(packet.data, 0, 4, true)) return finish()
        val code = u32(packet.data, 0)
        when {
            code == PACK_START_CODE -> {
                input.peekFully(packet.data, 4, PACK_HEADER_SIZE - 4)
                packet.setPosition(4)
                onScr(PsDurationReader.readScrValueFromPack(packet))
                input.skipFully(PACK_HEADER_SIZE + (packet.data[13].toInt() and 7))
            }
            code == SYSTEM_HEADER_START_CODE -> {
                input.peekFully(packet.data, 4, 2)
                input.skipFully(6 + u16(packet.data, 4))
            }
            code == PROGRAM_END_CODE -> input.skipFully(4) // loose .vob files may be joined from several files
            code ushr 8 != 1 -> input.skipFully(1) // resync
            else -> readPes(input, code and 0xFF)
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun readPes(input: ExtractorInput, id: Int) {
        input.peekFully(packet.data, 4, 2)
        var total = 6 + u16(packet.data, 4)
        // A file cut inside a packet: take what is there
        if (input.length != C.LENGTH_UNSET.toLong()) total = minOf(total.toLong(), input.length - input.position).toInt()
        if (id != PRIVATE_1 && id != VIDEO_ID && id and AUDIO_MASK != AUDIO_ID || total < 9) {
            input.skipFully(total)
            return
        }
        packet.reset(total)
        input.readFully(packet.data, 0, total)
        val d = packet.data
        if ((d[6].toInt() and 0xC0) != 0x80) return
        if ((d[6].toInt() and 0x30) != 0) {
            throw ParserException.createForUnsupportedContainerFeature(
                "This DVD is CSS-encrypted (scrambled PES packets), decryption is not supported"
            )
        }
        val flags = (d[7].toInt() ushr 6) and 3
        val headerLength = d[8].toInt() and 0xFF
        val payloadStart = 9 + headerLength
        if (payloadStart > total) return
        val pts = if (flags >= 2 && headerLength >= 5) readTimestamp(d, 9) else C.TIME_UNSET
        val dts = if (flags == 3 && headerLength >= 10) readTimestamp(d, 14) else C.TIME_UNSET
        if (base == C.TIME_UNSET) {
            base = if (dts != C.TIME_UNSET) dts else pts
            if (base != C.TIME_UNSET && lastScr != C.TIME_UNSET) ptsAheadOfScr = base - lastScr
        }
        var timeUs = if (pts != C.TIME_UNSET && base != C.TIME_UNSET) toUs(pts) else C.TIME_UNSET
        if (timeUs != C.TIME_UNSET) {
            if (afterJump) {
                // The delay of PTS from SCR differs between VOBs: do not start before what was already played
                afterJump = false
                if (timeUs < maxUs) {
                    base -= (maxUs - timeUs) * 9 / 100
                    timeUs = maxUs
                }
            }
            maxUs = maxOf(maxUs, timeUs)
        }

        packet.setPosition(payloadStart)
        var key = id
        if (id == PRIVATE_1) {
            if (packet.bytesLeft() < 1) return
            key = packet.readUnsignedByte()
        }
        var es = streams.get(key)
        if (es == null && tracks.isEmpty() && !tracksEnded) {
            es = createEs(key, null)?.also { lastNewTrackPosition = input.position }
        }
        if (es == null) return
        es.fed = true
        es.consume(packet, timeUs)
        if (timeUs != C.TIME_UNSET) streams.forEach { _, e -> e.tick(timeUs) }
        if (!subtitleFormatsSent && videoHeight != 0) {
            subtitleFormatsSent = true
            streams.forEach { _, e -> (e as? SpuEs)?.ensureFormat() }
        }
        val position = input.position
        if (!provisionalDone && position > LATE_TRACK_BYTES) provideLateTracks()
        if (!tracksEnded && (position > MAX_DISCOVERY_BYTES ||
                    streams.get(VIDEO_ID) != null && position > lastNewTrackPosition + DISCOVERY_AFTER_LAST_BYTES &&
                    (0 until streams.size()).any { streams.keyAt(it) != VIDEO_ID && streams.valueAt(it).fed })
        ) {
            tracksEnded = true
            output.endTracks()
        }
    }

    private fun startTracks() {
        tracksStarted = true
        if (tracks.isEmpty()) return
        createEs(VIDEO_ID, null)
        tracks.forEach { if (streams.get(it.streamId) == null) createEs(it.streamId, it.language) }
        tracksEnded = true
        output.endTracks()
    }

    /** Tracks still without data get a guess of a format: the player does not start until all have one. */
    private fun provideLateTracks() {
        provisionalDone = true
        streams.forEach { _, es -> if (!es.fed) es.provisional() }
    }

    private fun finish(): Int {
        if (!flushed) {
            flushed = true
            streams.forEach { _, es -> es.finish() }
            if (!provisionalDone) provideLateTracks()
            if (!tracksEnded) {
                tracksEnded = true
                output.endTracks()
            }
        }
        return Extractor.RESULT_END_OF_INPUT
    }

    private fun onScr(scr: Long) {
        if (scr == C.TIME_UNSET) return
        if (afterSeek) {
            afterSeek = false
            // A seek that lands far from its time (the clock jumped in the file): keep the requested time
            if (base != C.TIME_UNSET) {
                val landedUs = toUs(scr + ptsAheadOfScr)
                if (Math.abs(landedUs - seekTimeUs) > JUMP_US) base += (landedUs - seekTimeUs) * 9 / 100
            }
        } else if (lastScr != C.TIME_UNSET && scr < lastScr && base != C.TIME_UNSET) {
            // The clock jumped back (a new VOB): continue from where the time stopped
            base += scr - lastScr
            afterJump = true
        }
        lastScr = scr
    }

    private fun toUs(ts: Long): Long {
        var diff = ts - base
        if (diff > WRAP / 2) diff -= WRAP else if (diff < -WRAP / 2) diff += WRAP
        return startUs + diff * 100 / 9
    }

    private fun createEs(id: Int, language: String?): Es? {
        val es: Es = when (id) {
            VIDEO_ID -> ReaderEs(id, H262Reader(MimeTypes.VIDEO_PS), null)
            in 0xC0..0xDF -> ReaderEs(
                id, MpegAudioReader(language, 0, MimeTypes.VIDEO_PS),
                guess(id, MimeTypes.AUDIO_MPEG_L2, 2, language)
            )
            in 0x80..0x87 -> ReaderEs(
                id, Ac3Reader(language, 0, MimeTypes.VIDEO_PS), guess(id, MimeTypes.AUDIO_AC3, 2, language), true
            )
            in 0x88..0x8F -> ReaderEs(
                id, DtsReader(language, 0, DtsReader.EXTSS_HEADER_SIZE_MAX, MimeTypes.VIDEO_PS),
                guess(id, MimeTypes.AUDIO_DTS, 6, language), true
            )
            in 0xA0..0xA7 -> LpcmEs(id, language)
            in 0x20..0x3F -> SpuEs(id, language)
            else -> return null
        }
        streams.put(id, es)
        return es
    }

    private fun guess(id: Int, mimeType: String, channels: Int, language: String?) =
        Format.Builder().setId(id.toString()).setContainerMimeType(MimeTypes.VIDEO_PS)
            .setSampleMimeType(mimeType).setChannelCount(channels).setSampleRate(48_000).setLanguage(language).build()

    private abstract inner class Es(val id: Int) {
        var fed = false
        abstract fun consume(d: ParsableByteArray, timeUs: Long)
        open fun provisional() {}
        open fun seek() {}
        open fun tick(timeUs: Long) {}
        open fun finish() {}
    }

    /** Video, MPEG audio, AC-3 and DTS: the stock readers, fed with whole access units. */
    private inner class ReaderEs(
        id: Int,
        private val reader: ElementaryStreamReader,
        private val guessedFormat: Format?,
        private val hasPointer: Boolean = false
    ) : Es(id) {
        private var synced = false
        private var timed = false

        init {
            reader.createTracks(output, TsPayloadReader.TrackIdGenerator(id, MAX_ID_PLUS_ONE))
        }

        override fun provisional() {
            guessedFormat?.let { output.track(id, C.TRACK_TYPE_AUDIO).format(it) }
        }

        override fun seek() {
            synced = false
            reader.seek()
        }

        override fun finish() {
            if (id == VIDEO_ID && timed) reader.packetFinished(true)
        }

        override fun consume(d: ParsableByteArray, timeUs: Long) {
            var t = timeUs
            if (hasPointer) {
                // After the substream id: frame count, pointer to the first frame starting here (from the
                // last pointer byte). The bytes before it finish the frame of the previous packet.
                if (d.bytesLeft() < 3) return
                d.skipBytes(1)
                val pointer = d.readUnsignedShort()
                if (pointer > 0) {
                    val head = minOf(pointer - 1, d.bytesLeft())
                    if (synced && head > 0) {
                        val end = d.limit()
                        d.setLimit(d.position + head)
                        reader.consume(d)
                        d.setLimit(end)
                    } else d.skipBytes(head)
                    if (!synced && t == C.TIME_UNSET) return
                    synced = true
                } else if (!synced) return
            } else if (id == VIDEO_ID) {
                // Start (also after a seek) at a sequence header, where a GOP begins
                val at = if (!synced || videoHeight == 0) findSequenceHeader(d) else -1
                if (at >= 0 && videoHeight == 0) {
                    videoHeight = ((d.data[at + 5].toInt() and 0x0F) shl 8) or (d.data[at + 6].toInt() and 0xFF)
                }
                if (!synced) {
                    if (at < 0) return
                    // The timestamp of a packet that has a picture before the header is of that picture: out by
                    // a few frames for the first picture, which is better than none
                    d.setPosition(at)
                    synced = true
                }
            } else if (!synced) {
                if (t == C.TIME_UNSET) return
                synced = true
            }
            if (t != C.TIME_UNSET) {
                timed = true
                reader.packetStarted(t, 0)
            }
            reader.consume(d)
        }

        private fun findSequenceHeader(d: ParsableByteArray): Int {
            val data = d.data
            for (i in d.position until d.limit() - 7) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1 &&
                    (data[i + 3].toInt() and 0xFF) == 0xB3
                ) return i
            }
            return -1
        }
    }

    /** DVD LPCM: 3 bytes of the pointer header and 3 bytes of the LPCM header, then big-endian samples. */
    private inner class LpcmEs(id: Int, private val language: String?) : Es(id) {
        private val out = output.track(id, C.TRACK_TYPE_AUDIO)
        private var format: Format? = null
        private var nextUs = C.TIME_UNSET
        private var rest = EMPTY // the start of a sample group that goes on in the next packet

        override fun provisional() = out.format(
            Format.Builder().setId(id.toString()).setContainerMimeType(MimeTypes.VIDEO_PS)
                .setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT)
                .setChannelCount(2).setSampleRate(48_000).setLanguage(language).build()
        )

        override fun seek() {
            nextUs = C.TIME_UNSET
            rest = EMPTY
        }

        override fun consume(d: ParsableByteArray, timeUs: Long) {
            if (d.bytesLeft() < 6) return
            d.skipBytes(4)
            val b = d.readUnsignedByte()
            d.skipBytes(1)
            val bits = when (b ushr 6) {
                0 -> 16
                1 -> 20
                2 -> 24
                else -> return
            }
            val rate = when ((b ushr 4) and 3) {
                0 -> 48_000
                1 -> 96_000
                else -> return
            }
            val channels = (b and 7) + 1
            // 20 and 24 bits come in groups of 2 sample frames: the high 16 bits of all samples, then the low parts
            val groupBytes = when (bits) {
                16 -> 2 * channels
                20 -> 5 * channels
                else -> 6 * channels
            }
            // Packets need not end at a group: muxers cut the PCM anywhere
            val src = if (rest.isEmpty()) d.data else rest + d.data.copyOfRange(d.position, d.limit())
            val at = if (rest.isEmpty()) d.position else 0
            val end = if (rest.isEmpty()) d.limit() else src.size
            val groups = (end - at) / groupBytes
            val frames = groups * if (bits == 16) 1 else 2
            val time = if (rest.isEmpty() && timeUs != C.TIME_UNSET) timeUs else nextUs
            if (time == C.TIME_UNSET) {
                rest = EMPTY
                return
            }
            rest = src.copyOfRange(at + groups * groupBytes, end)
            d.setPosition(d.limit())
            if (frames == 0) return
            val bytesPerSample = if (bits == 16) 2 else 3
            val pcm = ByteArray(frames * channels * bytesPerSample)
            if (bits == 16) {
                for (i in 0 until frames * channels) {
                    pcm[2 * i] = src[at + 2 * i + 1]
                    pcm[2 * i + 1] = src[at + 2 * i]
                }
            } else {
                val samples = 2 * channels
                for (g in 0 until groups) {
                    val s0 = at + g * groupBytes
                    for (s in 0 until samples) {
                        val low = if (bits == 24) src[s0 + 2 * samples + s].toInt() and 0xFF else {
                            ((src[s0 + 2 * samples + s / 2].toInt() ushr (if (s % 2 == 0) 4 else 0)) and 0x0F) shl 4
                        }
                        val o = (g * samples + s) * 3
                        pcm[o] = low.toByte()
                        pcm[o + 1] = src[s0 + 2 * s + 1]
                        pcm[o + 2] = src[s0 + 2 * s]
                    }
                }
            }
            val newFormat = Format.Builder().setId(id.toString()).setContainerMimeType(MimeTypes.VIDEO_PS)
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(if (bits == 16) C.ENCODING_PCM_16BIT else C.ENCODING_PCM_24BIT)
                .setChannelCount(channels).setSampleRate(rate).setLanguage(language).build()
            if (newFormat != format) {
                format = newFormat
                out.format(newFormat)
            }
            out.sampleData(ParsableByteArray(pcm), pcm.size)
            out.sampleMetadata(time, C.BUFFER_FLAG_KEY_FRAME, pcm.size, 0, null)
            nextUs = time + frames * 1_000_000L / rate
        }
    }

    /**
     * Subpictures: a sample is a whole SPU, as VobsubParser expects. It knows no stop time, so a sample
     * with no picture follows at the stop command of the SPU, unless the next SPU comes first.
     */
    private inner class SpuEs(id: Int, private val language: String?) : Es(id) {
        private val out = output.track(id, C.TRACK_TYPE_TEXT)
        private var formatSent = false
        private var spu = EMPTY
        private var have = 0
        private var spuUs = C.TIME_UNSET
        private var clearUs = C.TIME_UNSET

        fun ensureFormat() {
            if (formatSent) return
            formatSent = true
            // The subpicture plane is the 720-wide frame of the video
            val idx = "size: 720x${if (videoHeight in 1..480) 480 else 576}\npalette: $paletteLine\n"
            out.format(
                Format.Builder().setId(id.toString()).setContainerMimeType(MimeTypes.VIDEO_PS)
                    .setSampleMimeType(MimeTypes.APPLICATION_VOBSUB).setLanguage(language)
                    .setInitializationData(listOf(idx.toByteArray())).build()
            )
        }

        override fun provisional() = ensureFormat()

        override fun seek() {
            spu = EMPTY
            have = 0
            clearUs = C.TIME_UNSET
        }

        override fun tick(timeUs: Long) {
            if (clearUs != C.TIME_UNSET && timeUs >= clearUs) sendClear()
        }

        override fun finish() {
            if (clearUs != C.TIME_UNSET) sendClear()
        }

        override fun consume(d: ParsableByteArray, timeUs: Long) {
            if (timeUs != C.TIME_UNSET) {
                // The timestamp is on the packet where an SPU starts
                spu = if (d.bytesLeft() >= 2) ByteArray(u16(d.data, d.position)) else EMPTY
                have = 0
                spuUs = timeUs
            }
            val n = minOf(d.bytesLeft(), spu.size - have)
            if (n <= 0) return
            d.readBytes(spu, have, n)
            have += n
            if (have == spu.size) {
                if (spu.size >= MIN_SPU_SIZE) emit()
                spu = EMPTY
            }
        }

        private fun emit() {
            ensureFormat()
            if (clearUs != C.TIME_UNSET && clearUs < spuUs) sendClear()
            clearUs = C.TIME_UNSET
            send(spu, spuUs)
            val stop = stopDelayUs(spu)
            if (stop >= 0) clearUs = spuUs + stop
        }

        private fun sendClear() {
            send(NO_PICTURE, clearUs)
            clearUs = C.TIME_UNSET
        }

        private fun send(data: ByteArray, timeUs: Long) {
            out.sampleData(ParsableByteArray(data), data.size)
            out.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, data.size, 0, null)
        }

        /** The delay of the control sequence with the stop command in microseconds, -1 if there is none. */
        private fun stopDelayUs(s: ByteArray): Long {
            var seq = u16(s, 2)
            repeat(MAX_SEQUENCES) {
                if (seq + 4 > s.size) return -1
                val date = u16(s, seq)
                val next = u16(s, seq + 2)
                var i = seq + 4
                while (i < s.size) {
                    when (s[i].toInt() and 0xFF) {
                        2 -> return date * 1_024_000L / 90 // units of 1024 / 90 000 s
                        0, 1 -> i += 1
                        3, 4 -> i += 3
                        5 -> i += 7
                        6 -> i += 5
                        7 -> i += 1 + (if (i + 3 <= s.size) u16(s, i + 1) else s.size)
                        else -> break
                    }
                }
                if (next <= seq) return -1
                seq = next
            }
            return -1
        }
    }

    private companion object {
        const val SECTOR_SIZE = 2048
        const val SNIFF_SECTORS = 128
        const val PACK_HEADER_SIZE = 14
        const val PACK_START_CODE = 0x000001BA
        const val SYSTEM_HEADER_START_CODE = 0x000001BB
        const val PROGRAM_END_CODE = 0x000001B9
        const val PRIVATE_1 = 0xBD
        const val NAV_ID = 0xBF
        const val VIDEO_ID = 0xE0
        const val AUDIO_ID = 0xC0
        const val AUDIO_MASK = 0xE0
        const val MAX_ID_PLUS_ONE = 0x100
        const val WRAP = 1L shl 33
        const val JUMP_US = 1_000_000L
        const val MIN_SPU_SIZE = 8
        const val MAX_SEQUENCES = 8

        // Search for tracks without a list: the first 1 MB, less once the audio and the video are found
        const val MAX_DISCOVERY_BYTES = 1L shl 20
        const val DISCOVERY_AFTER_LAST_BYTES = 256L shl 10

        // A listed track that has no data by here gets a guessed format
        const val LATE_TRACK_BYTES = 256L shl 10
        val DVD_SUBSTREAMS = setOf(0x20..0x3F, 0x80..0x8F, 0xA0..0xA7).flatten().toSet()
        val EMPTY = ByteArray(0)

        // Too short to be an SPU: VobsubParser gives an empty cue, which clears the screen
        val NO_PICTURE = byteArrayOf(0)

        fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
        fun u32(b: ByteArray, o: Int) = (u16(b, o) shl 16) or u16(b, o + 2)

        fun readTimestamp(d: ByteArray, o: Int): Long =
            ((d[o].toLong() and 0x0E) shl 29) or ((d[o + 1].toLong() and 0xFF) shl 22) or
                    ((d[o + 2].toLong() and 0xFE) shl 14) or ((d[o + 3].toLong() and 0xFF) shl 7) or
                    ((d[o + 4].toLong() and 0xFE) shr 1)
    }
}
