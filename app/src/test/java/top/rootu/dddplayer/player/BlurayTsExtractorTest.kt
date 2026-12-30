package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import top.rootu.dddplayer.disc.DiscTrack
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * Reference numbers (counts, sizes, keyframes) are from ffprobe on the same files. Sample times are compared as
 * differences, because Media3 starts the timeline at the first timestamp it sees.
 *
 * Fixtures in resources/bluray: `mix.m2ts` is made with ffmpeg from test signals (lavfi testsrc and sine, 160x90 H.264,
 * AC-3, 5.1 `pcm_bluray`, TrueHD, E-AC-3, DTS) with `-f mpegts -mpegts_m2ts_mode 1`, which gives the HDMV stream types.
 * `pgs.m2ts` is cut from the Blu-ray of Sintel (Blender Foundation, CC BY 3.0): PAT, PMT, PCR-only packets and the first
 * 12 PES packets of three subtitle streams (PIDs 0x1200, 0x1201, 0x1208).
 */
@RunWith(RobolectricTestRunner::class)
class BlurayTsExtractorTest {

    private class Track(val id: Int, val type: Int) {
        var format: Format? = null
        val times = ArrayList<Long>()
        val sizes = ArrayList<Int>()
        val flags = ArrayList<Int>()
        val data = ArrayList<ByteArray>()
        val bytes get() = sizes.sumOf { it.toLong() }
        val keys get() = flags.count { it and C.BUFFER_FLAG_KEY_FRAME != 0 }
        override fun toString() = "id=0x${id.toString(16)} ${format?.sampleMimeType} ${format?.language} ${format?.width}x${format?.height} ${format?.channelCount}ch ${format?.sampleRate}Hz par=${format?.pixelWidthHeightRatio} fps=${format?.frameRate} n=${times.size} bytes=$bytes keys=$keys " +
            "first=${times.firstOrNull()} last=${times.lastOrNull()}"
    }

    private class Output(private val keep: Boolean = false) : ExtractorOutput {
        val tracks = LinkedHashMap<Int, Track>()
        var map: SeekMap? = null

