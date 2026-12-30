package top.rootu.dddplayer.player

import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DtsUtil
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader
import androidx.media3.extractor.ts.TsPayloadReader.TrackIdGenerator
import kotlin.math.max
import kotlin.math.min

/**
 * Payload readers for the stream types of a Blu-ray disc (HDMV). Media3 has no VC-1, LPCM, TrueHD or PGS readers
 * and reads 0x80 as H.262 and 0x86 as splice info, so those types are taken here and the rest go to the stock factory.
 */
@UnstableApi
internal class HdmvPayloadReaderFactory(flags: Int) : TsPayloadReader.Factory {
    private val stock = DefaultTsPayloadReaderFactory(flags)
    private val buffered = ArrayList<BufferedReader>()

    /** The stock extractor tells the readers about the end of the input only when a PES packet has no length. */
    fun inputEnded() = buffered.forEach { it.finish() }

    private fun <T : BufferedReader> T.register() = also { buffered += it }

    override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> = stock.createInitialPayloadReaders()

    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? {
        val language = esInfo.language
        return when (streamType) {
            0x80 -> PesReader(LpcmReader(language).register())
            0x81 -> stock.createPayloadReader(TsExtractor.TS_STREAM_TYPE_AC3, esInfo)
            0x82, 0x85, 0x86 -> PesReader(DtsAccessUnitReader(language).register())
            0x83 -> PesReader(TrueHdReader(language, esInfo.roleFlags).register())
            0x84, 0xA1 -> stock.createPayloadReader(TsExtractor.TS_STREAM_TYPE_E_AC3, esInfo)
            // Secondary DTS-HD has an extension substream only (DTS Express), the stock reader handles that
            0xA2 -> stock.createPayloadReader(TsExtractor.TS_STREAM_TYPE_DTS_HD, esInfo)
            0x90 -> PesReader(PgsReader(language).register())
            0xEA -> PesReader(Vc1Reader(language).register())
            // 0x91/0x92 interactive and text subtitles, 0x20 MVC dependent view and the rest of the vendor range
            in 0x80..0xFF -> null
            else -> stock.createPayloadReader(streamType, esInfo)
        }
    }
}

private const val MAX_BUFFER = 8 shl 20

/**
 * Collects the bytes of a stream so that an access unit may begin in one PES packet and end in another.
 * A subclass looks at the buffer in [parse] and returns how many leading bytes it is done with.
 */
@UnstableApi
internal abstract class BufferedReader(protected val language: String?) : ElementaryStreamReader {
    protected var buf = ByteArray(1 shl 14)
    protected var len = 0
    protected lateinit var out: TrackOutput
    protected lateinit var formatId: String
    protected abstract val trackType: Int
    private var pts = C.TIME_UNSET
    private var ptsAt = 0
    private var ptsTaken = 0

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TrackIdGenerator) {
        idGenerator.generateNewId()
        formatId = idGenerator.formatId
        out = extractorOutput.track(idGenerator.trackId, trackType)
        opened(extractorOutput, idGenerator)
    }

    protected open fun opened(extractorOutput: ExtractorOutput, idGenerator: TrackIdGenerator) = Unit
    protected open fun reset() = Unit

    /** [pesEnded]: all bytes of the PES packet are in the buffer. [inputEnded]: there will be no more data. */
    protected abstract fun parse(pesEnded: Boolean, inputEnded: Boolean): Int

    override fun seek() {
        len = 0
        pts = C.TIME_UNSET
        reset()
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        pts = pesTimeUs
        ptsAt = len
        ptsTaken = 0
    }

    override fun consume(data: ParsableByteArray) {
        val n = data.bytesLeft()
        if (len + n > MAX_BUFFER) seek() // not a stream we understand: start over instead of growing without limit
        if (len + n > buf.size) buf = buf.copyOf(max(buf.size * 2, len + n))
        data.readBytes(buf, len, n)
        len += n
        run(pesEnded = false, inputEnded = false)
    }

    override fun packetFinished(isEndOfInput: Boolean) = run(pesEnded = true, inputEnded = isEndOfInput)

    fun finish() = run(pesEnded = true, inputEnded = true)

    private fun run(pesEnded: Boolean, inputEnded: Boolean) {
        try {
            drop(parse(pesEnded, inputEnded))
        } catch (e: RuntimeException) {
            // The bytes do not make sense to a parser that believed them: start looking for a unit again
            seek()
        }
    }

    private fun drop(n: Int) {
        if (n <= 0) return
        System.arraycopy(buf, n, buf, 0, len - n)
        len -= n
        ptsAt = max(0, ptsAt - n)
    }

    /** The time of the PES packet if the bytes from [index] on belong to it. Each [who] gets it once. */
    protected fun takePts(index: Int, who: Int = 0): Long {
        if (pts == C.TIME_UNSET || index < ptsAt || ptsTaken and (1 shl who) != 0) return C.TIME_UNSET
        ptsTaken = ptsTaken or (1 shl who)
        return pts
    }

    protected fun sample(timeUs: Long, flags: Int, from: Int, size: Int) = sample(buf, timeUs, flags, from, size)

    protected fun sample(data: ByteArray, timeUs: Long, flags: Int, from: Int, size: Int, to: TrackOutput = out) {
        to.sampleData(ParsableByteArray(data, from + size).also { it.position = from }, size)
        to.sampleMetadata(timeUs, flags, size, 0, null)
    }

    protected fun u16(i: Int) = (buf[i].toInt() and 0xFF shl 8) or (buf[i + 1].toInt() and 0xFF)
    protected fun u32(i: Int) = (u16(i) shl 16) or u16(i + 2)
}