        override fun track(id: Int, type: Int): TrackOutput {
            val track = tracks.getOrPut(id) { Track(id, type) }
            val pending = ByteArrayOutputStream()
            return object : TrackOutput {
                override fun format(format: Format) {
                    track.format = format
                }

                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                    val buffer = ByteArray(length)
                    val read = input.read(buffer, 0, length)
                    if (read > 0) pending.write(buffer, 0, read)
                    return read
                }

                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                    pending.write(data.data, data.position, length)
                    data.skipBytes(length)
                }

                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                    val all = pending.toByteArray()
                    assertTrue("sample data of the track: $size + $offset > ${all.size}", size + offset <= all.size)
                    pending.reset()
                    pending.write(all, all.size - offset, offset)
                    track.times += timeUs
                    track.sizes += size
                    track.flags += flags
                    if (keep) track.data += all.copyOfRange(all.size - offset - size, all.size - offset)
                }
            }
        }

        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) {
            map = seekMap
        }
    }

    private class Source(val length: Long, val read: (Long, ByteArray, Int, Int) -> Int) {
        fun input(from: Long): DefaultExtractorInput {
            var position = from
            val reader = DataReader { target, offset, count ->
                if (position >= length) return@DataReader C.RESULT_END_OF_INPUT
                val n = read(position, target, offset, minOf(count.toLong(), length - position).toInt())
                position += n
                n
            }
            return DefaultExtractorInput(reader, from, length)
        }
    }

    private fun source(bytes: ByteArray) = Source(bytes.size.toLong()) { at, target, offset, n ->
        System.arraycopy(bytes, at.toInt(), target, offset, n)
        n
    }

    private fun source(file: RandomAccessFile) = Source(file.length()) { at, target, offset, n ->
        file.seek(at)
        file.read(target, offset, n)
    }

    private fun fixture(name: String) = javaClass.getResourceAsStream("/bluray/$name")!!.use { it.readBytes() }

    // The flags of PlayerManager. Its FLAG_DETECT_ACCESS_UNITS is left out: on streams with access unit delimiters, which
    // every disc has, Media3 cuts each frame in two samples with one time stamp (the stock extractor does it on 188 byte
    // files too, see the test below), and the counts would not be those of ffprobe
    private fun tsFlags(detectAccessUnits: Boolean = false) = DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM or
        (if (detectAccessUnits) DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS else 0)

    private fun extractor(
        tracks: List<DiscTrack> = emptyList(),
        parsers: SubtitleParser.Factory = SubtitleParser.Factory.UNSUPPORTED,
        flags: Int = tsFlags()
    ) = BlurayTsExtractor(parsers, flags, 5000 * TsExtractor.TS_PACKET_SIZE, tracks)

    /** Sniffs, then reads the source to its end (following seeks). [seekTo] is read from after a seek instead. */
    private fun Extractor.readAll(source: Source, output: Output, from: Long = 0, sniff: Boolean = true, maxReads: Long = 50_000_000) {
        val holder = PositionHolder()
        var input = source.input(from)
        if (sniff) assertTrue("sniff", sniff(input))
        init(output)
        var reads = 0L
        while (reads++ < maxReads) {
            when (read(input, holder)) {
                Extractor.RESULT_SEEK -> input = source.input(holder.position)
                Extractor.RESULT_END_OF_INPUT -> return
            }
        }
        throw AssertionError("endless loop")
    }

    private fun run(
        source: Source, tracks: List<DiscTrack> = emptyList(), keep: Boolean = false,
        parsers: SubtitleParser.Factory = SubtitleParser.Factory.UNSUPPORTED, flags: Int = tsFlags()
    ) = Output(keep).also { extractor(tracks, parsers, flags).readAll(source, it) }

    private val mix get() = fixture("mix.m2ts")

    private fun Output.byMime(mime: String) = tracks.values.filter { it.format?.sampleMimeType == mime }

    // Counts and bytes are those of ffprobe (see the ffprobe numbers in the comments)
    @Test
    fun `tracks of a generated disc stream`() {
        val out = run(source(mix), listOf(DiscTrack(0x1101, "ita")), keep = true)

        // ffprobe: 36 frames, 3 keyframes, 6209 bytes
        val video = out.tracks.getValue(0x1011)
        assertEquals(MimeTypes.VIDEO_H264, video.format!!.sampleMimeType)
        assertEquals(36, video.times.size)
        assertEquals(3, video.keys)
        assertEquals(160, video.format!!.width)
        // ffprobe: 47 frames, 18048 bytes
        val ac3 = out.tracks.getValue(0x1100)
        assertEquals(MimeTypes.AUDIO_AC3, ac3.format!!.sampleMimeType)
        assertEquals(47, ac3.times.size)
        assertEquals(18048L, ac3.bytes)
        assertEquals("en", ac3.format!!.language)
        // ffprobe: 47 frames, 12032 bytes
        val eac3 = out.tracks.getValue(0x1103)
        assertEquals(MimeTypes.AUDIO_E_AC3, eac3.format!!.sampleMimeType)
        assertEquals(47, eac3.times.size)
        assertEquals(12032L, eac3.bytes)
        // ffprobe: 38 frames, 38912 bytes: the core of every access unit
        val dts = out.tracks.getValue(0x1104)
        assertEquals(MimeTypes.AUDIO_DTS, dts.format!!.sampleMimeType)
        assertEquals(38, dts.times.size)
        assertEquals(38912L, dts.bytes)
        assertEquals("es", dts.format!!.language)
        // ffprobe: 600 access units (every 16th is a major sync), 17672 bytes; chunks of 16 give 38
        val thd = out.tracks.getValue(0x1102)
        assertEquals(MimeTypes.AUDIO_TRUEHD, thd.format!!.sampleMimeType)
        assertEquals(2, thd.format!!.channelCount)
        assertEquals(48000, thd.format!!.sampleRate)
        assertEquals(38, thd.times.size)
        assertEquals(17672L, thd.bytes)
        assertEquals("de", thd.format!!.language)
        // The AC-3 core track exists for the player's sake even if this stream has no AC-3 frames in it
        assertEquals(MimeTypes.AUDIO_AC3, out.tracks.getValue(0x1102 + 0x2000).format!!.sampleMimeType)
        // The language of the disc wins over the PMT (fre)
        assertEquals("it", out.tracks.getValue(0x1101).format!!.language)
    }

    @Test
    fun `lpcm is little endian pcm with the player's channel order`() {
        val pcm = run(source(mix), keep = true).tracks.getValue(0x1101)
        val format = pcm.format!!
        assertEquals(MimeTypes.AUDIO_RAW, format.sampleMimeType)
        assertEquals(C.ENCODING_PCM_16BIT, format.pcmEncoding)
        assertEquals(6, format.channelCount)
        assertEquals(48000, format.sampleRate)
        // ffprobe: 10 PES packets of 2884 bytes, 4 of them the header
        assertEquals(10, pcm.times.size)
        assertEquals(28800L, pcm.bytes)
        // The source had gains 1, 0.5, 0.25, 0.1, 0.7, 0.3 on L R C LFE Ls Rs
        val peaks = IntArray(6)
        pcm.data.forEach { sample ->
            for (i in 0 until sample.size / 2) {
                val v = (sample[2 * i].toInt() and 0xFF) or (sample[2 * i + 1].toInt() shl 8)
                peaks[i % 6] = maxOf(peaks[i % 6], abs(v))
            }
        }
        val gains = doubleArrayOf(1.0, 0.5, 0.25, 0.1, 0.7, 0.3)
        gains.indices.forEach { c -> assertEquals("channel $c", gains[c], peaks[c].toDouble() / peaks[0], 0.03) }
        // 240 frames of 5 ms
        assertEquals(5_000L, pcm.times[1] - pcm.times[0])
    }

    @Test
    fun `sample times follow ffprobe`() {
        val out = run(source(mix))
        // Media3 starts its timeline by itself, so only the differences are compared.
        // ffprobe: AC-3 first at 1.478000 and last at 2.950000, video first at 1.483333, TrueHD first at 1.483333
        val ac3 = out.tracks.getValue(0x1100)
        assertEquals(1_472_000L, ac3.times.last() - ac3.times.first(), 1.0)
        assertEquals(5_333L, out.tracks.getValue(0x1011).times.min() - ac3.times.first(), 2.0)
        // ffprobe: the access units of TrueHD are 0.8333 ms apart
        val thd = out.tracks.getValue(0x1102)
        assertEquals(5_333L, thd.times.first() - ac3.times.first(), 2.0)
        assertEquals(13_333L, thd.times[1] - thd.times[0], 2.0)
    }

    @Test
    fun `streams of the stock readers equal those of the stock extractor on 188 byte packets`() {
        val plain = ByteArrayOutputStream().also { o -> for (i in 0 until mix.size / 192) o.write(mix, i * 192 + 4, 188) }.toByteArray()
        val stock = Output()
        TsExtractor(TsExtractor.MODE_SINGLE_PMT, 0, SubtitleParser.Factory.UNSUPPORTED, androidx.media3.common.util.TimestampAdjuster(0), DefaultTsPayloadReaderFactory(tsFlags(true)), 5000 * 188)
            .readAll(source(plain), stock)
        val mine = run(source(mix), flags = tsFlags(true))
        // The video is cut in two samples per frame by Media3, as in the stock extractor
        for (pid in listOf(0x1011, 0x1100)) {
            val a = stock.tracks.getValue(pid)
            val b = mine.tracks.getValue(pid)
            assertEquals("times of $pid", a.times, b.times)
            assertEquals("sizes of $pid", a.sizes, b.sizes)
            assertEquals("flags of $pid", a.flags, b.flags)
        }
        assertEquals(stock.map!!.durationUs, mine.map!!.durationUs)
    }

    private fun assertEquals(expected: Long, actual: Long, delta: Double) = assertEquals(expected.toDouble(), actual.toDouble(), delta)

    @Test
    fun `duration and seeking work in file positions`() {
        for (prefix in listOf(0, 7)) {
            val bytes = ByteArray(prefix) { 0x11 } + mix
            val source = source(bytes)
            val out = Output()
            val extractor = extractor()
            extractor.readAll(source, out)
            val map = out.map!!
            assertTrue(map.isSeekable)
            // ffprobe: 1.505333 s
            assertEquals(1_505_333.0, map.durationUs.toDouble(), 100_000.0)

            val point = map.getSeekPoints(1_000_000).first
            assertTrue("a position of the file, not of the 188 byte space: ${point.position}", point.position in prefix.toLong() until bytes.size.toLong())
            val full = out.tracks.getValue(0x1100).times.size
            val after = Output()
            val second = extractor()
            // A new extractor like a new period: it must find the packets by itself
            second.readAll(source, after, from = 0, maxReads = 5_000_000)
            assertEquals(full, after.tracks.getValue(0x1100).times.size)

            val before = out.tracks.getValue(0x1100).times.size
            extractor.seek(point.position, point.timeUs)
            val holder = PositionHolder()
            var input = source.input(point.position)
            while (true) {
                val result = extractor.read(input, holder)
                if (result == Extractor.RESULT_SEEK) input = source.input(holder.position)
                if (result == Extractor.RESULT_END_OF_INPUT) break
            }
            // The tracks stay those of the first init: the new samples are added to them
            val ac3 = out.tracks.getValue(0x1100).times.drop(before)
            assertTrue("something was read after the seek", ac3.isNotEmpty())
            assertTrue("and less than everything", ac3.size < full)
            // The first sample after the seek is not later than the target
            assertTrue("${ac3.first()}", ac3.first() <= 1_000_000)
            assertTrue("${ac3.first()}", ac3.first() > 400_000)
            assertEquals(out.tracks.getValue(0x1100).times[before - 1], ac3.last())
        }
    }

    @Test
    fun `plain transport streams are not claimed`() {
        val plain = ByteArrayOutputStream().also { o -> for (i in 0 until mix.size / 192) o.write(mix, i * 192 + 4, 188) }.toByteArray()
        val input = source(plain).input(0)
        assertTrue(TsExtractor(SubtitleParser.Factory.UNSUPPORTED).sniff(input))
        input.resetPeekPosition()
        assertFalse(extractor().sniff(input))
        assertFalse(extractor().sniff(source(ByteArray(5000)).input(0)))
    }

    @Test
    fun `broken input does not crash or hang`() {
        for (seed in 0 until 60L) {
            val random = java.util.Random(seed)
            for (name in listOf("mix.m2ts", "pgs.m2ts")) {
                val bytes = fixture(name)
                // Garbage inside the stream: wrong headers, lost packets, a cut in the middle of a packet
                repeat(100 + random.nextInt(900)) { bytes[random.nextInt(bytes.size - 400) + 400] = random.nextInt().toByte() }
                repeat(random.nextInt(40)) { i -> val at = (random.nextInt(bytes.size / 192 - 1) + 1) * 192; bytes[at + 4] = if (i % 2 == 0) 0 else 0x47 }
                val data = if (seed % 3 == 0L) bytes.copyOf(bytes.size - random.nextInt(5000)) else bytes
                try {
                    Output(keep = true).also { extractor().readAll(source(data), it, sniff = false, maxReads = 2_000_000) }
                } catch (e: java.io.IOException) {
                    // an error of the format is fine, an endless loop or a crash is not
                } catch (e: androidx.media3.common.ParserException) {
                }
            }
        }
    }

    @Test
    fun `pgs display sets are one sample each`() {
        val bytes = fixture("pgs.m2ts")
        val raw = run(source(bytes), listOf(DiscTrack(0x1201, "deu")), keep = true)
        // ffprobe: 13 PES packets per stream, each of them one segment; 3 display sets end with an END segment
        for (pid in listOf(0x1200, 0x1201, 0x1208)) {
            val track = raw.tracks.getValue(pid)
            assertEquals(MimeTypes.APPLICATION_PGS, track.format!!.sampleMimeType)
            assertEquals("$pid", if (pid == 0x1208) 2 else 3, track.times.size)
            track.data.forEach { sample ->
                // Segments without any header of the container, the last one is END with an empty body
                assertEquals(0x16, sample[0].toInt())
                assertEquals(listOf(0x80, 0, 0), sample.takeLast(3).map { it.toInt() and 0xFF })
            }
        }
        assertEquals("de", raw.tracks.getValue(0x1201).format!!.language)
        assertEquals("ru", raw.tracks.getValue(0x1208).format!!.language)
        assertEquals("de", raw.tracks.getValue(0x1200).format!!.language)
        // ffprobe: 46359 and 27164 bytes in 13 and 13 PES packets; the stream 0x1208 has 12 and its third display set is cut
        // before the END segment, so it gives 2 samples out of 34500 bytes
        assertEquals(46359L, raw.tracks.getValue(0x1200).bytes)
        assertEquals(27164L, raw.tracks.getValue(0x1201).bytes)
        assertTrue(raw.tracks.getValue(0x1208).bytes < 34500L)

        // Through the parser factory like any other subtitles: cues, not raw segments
        val cues = run(source(bytes), parsers = DefaultSubtitleParserFactory())
        val track = cues.tracks.getValue(0x1201)
        assertEquals(MimeTypes.APPLICATION_MEDIA3_CUES, track.format!!.sampleMimeType)
        assertEquals(MimeTypes.APPLICATION_PGS, track.format!!.codecs)
        assertEquals(3, track.times.size)
        assertEquals(raw.tracks.getValue(0x1201).times, track.times)
    }

    // The files below are not in the repository (some of them are films): the tests run only where the folders exist.
    // The numbers are ffprobe's on the same files. The samples are cut at their ends, so ffprobe counts the broken last
    // frame of a stream and this extractor does not: those streams have one frame less, noted as "cut" below.

    private val samples = "C:/Users/ban/Developer/disc-samples"
    private val extracted = System.getProperty("bluray.extracted") ?: "C:/Users/ban/tmp-bd"

    private fun sample(path: String, tracks: List<DiscTrack> = emptyList(), block: Output.() -> Unit) {
        val file = File(path)
        assumeTrue("no $path", file.isFile)
        RandomAccessFile(file, "r").use { Output().also { out -> extractor(tracks).readAll(source(it), out) }.block() }
    }

    private fun Output.expect(pid: Int, mime: String, count: Int, bytes: Long, keys: Int = count) {
        val t = tracks.getValue(pid)
        assertEquals("mime of 0x${pid.toString(16)}", mime, t.format!!.sampleMimeType)
        assertEquals("count of 0x${pid.toString(16)}", count, t.times.size)
        assertEquals("bytes of 0x${pid.toString(16)}", bytes, t.bytes)
        assertEquals("keys of 0x${pid.toString(16)}", keys, t.keys)
    }

    /** Distance of the first sample of a track from the first sample of the video, in us, rounded to ms. */
    private fun Output.offset(pid: Int) = (tracks.getValue(pid).times.first() - tracks.getValue(0x1011).times.first() + 500) / 1000

    @Test
    fun `sample vc1 and dts-hd`() = sample("$samples/wrong-size-vc1.m2ts") {
        // ffprobe: vc1 169 frames, 5908281 bytes, 9 keyframes; the 720x480 video on 0x1b00 is picture in picture and is left out
        expect(0x1011, MimeTypes.VIDEO_VC1, 169, 5908281, keys = 9)
        val video = tracks.getValue(0x1011).format!!
        assertEquals(1920, video.width)
        assertEquals(1080, video.height)
        assertEquals(23.976f, video.frameRate, 0.001f)
        val header = video.initializationData.single()
        assertEquals(listOf(0, 0, 1, 0x0F), header.take(4).map { it.toInt() })
        // The entry point follows the sequence header
        assertTrue((0 until header.size - 3).any { header[it].toInt() == 0 && header[it + 1].toInt() == 0 && header[it + 2].toInt() == 1 && header[it + 3].toInt() == 0x0E })
        assertFalse(tracks.containsKey(0x1b00))
        // ffprobe: 7.007 s from the first to the last frame
        assertEquals(7_007_000L, tracks.getValue(0x1011).times.max() - tracks.getValue(0x1011).times.min(), 1000.0)
        // ffprobe: 594 + 594 + 212 + 76 frames (cut), 1365311 + 1481987 + 189407 + 154687 bytes: cut frames of 1271, 1271, 351 and 1087 bytes
        expect(0x1100, MimeTypes.AUDIO_DTS, 593, 1364040)
        expect(0x1101, MimeTypes.AUDIO_DTS, 593, 1480716)
        expect(0x1102, MimeTypes.AUDIO_AC3, 211, 189056)
        expect(0x1a00, MimeTypes.AUDIO_DTS_EXPRESS, 75, 153600)
        assertEquals(6, tracks.getValue(0x1100).format!!.channelCount)
        // ffprobe: 91 PES packets of 478994 bytes on 0x1202: 19 display sets
        expect(0x1202, MimeTypes.APPLICATION_PGS, 19, 478994)
        assertEquals(0, tracks.getValue(0x1200).times.size)
        assertEquals(7_019_923.0, map!!.durationUs.toDouble(), 100_000.0)
    }

    @Test
    fun `sample dts starts later than ac3`() = sample("$samples/dts-starts-later-than-ac3.m2ts") {
        // ffprobe: h264 1856 frames, 68779118 bytes, 78 keyframes
        expect(0x1011, MimeTypes.VIDEO_H264, 1856, 68779118, keys = 78)
        // ffprobe: dts 2961 frames (cut), 6659187 bytes; ac3 2412 (cut), 1852183 bytes
        expect(0x1100, MimeTypes.AUDIO_DTS, 2960, 6657916)
        expect(0x1101, MimeTypes.AUDIO_AC3, 2411, 1851648)
        // ffprobe: 8 PES packets on each of the two subtitles
        expect(0x1200, MimeTypes.APPLICATION_PGS, 2, 19186)
        expect(0x1201, MimeTypes.APPLICATION_PGS, 2, 16121)
        // ffprobe: the first DTS frame is 45.041667 s after the first video frame, the first subtitle 23.375 s
        assertEquals(45_042L, offset(0x1100), 1.0)
        assertEquals(23_375L, offset(0x1200), 1.0)
        assertEquals(77_333_333.0, map!!.durationUs.toDouble(), 100_000.0)
    }

    @Test
    fun `sample dts that is not a valid frame`() = sample("$samples/sample-dts-not-valid-dca-frame.m2ts") {
        // ffprobe: h264 1273 frames, 71961783 bytes, 55 keyframes; picture in picture 0x1b00 is left out
        expect(0x1011, MimeTypes.VIDEO_H264, 1273, 71961783, keys = 55)
        // ffprobe: dts 4908 frames (cut), 18006787 bytes; 3 x ac3 1640 (cut), 2937439 bytes; DTS Express 618 frames, 632832 bytes
        expect(0x1100, MimeTypes.AUDIO_DTS, 4907, 18004780)
        listOf(0x1101, 0x1102, 0x1103).forEach { expect(it, MimeTypes.AUDIO_AC3, 1639, 2937088) }
        expect(0x1a00, MimeTypes.AUDIO_DTS_EXPRESS, 618, 632832)
        assertFalse(tracks.containsKey(0x1b00))
        // ffprobe: 29 PES packets, 137563 bytes on 0x1200 (7 display sets), 21 and 58353 on 0x1204 (5)
        expect(0x1200, MimeTypes.APPLICATION_PGS, 7, 137563)
        expect(0x1204, MimeTypes.APPLICATION_PGS, 5, 58353)
        assertEquals(53_178_111.0, map!!.durationUs.toDouble(), 200_000.0)
    }

    @Test
    fun `sample sintel head`() = sample("$extracted/sintel-head.m2ts") {
        // ffprobe: h264 1611 frames, 137540640 bytes (the first 150 MB of the disc); ours has 74 keyframes where ffprobe has 73
        // (it takes the non-IDR keyframes of Media3's flag as well); ac3 2094 frames, 5360640 bytes
        assertEquals(1611, tracks.getValue(0x1011).times.size)
        assertEquals(1920, tracks.getValue(0x1011).format!!.width)
        expect(0x1100, MimeTypes.AUDIO_AC3, 2094, 5360640)
        // The language comes from the PMT of the disc
        assertEquals(listOf("en"), listOf(tracks.getValue(0x1100).format!!.language))
        assertEquals("de", tracks.getValue(0x1200).format!!.language)
        assertEquals(67_083_333.0, map!!.durationUs.toDouble(), 100_000.0)
    }

    private val shrek = "$samples/shrek/BDMV/STREAM/00800.m2ts"

    @Test
    fun `sample shrek has truehd with ac3 core in one pid`() = sample(shrek, listOf(DiscTrack(0x1100, "eng"), DiscTrack(0x1101, "fra"))) {
        // ffprobe: h264 2117 frames, 321796168 bytes, 89 keyframes
        expect(0x1011, MimeTypes.VIDEO_H264, 2117, 321796168, keys = 89)
        // ffprobe: truehd 105101 access units in 30149368 bytes: the same bytes in chunks of 16 units
        val thd = tracks.getValue(0x1100)
        assertEquals(MimeTypes.AUDIO_TRUEHD, thd.format!!.sampleMimeType)
        assertEquals(8, thd.format!!.channelCount)
        assertEquals(48000, thd.format!!.sampleRate)
        assertEquals("en", thd.format!!.language)
        assertEquals((105101 + 15) / 16, thd.times.size)
        assertEquals(30149368L, thd.bytes)
        // Every chunk starts at a major sync word, so is a place to start from
        thd.times.zipWithNext().forEach { (a, b) -> assertTrue("$a $b", b - a in 12_000L..40_000L) }
        // ffprobe: the first truehd unit and the first video frame have the same time
        assertEquals(0L, offset(0x1100))
        // The core is a normal AC-3 track of the same stream: 2737 frames of 2560 bytes (ffprobe: 2738, the last one cut)
        val core = tracks.getValue(0x1100 + 0x2000)
        assertEquals(MimeTypes.AUDIO_AC3, core.format!!.sampleMimeType)
        assertEquals(2737, core.times.size)
        assertEquals(2737L * 2560, core.bytes)
        assertEquals("en", core.format!!.language)
        assertEquals(32_000L, core.times[1] - core.times[0])
        // The 5 AC-3 5.1 tracks
        (0x1101..0x1104).forEach { expect(it, MimeTypes.AUDIO_AC3, 2737, 2737L * 2560) }
        assertEquals("fr", tracks.getValue(0x1101).format!!.language)
        // ffprobe: 80 PES packets of 286611 bytes on 0x1200 and 243001 on 0x1201: 20 display sets each, the first at 60.449411
        expect(0x1200, MimeTypes.APPLICATION_PGS, 20, 286611)
        expect(0x1201, MimeTypes.APPLICATION_PGS, 20, 243001)
        expect(0x1202, MimeTypes.APPLICATION_PGS, 20, 278732)
        assertEquals(48_799L, offset(0x1200), 1.0)
        assertEquals(88_254_822.0, map!!.durationUs.toDouble(), 100_000.0)
    }

    @Test
    fun `sample shrek seeks in the middle`() {
        val file = File(shrek)
        assumeTrue("no $shrek", file.isFile)
        RandomAccessFile(file, "r").use { raf ->
            val source = source(raf)
            val out = Output()
            val extractor = extractor()
            extractor.readAll(source, out)
            val point = out.map!!.getSeekPoints(60_000_000).first
            val before = out.tracks.mapValues { it.value.times.size }
            extractor.seek(point.position, point.timeUs)
            val holder = PositionHolder()
            var input = source.input(point.position)
            while (true) {
                val result = extractor.read(input, holder)
                if (result == Extractor.RESULT_SEEK) input = source.input(holder.position)
                if (result == Extractor.RESULT_END_OF_INPUT) break
            }
            fun after(pid: Int) = out.tracks.getValue(pid).times.drop(before.getValue(pid))
            // The first TrueHD chunk, video frame and AC-3 frame are just before the target, and the last ones are those of the file
            for (pid in listOf(0x1100, 0x1011, 0x1101, 0x1100 + 0x2000)) {
                val times = after(pid)
                assertTrue("0x${pid.toString(16)} read after the seek", times.isNotEmpty())
                assertEquals("0x${pid.toString(16)}", 60_000_000.0, times.first().toDouble(), 1_500_000.0)
                assertEquals("0x${pid.toString(16)}", out.tracks.getValue(pid).times[before.getValue(pid) - 1], times.last())
            }
            // Where the first TrueHD chunk begins is a major sync
            assertTrue(after(0x1100).size < out.tracks.getValue(0x1100).times.size / 2 + 1000)
        }
    }
}