/** VC-1 Advanced Profile: an access unit is a frame with the sequence header and entry point that precede it. */
@UnstableApi
private class Vc1Reader(language: String?) : BufferedReader(language) {
    override val trackType = C.TRACK_TYPE_VIDEO
    private var format: Format? = null
    private var interlace = false
    private var frameDurationUs = 41_708L
    private var synced = false
    private var scan = 0
    private var hasFrame = false
    private var timed = false
    private var auTime = C.TIME_UNSET
    private var lastTime = C.TIME_UNSET
    private var seqAt = -1
    private var frameAt = -1

    override fun reset() {
        synced = false
        scan = 0
        resetAu()
    }

    private fun resetAu() {
        hasFrame = false
        timed = false
        seqAt = -1
        frameAt = -1
    }

    override fun parse(pesEnded: Boolean, inputEnded: Boolean): Int {
        var auStart = if (synced) 0 else -1
        var i = scan
        while (i + 4 <= len) {
            if (buf[i].toInt() != 0 || buf[i + 1].toInt() != 0 || buf[i + 2].toInt() != 1) {
                // A start code is 0, 0, 1: after any other third byte none can begin at these three
                i += if (buf[i + 2].toInt() and 0xFE != 0) 3 else 1
                continue
            }
            val code = buf[i + 3].toInt() and 0xFF
            // 0x0F sequence header, 0x0E entry point, 0x0D frame; 0x0C is the second field of the same access unit
            if (code == 0x0F || code == 0x0E || code == 0x0D) {
                if (auStart >= 0 && hasFrame) {
                    emit(auStart, i)
                    auStart = -1
                    resetAu()
                }
                if (auStart < 0) {
                    auStart = i
                    synced = true
                }
                if (!timed) {
                    auTime = takePts(i)
                    timed = true
                }
                if (code == 0x0D) {
                    hasFrame = true
                    if (frameAt < 0) frameAt = i
                } else if (code == 0x0F && seqAt < 0) seqAt = i
            }
            i += 4
        }
        if (inputEnded && auStart >= 0 && hasFrame) {
            emit(auStart, len)
            auStart = len
            resetAu()
        }
        val drop = if (auStart >= 0) auStart else max(0, len - 3)
        // Indexes of the access unit in progress move with the buffer
        if (seqAt >= 0) seqAt -= drop
        if (frameAt >= 0) frameAt -= drop
        scan = max(0, i - drop)
        return drop
    }

    private fun emit(start: Int, end: Int) {
        val seq = seqAt
        if (format == null && seq >= 0) format = parseSequenceHeader(seq, start, end)?.also { out.format(it) }
        if (format == null) return // nothing to decode with yet
        val time = when {
            auTime != C.TIME_UNSET -> auTime
            lastTime != C.TIME_UNSET -> lastTime + frameDurationUs
            else -> return
        }
        lastTime = time
        val key = seq >= 0 || (frameAt >= 0 && isIntraFrame(frameAt))
        sample(time, if (key) C.BUFFER_FLAG_KEY_FRAME else 0, start, end - start)
    }

    private fun isIntraFrame(at: Int): Boolean {
        val bits = ParsableBitArray(buf.copyOfRange(at + 4, min(len, at + 7)).copyOf(3))
        var fieldInterlace = false
        if (interlace && bits.readBit() && bits.readBit()) fieldInterlace = true
        val type = bits.readBits(3)
        // Frame types: P '0', B '10', I '110'; field pairs: I/I and I/P start with an intra field
        return if (fieldInterlace) type <= 1 else type == 6
    }

    /** From [seqAt] to the frame: the sequence header and entry point are what the decoder gets as codec data. */
    private fun parseSequenceHeader(seqAt: Int, start: Int, end: Int): Format? {
        val frame = if (frameAt >= 0) frameAt else end
        val initData = buf.copyOfRange(seqAt, frame)
        val bits = ParsableBitArray(buf.copyOfRange(seqAt + 4, min(end, seqAt + 4 + 24)).copyOf(24))
        if (bits.readBits(2) != 3) return null // simple and main profiles have no start codes
        bits.skipBits(3 + 2 + 3 + 5 + 1) // level, colordiff_format, frmrtq_postproc, bitrtq_postproc, postproc_flag
        val width = (bits.readBits(12) + 1) * 2
        val height = (bits.readBits(12) + 1) * 2
        bits.skipBits(1) // pulldown_flag
        interlace = bits.readBit()
        bits.skipBits(4) // tfcntr_flag, finterp_flag, reserved, psf
        var pixelRatio = 1f
        var frameRate = Format.NO_VALUE.toFloat()
        if (bits.readBit()) { // display_extended_info
            bits.skipBits(28)
            if (bits.readBit()) { // aspect_ratio_flag
                val index = bits.readBits(4)
                pixelRatio = if (index == 15) {
                    val w = bits.readBits(8)
                    val h = bits.readBits(8)
                    if (w > 0 && h > 0) w / h.toFloat() else 1f
                } else PIXEL_ASPECT.getOrElse(index) { 1f }
            }
            if (bits.readBit()) { // framerate_flag
                frameRate = if (bits.readBit()) (bits.readBits(16) + 1) / 32f else {
                    val nr = FRAME_RATE_NR.getOrElse(bits.readBits(8)) { 0 }
                    val dr = FRAME_RATE_DR.getOrElse(bits.readBits(4)) { 0 }
                    if (nr > 0 && dr > 0) nr / dr.toFloat() else frameRate
                }
            }
        }
        if (frameRate > 0) frameDurationUs = (1_000_000 / frameRate).toLong()
        return Format.Builder().setId(formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T)
            .setSampleMimeType(MimeTypes.VIDEO_VC1).setWidth(width).setHeight(height)
            .setPixelWidthHeightRatio(pixelRatio).setFrameRate(frameRate).setInitializationData(listOf(initData)).build()
    }

    private companion object {
        val PIXEL_ASPECT = floatArrayOf(1f, 1f, 12 / 11f, 10 / 11f, 16 / 11f, 40 / 33f, 24 / 11f, 20 / 11f, 32 / 11f, 80 / 33f, 18 / 11f, 15 / 11f, 64 / 33f, 160 / 99f)
        val FRAME_RATE_NR = intArrayOf(0, 24000, 25000, 30000, 50000, 60000, 48000, 72000)
        val FRAME_RATE_DR = intArrayOf(0, 1000, 1001)
    }
}

/** Blu-ray LPCM: a 4-byte header per PES packet, then big-endian samples with LFE last. Output is little-endian PCM. */
@UnstableApi
private class LpcmReader(language: String?) : BufferedReader(language) {
    override val trackType = C.TRACK_TYPE_AUDIO
    private var format: Format? = null

    override fun parse(pesEnded: Boolean, inputEnded: Boolean): Int {
        if (!pesEnded) return 0
        process()
        return len
    }

    private fun process() {
        if (len < 4) return
        val channels = CHANNELS.getOrElse(buf[2].toInt() and 0xFF shr 4) { 0 }
        val rate = RATES.getOrElse(buf[2].toInt() and 0x0F) { 0 }
        val bytes = when (buf[3].toInt() and 0xFF shr 6) {
            1 -> 2
            2, 3 -> 3 // 20-bit samples sit in 24-bit slots
            else -> 0
        }
        if (channels == 0 || rate == 0 || bytes == 0) return
        // Odd channel counts carry one more, empty, channel at the end of each frame
        val stride = channels + (channels and 1)
        val frameSize = stride * bytes
        val frames = min(len - 4, u16(0)) / frameSize
        val time = takePts(0)
        if (frames == 0 || time == C.TIME_UNSET) return
        val encoding = if (bytes == 2) C.ENCODING_PCM_16BIT else C.ENCODING_PCM_24BIT
        if (format?.let { it.channelCount != channels || it.sampleRate != rate || it.pcmEncoding != encoding } != false) {
            format = Format.Builder().setId(formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(encoding).setChannelCount(channels).setSampleRate(rate).setLanguage(language).build().also { out.format(it) }
        }
        val order = if (channels == 6) ORDER_5_1 else if (channels == 8) ORDER_7_1 else IntArray(channels) { it }
        val pcm = ByteArray(frames * channels * bytes)
        var o = 0
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                val from = 4 + f * frameSize + order[c] * bytes
                for (b in bytes - 1 downTo 0) pcm[o++] = buf[from + b]
            }
        }
        sample(pcm, time, C.BUFFER_FLAG_KEY_FRAME, 0, pcm.size)
    }

    private companion object {
        // Channel assignment -> channel count; sampling frequency -> Hz
        val CHANNELS = intArrayOf(0, 1, 0, 2, 3, 3, 4, 4, 5, 6, 7, 8, 0, 0, 0, 0)
        val RATES = intArrayOf(0, 48000, 0, 0, 96000, 192000, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

        // Disc order is L R C Ls Rs LFE (5.1) and L R C Ls Lb Rb Rs LFE (7.1, as ffmpeg's decoder reads it);
        // the player wants L R C LFE and then the surround channels. Entry c is the disc channel for output c
        val ORDER_5_1 = intArrayOf(0, 1, 2, 5, 3, 4)
        val ORDER_7_1 = intArrayOf(0, 1, 2, 7, 4, 5, 3, 6)
    }
}

/**
 * DTS, DTS-HD High Resolution and Master Audio as the Matroska extractor gives them: one sample per access unit,
 * the core frame followed by its extension substreams. The stock reader keeps the core only.
 */
@UnstableApi
private class DtsAccessUnitReader(language: String?) : BufferedReader(language) {
    override val trackType = C.TRACK_TYPE_AUDIO
    private var format: Format? = null
    private var timed = false
    private var auTime = C.TIME_UNSET
    private var nextTime = C.TIME_UNSET

    override fun reset() {
        timed = false
        nextTime = C.TIME_UNSET
    }

    override fun parse(pesEnded: Boolean, inputEnded: Boolean): Int {
        var pos = 0
        while (true) {
            while (pos + 4 <= len && DtsUtil.getFrameType(u32(pos)) != DtsUtil.FRAME_TYPE_CORE) pos++
            if (pos + CORE_HEADER > len) break
            val header = buf.copyOfRange(pos, pos + CORE_HEADER)
            val coreSize = DtsUtil.getDtsFrameSize(header)
            if (coreSize < MIN_CORE || coreSize > MAX_CORE) {
                pos++
                timed = false
                continue
            }
            if (!timed) {
                auTime = takePts(pos).let { if (it != C.TIME_UNSET) it else nextTime }
                timed = true
            }
            var end = pos + coreSize
            var complete = true
            while (true) {
                if (end + 4 > len) {
                    // The extension substream may be in the next PES packet: wait for it, unless there is no more data
                    complete = inputEnded && end <= len
                    break
                }
                if (u32(end) != EXSS_SYNC) break
                if (end + EXSS_HEADER > len) {
                    complete = inputEnded
                    break
                }
                val size = extensionSize(end)
                if (size <= 0) break
                if (end + size > len) {
                    complete = false
                    break
                }
                end += size
            }
            if (!complete) break
            if (format == null) format = DtsUtil.parseDtsFormat(header, formatId, language, 0, MimeTypes.VIDEO_MP2T, null).also { out.format(it) }
            if (auTime != C.TIME_UNSET) {
                sample(auTime, C.BUFFER_FLAG_KEY_FRAME, pos, end - pos)
                val rate = format!!.sampleRate
                nextTime = auTime + if (rate > 0) Util.sampleCountToDurationUs(DtsUtil.parseDtsAudioSampleCount(header).toLong(), rate) else 0
            }
            pos = end
            timed = false
        }
        return pos
    }

    /** Size of an extension substream from its header, 0 if it makes no sense. */
    private fun extensionSize(at: Int): Int {
        val bits = ParsableBitArray(buf.copyOfRange(at, at + EXSS_HEADER))
        bits.skipBits(32 + 8 + 2) // sync, user defined bits, substream index
        val wide = bits.readBit()
        bits.skipBits(if (wide) 12 else 8) // header size
        val size = bits.readBits(if (wide) 20 else 16) + 1
        return if (size in 16..MAX_EXTENSION) size else 0
    }

    private companion object {
        const val CORE_HEADER = 18
        const val MIN_CORE = 96
        const val MAX_CORE = 16384
        const val MAX_EXTENSION = 1 shl 20
        const val EXSS_SYNC = 0x64582025
        const val EXSS_HEADER = 10
    }
}

/**
 * TrueHD with its AC-3 core interleaved in the same PID. TrueHD goes out like the Matroska extractor does it:
 * chunks of 16 access units starting at a major sync. The AC-3 frames go to a second track.
 */
@UnstableApi
private class TrueHdReader(language: String?, private val roleFlags: Int) : BufferedReader(language) {
    override val trackType = C.TRACK_TYPE_AUDIO
    private val core = Ac3Reader(language, roleFlags, MimeTypes.VIDEO_MP2T)
    private var format: Format? = null
    private var found = false
    private var rate = 0
    private var auSamples = 0L
    private var anchorUs = C.TIME_UNSET
    private var anchorAus = 0L
    private var coreNext = C.TIME_UNSET
    private val chunk = ByteArray(Ac3Util.TRUEHD_RECHUNK_SAMPLE_COUNT * MAX_UNIT)
    private var chunkSize = 0
    private var chunkCount = 0
    private var chunkTime = C.TIME_UNSET

    override fun opened(extractorOutput: ExtractorOutput, idGenerator: TrackIdGenerator) {
        var coreOut: TrackOutput? = null
        val coreOutput = object : ExtractorOutput by extractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = extractorOutput.track(id, type).also { coreOut = it }
        }
        core.createTracks(coreOutput, TrackIdGenerator(idGenerator.trackId + PID_SPACE, PID_SPACE))
        // The player waits for a format of every track, and a stream may have no core at all: promise a plain one
        coreOut?.format(
            Format.Builder().setId("$formatId/ac3").setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(MimeTypes.AUDIO_AC3)
                .setChannelCount(6).setSampleRate(48000).setLanguage(language).setRoleFlags(roleFlags).build()
        )
    }

    override fun reset() {
        found = false
        anchorUs = C.TIME_UNSET
        coreNext = C.TIME_UNSET
        chunkSize = 0
        chunkCount = 0
        core.seek()
    }

    override fun parse(pesEnded: Boolean, inputEnded: Boolean): Int {
        var pos = 0
        while (len - pos >= 6) {
            if (u16(pos) == AC3_SYNC) {
                val size = Ac3Util.parseAc3SyncframeSize(buf.copyOfRange(pos, pos + 6))
                if (size > 0) {
                    if (pos + size > len) break
                    val time = takePts(pos, 1).let { if (it != C.TIME_UNSET) it else coreNext }
                    if (time != C.TIME_UNSET) {
                        core.packetStarted(time, 0)
                        core.consume(ParsableByteArray(buf.copyOfRange(pos, pos + size)))
                        coreNext = time + AC3_FRAME_SAMPLES * 1_000_000L / AC3_RATES[(buf[pos + 4].toInt() and 0xFF) shr 6].coerceAtLeast(1)
                    }
                    pos += size
                    continue
                }
            }
            val size = (u16(pos) and 0x0FFF) * 2
            if (size < 8) {
                pos++
                continue
            }
            if (pos + size > len) break
            if (size >= 16 && u32(pos + 4) and -2 == MAJOR_SYNC) readMajorSync(pos)
            if (found) {
                // Counted from the last time stamp, so that the rounding of 833.33 us does not add up
                takePts(pos).let { if (it != C.TIME_UNSET) { anchorUs = it; anchorAus = 0 } }
                if (anchorUs != C.TIME_UNSET) {
                    if (chunkCount == 0) chunkTime = anchorUs + anchorAus * auSamples * 1_000_000 / rate
                    anchorAus++
                    System.arraycopy(buf, pos, chunk, chunkSize, size)
                    chunkSize += size
                    if (++chunkCount == Ac3Util.TRUEHD_RECHUNK_SAMPLE_COUNT) flush()
                }
            }
            pos += size
        }
        if (inputEnded) flush()
        return pos
    }

    private fun flush() {
        if (chunkCount > 0) sample(chunk, chunkTime, C.BUFFER_FLAG_KEY_FRAME, 0, chunkSize)
        chunkSize = 0
        chunkCount = 0
    }

    private fun readMajorSync(at: Int) {
        val bits = ParsableBitArray(buf.copyOfRange(at + 8, at + 14))
        val rateBits = bits.readBits(4)
        // 6-ch and 8-ch multichannel types, reserved, 2-ch and 6-ch channel modifiers
        bits.skipBits(1 + 1 + 2 + 2 + 2)
        val presentation6 = bits.readBits(5)
        bits.skipBits(2) // 8-ch channel modifier
        val presentation8 = bits.readBits(13)
        val newRate = (if (rateBits and 8 != 0) 44100 else 48000) shl (rateBits and 7)
        val channels = if (presentation8 != 0) {
            (0 until 13).filter { presentation8 shr it and 1 != 0 }.sumOf { THD_CHANNELS[it] }
        } else MLP_CHANNELS.getOrElse(presentation6) { 2 }
        found = true
        rate = newRate
        auSamples = 40L shl (rateBits and 7)
        if (format?.let { it.channelCount != channels || it.sampleRate != rate } != false) {
            flush()
            format = Format.Builder().setId(formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(MimeTypes.AUDIO_TRUEHD)
                .setChannelCount(channels).setSampleRate(rate).setLanguage(language).setRoleFlags(roleFlags).build().also { out.format(it) }
        }
    }

    private companion object {
        const val AC3_SYNC = 0x0B77
        const val MAJOR_SYNC = 0xF8726FBA.toInt()
        const val MAX_UNIT = 8192
        const val PID_SPACE = 0x2000
        const val AC3_FRAME_SAMPLES = 1536
        val AC3_RATES = intArrayOf(48000, 44100, 32000, 0)

        // Channels of each bit of the 13-bit presentation mask; channels of the 6-channel presentation codes
        val THD_CHANNELS = intArrayOf(2, 1, 1, 2, 2, 2, 2, 1, 1, 2, 2, 1, 1)
        val MLP_CHANNELS = intArrayOf(1, 2, 3, 4, 3, 4, 5, 3, 4, 5, 4, 5, 6, 4, 5, 4, 5, 6, 5, 5, 6)
    }
}

/**
 * PGS subtitles: all segments of a display set, up to and including the END segment, are one sample, without
 * any container header. That is the layout of the Matroska track and what Media3's PgsParser reads.
 */
@UnstableApi
private class PgsReader(language: String?) : BufferedReader(language) {
    override val trackType = C.TRACK_TYPE_TEXT
    private var timed = false
    private var setTime = C.TIME_UNSET

    override fun opened(extractorOutput: ExtractorOutput, idGenerator: TrackIdGenerator) {
        out.format(
            Format.Builder().setId(formatId).setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(MimeTypes.APPLICATION_PGS)
                .setLanguage(language).build()
        )
    }

    override fun reset() {
        timed = false
    }

    override fun parse(pesEnded: Boolean, inputEnded: Boolean): Int {
        var start = 0
        var pos = 0
        while (len - pos >= 3) {
            val type = buf[pos].toInt() and 0xFF
            if (type !in 0x14..0x17 && type != 0x80) { // not a segment start: skip to one
                pos++
                if (pos > start && !timed) start = pos
                continue
            }
            if (!timed) {
                setTime = takePts(start)
                timed = true
            }
            val end = pos + 3 + u16(pos + 1)
            if (end > len) break
            pos = end
            if (type == 0x80) {
                if (setTime != C.TIME_UNSET) sample(setTime, C.BUFFER_FLAG_KEY_FRAME, start, pos - start)
                start = pos
                timed = false
            }
        }
        return start
    }
}
