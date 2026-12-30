package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueDecoder
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.vobsub.VobsubParser
import androidx.media3.extractor.ts.DvdPsExtractor
import androidx.media3.extractor.ts.PsExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import top.rootu.dddplayer.disc.DiscTrack
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.abs

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class DvdPsExtractorTest {

    // ---- harness ----

    private class Source(val length: Long, val read: (Long, ByteArray, Int, Int) -> Int, private val onClose: () -> Unit = {}) :
        Closeable {
        override fun close() = onClose()
    }

    private fun source(bytes: ByteArray) = Source(bytes.size.toLong(), { pos, buf, off, len ->
        val n = minOf(len.toLong(), bytes.size - pos).toInt()
        System.arraycopy(bytes, pos.toInt(), buf, off, n)
        n
    })

    private fun source(file: File): Source {
        val raf = RandomAccessFile(file, "r")
        return Source(raf.length(), { pos, buf, off, len ->
            raf.seek(pos)
            raf.read(buf, off, len)
        }, { raf.close() })
    }

    private class Rec(val id: Int, val keep: Boolean) : TrackOutput {
        val formats = ArrayList<Format>()
        val times = ArrayList<Long>()
        val flags = ArrayList<Int>()
        val sizes = ArrayList<Int>()
        val blobs = ArrayList<ByteArray>()
        private val pending = ByteArrayOutputStream()

        override fun format(format: Format) {
            formats += format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
            throw UnsupportedOperationException()

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (keep) pending.write(data.data, data.position, length)
            data.skipBytes(length)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            times += timeUs
            this.flags += flags
            sizes += size
            if (keep) {
                val all = pending.toByteArray()
                val end = all.size - offset
                blobs += all.copyOfRange(end - size, end)
                pending.reset()
                pending.write(all, end, offset)
            }
        }

        fun clear() {
            formats.clear(); times.clear(); flags.clear(); sizes.clear(); blobs.clear(); pending.reset()
        }
    }

    private class Out(private val keepAll: Boolean = false) : ExtractorOutput {
        val tracks = LinkedHashMap<Int, Rec>()
        var ended = false
        var map: SeekMap? = null

        override fun track(id: Int, type: Int): TrackOutput =
            tracks.getOrPut(id) { Rec(id, keepAll || type == C.TRACK_TYPE_TEXT) }

        override fun endTracks() {
            ended = true
        }

        override fun seekMap(seekMap: SeekMap) {
            map = seekMap
        }

        operator fun get(id: Int) = tracks[id] ?: throw AssertionError("no track $id in ${tracks.keys}")
    }

    /** Opens the extractor as ExoPlayer does: sniff, init, read to the end (and through seeks). */
    private class Run(val extractor: DvdPsExtractor, val src: Source, val out: Out = Out()) {
        var sniffed = false
        private var input = open(0)

        private fun open(position: Long): DefaultExtractorInput {
            var at = position
            val reader = DataReader { target, offset, count ->
                if (at >= src.length) return@DataReader C.RESULT_END_OF_INPUT
                val n = src.read(at, target, offset, count)
                at += n
                n
            }
            return DefaultExtractorInput(reader, position, src.length)
        }

        fun start(): Run {
            sniffed = extractor.sniff(input)
            input.resetPeekPosition()
            extractor.init(out)
            return this
        }

        fun readToEnd() = readUntil { false }

        fun readUntil(stop: () -> Boolean): Run {
            val holder = PositionHolder()
            var steps = 0
            while (!stop()) {
                check(++steps < 5_000_000) { "no end of input" }
                when (extractor.read(input, holder)) {
                    Extractor.RESULT_SEEK -> input = open(holder.position)
                    Extractor.RESULT_END_OF_INPUT -> return this
                }
            }
            return this
        }

        fun seekTo(timeUs: Long) {
            val position = out.map!!.getSeekPoints(timeUs).first.position
            out.tracks.values.forEach { it.clear() }
            extractor.seek(position, timeUs)
            input = open(position)
        }
    }

    private val tracks3 = listOf(
        DiscTrack(0x80, "en"), DiscTrack(0x81, "ru"), DiscTrack(0xA0, "de"), DiscTrack(0x20, "fr")
    )

    private fun extractor(tracks: List<DiscTrack> = emptyList(), palette: List<Int>? = null) =
        DvdPsExtractor(DefaultSubtitleParserFactory(), tracks, palette)

    private fun fixture(name: String) = DvdPsExtractorTest::class.java.getResourceAsStream("/dvd/$name")!!.use { it.readBytes() }

    // ffprobe of dvd-small.vob: video 50 pictures, AC-3 63 frames each, DTS 94 frames, LPCM 29 packets, 1 SPU.
    // Its first video DTS (0.5 s) is time zero.
    private val small by lazy { fixture("dvd-small.vob") }

    private fun assertTimes(expectedSec: Double, actualUs: Long, toleranceMs: Int = 2) =
        assertEquals(expectedSec, actualUs / 1e6, toleranceMs / 1000.0)

    // ---- sniff ----

    @Test
    fun `DVD is sniffed by its navigation pack and a plain program stream is left to PsExtractor`() {
        assertTrue(Run(extractor(), source(small)).start().sniffed)
        val plain = fixture("plain.mpg")
        assertFalse(Run(extractor(), source(plain)).start().sniffed)
        assertTrue(PsExtractor().sniff(Run(extractor(), source(plain)).input()))
    }

    private fun Run.input() = DefaultExtractorInput({ t, o, c -> src.read(0, t, o, c) }, 0, src.length)

    @Test
    fun `DVD without navigation packs is sniffed by its private stream substreams`() {
        val noNav = sectors(small).filterNot { hasStream(it, 0xBF) }.flatMap { it.asList() }.toByteArray()
        assertTrue(noNav.size < small.size)
        assertTrue(Run(extractor(), source(noNav)).start().sniffed)
    }

    @Test
    fun `MPEG audio and video only is not a DVD`() {
        val sectors = sectors(small).filter { hasStream(it, 0xE0) && !hasStream(it, 0xBD) && !hasStream(it, 0xBF) }
        assertTrue(sectors.size > 5)
        assertFalse(Run(extractor(), source(sectors.flatMap { it.asList() }.toByteArray())).start().sniffed)
    }

    @Test
    fun `garbage and short input are not sniffed`() {
        assertFalse(Run(extractor(), source(ByteArray(10_000) { it.toByte() })).start().sniffed)
        assertFalse(Run(extractor(), source(ByteArray(0))).start().sniffed)
        assertFalse(Run(extractor(), source(small.copyOf(100))).start().sniffed)
    }

    // ---- demux ----

    @Test
    fun `tracks are discovered and every stream is demuxed apart`() {
        val out = Run(extractor(), source(small)).start().readToEnd().out
        assertTrue(out.ended)
        assertEquals(setOf(0xE0, 0x80, 0x81, 0x88, 0xA0, 0x20), out.tracks.keys)

        val video = out[0xE0]
        assertEquals(MimeTypes.VIDEO_MPEG2, video.formats.single().sampleMimeType)
        assertEquals(720, video.formats.single().width)
        assertEquals(576, video.formats.single().height)
        assertEquals(64f / 45f, video.formats.single().pixelWidthHeightRatio, 0.001f)
        assertEquals(50, video.times.size)
        assertTimes(0.04, video.times.first())
        // The frame duration is 40 ms: every time is on the grid
        video.times.forEach { assertEquals(0.0, ((it - 40_000 + 20_000).mod(40_000L) - 20_000).toDouble(), 1_000.0) }
        assertEquals(C.BUFFER_FLAG_KEY_FRAME, video.flags.first())

        for (id in listOf(0x80, 0x81)) {
            val ac3 = out[id]
            assertEquals(MimeTypes.AUDIO_AC3, ac3.formats.single().sampleMimeType)
            assertEquals(63, ac3.times.size)
            assertTimes(0.034667, ac3.times.first())
            assertTimes(2.018667, ac3.times.last())
            assertTrue(ac3.sizes.all { it == 256 })
            // Frames are cut exactly where the packs split them
            assertTrue((1 until 63).all { ac3.times[it] - ac3.times[it - 1] in 31_000..33_000 })
        }
        assertEquals(94, out[0x88].times.size)
        assertEquals(MimeTypes.AUDIO_DTS, out[0x88].formats.first().sampleMimeType)
        assertTimes(0.04, out[0x88].times.first())
        assertTimes(1.032, out[0x88].times.last(), 20)
    }

    @Test
    fun `AC-3 and DTS frames keep their sync words across packs`() {
        val out = Run(extractor(), source(small)).start().readToEnd().out
        val ac3 = Out(keepAll = true)
        Run(extractor(), source(small), ac3).start().readToEnd()
        assertEquals(63, ac3[0x80].blobs.size)
        assertTrue(ac3[0x80].blobs.all { it[0] == 0x0B.toByte() && it[1] == 0x77.toByte() })
        assertTrue(ac3[0x88].blobs.all { it[0] == 0x7F.toByte() && it[1] == 0xFE.toByte() && it[2] == 0x80.toByte() })
        assertEquals(out[0x88].times, ac3[0x88].times)
    }

    @Test
    fun `listed tracks are created at once with their languages and the rest is dropped`() {
        val listed = tracks3 + DiscTrack(0x82, "xx")
        val out = Out()
        val run = Run(extractor(listed - tracks3[1]), source(small), out).start()
        // At the first read, before any data
        run.readUntil { out.ended }
        assertTrue(out.tracks.values.all { it.times.isEmpty() })
        assertEquals(listOf(0xE0, 0x80, 0xA0, 0x20, 0x82), out.tracks.keys.toList())

        run.readToEnd()
        assertEquals("en", out[0x80].formats.last().language)
        assertEquals("de", out[0xA0].formats.last().language)
        assertEquals("fr", out[0x20].formats.last().language)
        // 0x81 and 0x88 are not listed
        assertFalse(0x81 in out.tracks)
        assertFalse(0x88 in out.tracks)
        assertEquals(63, out[0x80].times.size)
        // A listed track with no data still has a format, or the player would wait for it for ever
        assertEquals(MimeTypes.AUDIO_AC3, out[0x82].formats.single().sampleMimeType)
        assertEquals("xx", out[0x82].formats.single().language)
        assertTrue(out[0x82].times.isEmpty())
    }

    @Test
    fun `a listed track whose data comes late gets a guessed format first and the real one with the data`() {
        // Tracks at the end of the fixture start late: move the AC-3 0x81 past 256 KB by prepending video sectors
        val s = sectors(small)
        val video = s.filter { hasStream(it, 0xE0) && !hasStream(it, 0xBD) }
        val late = (video.take(1).let { v -> List(130) { v[0] } } + s).flatMap { it.asList() }.toByteArray()
        val out = Out()
        val run = Run(extractor(listOf(DiscTrack(0x81, "ru"))), source(late), out).start()
        run.readUntil { out.tracks[0x81]?.formats.isNullOrEmpty().not() }
        // Guessed at 256 KB, before the first 0x81 packet
        assertEquals(1, out[0x81].formats.size)
        assertTrue(out[0x81].times.isEmpty())
        run.readToEnd()
        assertEquals(63, out[0x81].times.size)
        assertEquals("ru", out[0x81].formats.last().language)
    }

    @Test
    fun `LPCM 24-bit comes out as little-endian PCM`() {
        val out = Out(keepAll = true).also { Run(extractor(), source(small), it).start().readToEnd() }
        val lpcm = out[0xA0]
        val format = lpcm.formats.single()
        assertEquals(MimeTypes.AUDIO_RAW, format.sampleMimeType)
        assertEquals(C.ENCODING_PCM_24BIT, format.pcmEncoding)
        assertEquals(1, format.channelCount)
        assertEquals(48_000, format.sampleRate)
        assertEquals(29, lpcm.times.size)
        assertTimes(0.04, lpcm.times.first())
        val samples = lpcm.blobs.flatMap { it.asList() }.toByteArray()
        // 0.4 s of a 330 Hz sine at 1/8 of the full scale
        assertEquals(19_200, samples.size / 3)
        val values = IntArray(samples.size / 3) {
            (samples[3 * it].toInt() and 0xFF) or ((samples[3 * it + 1].toInt() and 0xFF) shl 8) or (samples[3 * it + 2].toInt() shl 16)
        }
        assertEquals((1 shl 20).toDouble(), values.max().toDouble(), 100_000.0)
        val crossings = (1 until values.size).count { values[it - 1] < 0 && values[it] >= 0 }
        assertEquals(132.0, crossings.toDouble(), 3.0)
        // The times are continuous: each packet starts where the previous ends
        val ends = (1 until lpcm.times.size).map { lpcm.times[it] - lpcm.times[it - 1] - lpcm.sizes[it - 1] / 3 * 1_000_000L / 48_000 }
        assertTrue(ends.all { abs(it) < 2_000 })
    }

    @Test
    fun `LPCM of 16, 20 and 24 bits is unpacked`() {
        // 2 channels, 1 group = 2 sample frames = 4 samples
        val samples = intArrayOf(0x12345, -0x54321, 0x7FFFF, -0x80000)
        fun block(bits: Int): ByteArray {
            val hi = ByteArrayOutputStream()
            val lo = ByteArrayOutputStream()
            when (bits) {
                16 -> samples.forEach { val v = it shr 4; hi.write(v shr 8); hi.write(v) }
                20 -> {
                    samples.forEach { hi.write(it shr 12); hi.write(it shr 4) }
                    lo.write(((samples[0] and 15) shl 4) or (samples[1] and 15))
                    lo.write(((samples[2] and 15) shl 4) or (samples[3] and 15))
                }
                else -> {
                    samples.forEach { hi.write(it shr 12); hi.write(it shr 4) }
                    samples.forEach { lo.write(it shl 4) }
                }
            }
            return hi.toByteArray() + lo.toByteArray()
        }
        for ((bits, code) in listOf(16 to 0, 20 to 1, 24 to 2)) {
            // 24-bit samples here are the 20-bit ones shifted left by 4
            val vob = pack(0) + pes(0xBD, 90_000, byteArrayOf(0xA0.toByte(), 1, 0, 4, 0, ((code shl 6) or 1).toByte(), 0x80.toByte()) + block(bits))
            val out = Out(keepAll = true).also { Run(extractor(), source(vob.padTo(2048) + navSector()), it).start().readToEnd() }
            val format = out[0xA0].formats.single()
            val bytes = out[0xA0].blobs.single()
            if (bits == 16) {
                assertEquals(C.ENCODING_PCM_16BIT, format.pcmEncoding)
                assertEquals(8, bytes.size)
                val got = IntArray(4) { (bytes[2 * it].toInt() and 0xFF) or (bytes[2 * it + 1].toInt() shl 8) }
                assertEquals(samples.map { it shr 4 }, got.toList())
            } else {
                assertEquals(C.ENCODING_PCM_24BIT, format.pcmEncoding)
                assertEquals(12, bytes.size)
                val got = IntArray(4) {
                    (bytes[3 * it].toInt() and 0xFF) or ((bytes[3 * it + 1].toInt() and 0xFF) shl 8) or (bytes[3 * it + 2].toInt() shl 16)
                }
                // 24-bit input: the low byte is what was written, which is v shl 4
                assertEquals(samples.map { it shl 4 }, got.toList())
            }
            assertEquals(2, format.channelCount)
        }
    }

    // ---- subtitles ----

    private val rawSubtitles = object : SubtitleParser.Factory {
        override fun supportsFormat(format: Format) = false
        override fun getCueReplacementBehavior(format: Format) = Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE
        override fun create(format: Format): SubtitleParser = throw UnsupportedOperationException()
    }

    @Test
    fun `a subpicture is one SPU with the stop marker after it and its bitmap is not empty`() {
        val out = Out()
        Run(DvdPsExtractor(rawSubtitles, emptyList(), null), source(small), out).start().readToEnd()
        val spu = out[0x20]
        val format = spu.formats.single()
        assertEquals(MimeTypes.APPLICATION_VOBSUB, format.sampleMimeType)
        val idx = String(format.initializationData[0])
        assertTrue(idx, idx.contains("size: 720x576"))
        assertTrue(idx, idx.contains("palette: 000000, 111111,"))
        assertEquals(2, spu.times.size)
        // ffprobe: the SPU is at 0.94 s; spumux gave it 1 s on the screen
        assertTimes(0.44, spu.times[0])
        assertTimes(1.44, spu.times[1], 20)
        assertEquals(1, spu.sizes[1])

        val spuBytes = (out.tracks[0x20]!!).let { Out(keepAll = true).also { o -> Run(DvdPsExtractor(rawSubtitles), source(small), o).start().readToEnd() }[0x20].blobs }
        assertEquals(((spuBytes[0][0].toInt() and 0xFF) shl 8) or (spuBytes[0][1].toInt() and 0xFF), spuBytes[0].size)
        val cues = ArrayList<List<androidx.media3.common.text.Cue>>()
        VobsubParser(format.initializationData).parse(spuBytes[0], 0, spuBytes[0].size, SubtitleParser.OutputOptions.allCues()) { cues += it.cues }
        VobsubParser(format.initializationData).parse(spuBytes[1], 0, spuBytes[1].size, SubtitleParser.OutputOptions.allCues()) { cues += it.cues }
        val bitmap = cues[0].single().bitmap!!
        assertTrue(bitmap.width > 50 && bitmap.height > 10)
        val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
        assertTrue("bitmap is empty", pixels.any { it ushr 24 != 0 })
        assertTrue(cues[1].isEmpty())
    }

    @Test
    fun `subpictures go through the subtitle parser factory like in other extractors`() {
        val out = Out()
        Run(extractor(palette = List(16) { 0xFFFFFF }), source(small), out).start().readToEnd()
        val spu = out[0x20]
        assertEquals(MimeTypes.APPLICATION_MEDIA3_CUES, spu.formats.single().sampleMimeType)
        assertEquals(MimeTypes.APPLICATION_VOBSUB, spu.formats.single().codecs)
        assertEquals(2, spu.times.size)
        assertTimes(0.44, spu.times[0])
        val decoded = CueDecoder().decode(spu.times[0], spu.blobs[0], 0, spu.blobs[0].size)
        assertEquals(1, decoded.cues.size)
        assertNotNull(decoded.cues[0].bitmap)
        assertTrue(CueDecoder().decode(spu.times[1], spu.blobs[1], 0, spu.blobs[1].size).cues.isEmpty())
    }

    // ---- seek and duration ----

    @Test
    fun `duration is the length of the stream and seeking lands near the time`() {
        val run = Run(extractor(), source(small)).start().readToEnd()
        val map = run.out.map!!
        assertTrue(map.isSeekable)
        // ffprobe: 1.965 s from the first DTS. The clock of the last pack is a bit later than the last picture
        assertEquals(1.965, map.durationUs / 1e6, 0.4)

        run.seekTo(1_000_000)
        run.readToEnd()
        val out = run.out
        val video = out[0xE0]
        val firstVideo = video.times.first()
        assertTrue("video at $firstVideo", firstVideo in 900_000..1_600_000)
        assertEquals(C.BUFFER_FLAG_KEY_FRAME, video.flags.first())
        for (id in listOf(0x80, 0x81, 0x88, 0xA0)) {
            // At or a little before the time: the player drops what is early, but cannot make up what is missing
            assertTrue("track $id at ${out[id].times.first()}", out[id].times.first() in 300_000..1_200_000)
        }
        // The second half only
        assertTrue("${out[0x80].times.size}", out[0x80].times.size in 25..42)
        assertTimes(2.018667, out[0x80].times.last())
        // Seeking again, back to the start
        run.seekTo(0)
        run.readToEnd()
        assertEquals(63, out[0x80].times.size)
        assertEquals(50, out[0xE0].times.size)
    }

    @Test
    fun `a clock that jumps back in a joined file does not stall the time`() {
        val twice = small + small
        val out = Run(extractor(), source(twice)).start().readToEnd().out
        for (id in listOf(0x80, 0x81, 0x88, 0xA0)) {
            val t = out[id].times
            assertTrue("track $id is not monotonic", (1 until t.size).all { t[it] >= t[it - 1] })
        }
        val ac3 = out[0x80].times
        assertEquals(126, ac3.size)
        // The second copy continues after the first, not before it and not far after
        assertTrue("${ac3[62]} ${ac3[63]}", ac3[63] - ac3[62] in 0..400_000)
        assertEquals(100, out[0xE0].times.size)
        // Video may reorder by the frames of a B-picture group, but never steps back as a whole
        val video = out[0xE0].times
        assertTrue((1 until video.size).all { video[it] > video[it - 1] - 200_000 })
        assertTrue(video.last() > 3_800_000)
    }

    @Test
    fun `scrambled sectors fail with a clear message`() {
        val data = small.copyOf()
        val s = sectors(data)
        // The PES flag byte of the first video packet
        val at = s.indexOfFirst { hasStream(it, 0xE0) }
        val i = pesOffset(data, at * 2048, 0xE0)
        data[i + 6] = (data[i + 6].toInt() or 0x30).toByte()
        try {
            Run(extractor(), source(data)).start().readToEnd()
            fail("must fail")
        } catch (e: ParserException) {
            assertTrue(e.message, e.message!!.contains("CSS"))
        }
    }

    // ---- untrusted input ----

    @Test
    fun `cut and damaged files end without a crash or an endless loop`() {
        val random = java.util.Random(7)
        val cases = ArrayList<ByteArray>()
        for (cut in listOf(1, 100, 2047, 2048, 2049, 5000, 100_001, small.size - 1)) cases += small.copyOf(cut)
        repeat(60) {
            val damaged = small.copyOf()
            repeat(1 + random.nextInt(40)) { damaged[random.nextInt(damaged.size)] = random.nextInt().toByte() }
            cases += damaged
        }
        // Lengths of the PES packets and of the SPU damaged on purpose
        repeat(20) {
            val damaged = small.copyOf()
            repeat(30) { val p = random.nextInt(damaged.size / 2048) * 2048 + 16 + random.nextInt(40); damaged[p] = 0xFF.toByte() }
            cases += damaged
        }
        for ((n, data) in cases.withIndex() + cases.withIndex().map { IndexedValue(it.index + 1000, it.value) }) {
            try {
                val run = Run(extractor(if (n >= 1000) tracks3 else emptyList()), source(data)).start()
                run.readToEnd()
                if (run.out.map?.isSeekable == true) {
                    run.seekTo(500_000)
                    run.readToEnd()
                }
            } catch (e: IOException) {
                // A clear error is fine: ParserException or the end of a cut packet
            } catch (e: RuntimeException) {
                throw AssertionError("case $n: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }

    // ---- samples on the disk: counts are those of ffprobe on the same file ----

    private val samples = File("C:/Users/ban/Developer/disc-samples")
    private val iso = File("C:/Users/ban/AppData/Local/Temp/dvdiso")

    private fun big(file: File, tracks: List<DiscTrack>, block: (Out, Run) -> Unit) {
        assumeTrue("no $file", file.exists())
        // Raw SPUs: one sample each (and a marker of 1 byte after it)
        source(file).use { src ->
            Run(DvdPsExtractor(rawSubtitles, tracks), src).start().also { it.readToEnd() }.let {
                println("TABLE ${file.name} duration=${it.out.map!!.durationUs / 1e6}")
                it.out.tracks.values.forEach { t -> println("TABLE   %02x n=%d first=%s last=%s".format(t.id, t.times.size, t.times.take(3).map { x -> x / 1e6 }, t.times.takeLast(2).map { x -> x / 1e6 })) }
                block(it.out, it)
            }
        }
    }

    private fun Rec.bytes() = sizes.sumOf { it.toLong() }

    /** ffprobe also returns the last frame that the end of the file cuts: then its count is one more. */
    private fun assertLikeFfprobe(rec: Rec, ffCount: Int, ffBytes: Long) {
        if (rec.times.size == ffCount) {
            assertEquals(ffBytes, rec.bytes())
        } else {
            assertEquals(ffCount - 1, rec.times.size)
            assertTrue(ffBytes - rec.bytes() in 1 until rec.sizes.max().toLong())
        }
    }

    @Test
    fun `VTS_01_1 two titles in one file, tracks of the second come late`() = big(
        File(samples, "dvd/VIDEO_TS/VTS_01_1.VOB"), tracks3
    ) { out, run ->
        assertTrue(run.sniffed)
        assertEquals(1750, out[0xE0].times.size)
        assertEquals(22_809_466L, out[0xE0].bytes())
        assertLikeFfprobe(out[0x80], 2188, 3_920_896)
        assertLikeFfprobe(out[0x81], 1875, 3_360_000)
        // 5720 packets, each with 3 bytes of the LPCM header: exactly 60 s of 16-bit stereo
        assertEquals(5720, out[0xA0].times.size)
        assertEquals(11_520_000L, out[0xA0].bytes())
        // Two SPUs at 2-6 s and 20-25 s of the 60 s title, which starts at 10.5 s
        assertEquals(2, out[0x20].sizes.count { it > 1 })
        assertTimes(12.527, out[0x20].times[0])
        assertTimes(30.527, out[0x20].times[2])
        assertEquals(listOf("en", "ru", "de", "fr"), listOf(0x80, 0x81, 0xA0, 0x20).map { out[it].formats.last().language })
        // The 10 s title and the 60 s one one after the other: ffprobe stops at 60.5 s because it restarts the time
        assertTimes(70.49, out[0x80].times.last(), 50)
        val audio = out[0x80].times
        assertTrue((1 until audio.size).all { audio[it] >= audio[it - 1] })
        assertTrue(run.out.map!!.isSeekable)
        assertEquals(60.5, run.out.map!!.durationUs / 1e6, 0.1)
    }

    @Test
    fun `VTS_06_0 NTSC with two subtitle streams`() = big(
        File(samples, "VTS_06_0.VOB"), listOf(DiscTrack(0x80, "en"), DiscTrack(0x20, "en"), DiscTrack(0x21, "ru"))
    ) { out, run ->
        // The file ends inside a sector: the frames of the last packet are in
        assertLikeFfprobe(out[0x80], 1208, 927_181)
        // A menu with a still picture per VOBU, like ffprobe sees it
        assertEquals(89, out[0xE0].times.size)
        assertEquals(5_830_485L, out[0xE0].bytes())
        val format = out[0xE0].formats.single()
        assertEquals(480, format.height)
        // The sequence header says 4:3 (ffprobe says 16:9 here, from a display extension that players ignore)
        assertEquals(8f / 9f, format.pixelWidthHeightRatio, 0.001f)
        assertEquals(1, out[0x20].sizes.count { it > 1 })
        assertEquals(1, out[0x21].sizes.count { it > 1 })
        assertTrue(out[0x20].formats.single().initializationData[0].decodeToString().contains("size: 720x480"))
        // ffprobe: 38.74 s
        assertEquals(38.74, run.out.map!!.durationUs / 1e6, 0.1)
    }

    @Test
    fun `lpcm_vob 24-bit LPCM next to AC-3`() = big(
        File(samples, "lpcm.vob"), listOf(DiscTrack(0xA0, "en"), DiscTrack(0x81, "de"))
    ) { out, _ ->
        assertEquals(119, out[0xE0].times.size)
        assertEquals(1_406_579L, out[0xE0].bytes())
        assertEquals(599, out[0xA0].times.size)
        // ffprobe: 1 202 193 bytes in 599 packets of the 3 bytes of the LPCM header
        assertEquals(1_202_193L - 3 * 599, out[0xA0].bytes())
        assertEquals(C.ENCODING_PCM_24BIT, out[0xA0].formats.last().pcmEncoding)
        assertEquals(2, out[0xA0].formats.last().channelCount)
        assertLikeFfprobe(out[0x81], 132, 235_869)
        assertEquals(6, out[0x81].formats.last().channelCount)
    }

    @Test
    fun `dvd_mpeg without navigation packs has DTS, two AC-3 and a subtitle`() = big(
        File(samples, "dvd.mpeg"), listOf(DiscTrack(0x8A, "en"), DiscTrack(0x81, "ru"), DiscTrack(0x80, "de"), DiscTrack(0x20, "en"))
    ) { out, run ->
        assertTrue(run.sniffed)
        assertEquals(719, out[0xE0].times.size)
        assertEquals(23_416_889L, out[0xE0].bytes())
        assertLikeFfprobe(out[0x8A], 2686, 2_702_116)
        assertLikeFfprobe(out[0x81], 889, 1_592_637)
        assertLikeFfprobe(out[0x80], 887, 1_588_605)
        assertEquals(4, out[0x20].sizes.count { it > 1 })
        assertEquals(6, out[0x8A].formats.last().channelCount)
        assertEquals(MimeTypes.AUDIO_DTS, out[0x8A].formats.last().sampleMimeType)
        // The 4:3 picture of 720x576 has a pixel of 16:15
        assertEquals(16f / 15f, out[0xE0].formats.single().pixelWidthHeightRatio, 0.001f)
        // ffprobe: 29.06 s
        assertEquals(29.06, run.out.map!!.durationUs / 1e6, 0.4)
    }

    @Test
    fun `DVD from an ISO with two subtitle streams and a clock that restarts at the end`() = big(
        File(iso, "VTS_02_1.VOB"), listOf(DiscTrack(0x80, "en"), DiscTrack(0x20, "en"), DiscTrack(0x21, "fr"))
    ) { out, run ->
        assertEquals(3545, out[0xE0].times.size)
        // 29.97 fps: the pictures with no timestamp are one frame of 33 366 us after the one before
        assertEquals(33_366L, out[0xE0].times[1] - out[0xE0].times[0])
        assertEquals(33_366L, out[0xE0].times[2] - out[0xE0].times[1])
        assertEquals(32f / 27f, out[0xE0].formats.single().pixelWidthHeightRatio, 0.001f)
        assertLikeFfprobe(out[0x80], 4621, out[0x80].bytes() + 0)
        assertEquals(64, out[0x20].sizes.count { it > 1 })
        assertEquals(64, out[0x21].sizes.count { it > 1 })
        // The last VOB of the file starts at the clock zero: the span of the clock is not the duration
        assertFalse(run.out.map!!.isSeekable)
    }

    @Test
    fun `seeking in files on the disk lands at the time and reads to the end`() {
        val cases = listOf(
            Triple(File(samples, "dvd.mpeg"), listOf(DiscTrack(0x80, "en"), DiscTrack(0x20, "en")), 15.0),
            Triple(File(samples, "VTS_06_0.VOB"), listOf(DiscTrack(0x80, "en")), 20.0),
            // The clock restarts after 10 s: the seek lands in the second title, the time stays the asked one
            Triple(File(samples, "dvd/VIDEO_TS/VTS_01_1.VOB"), tracks3, 40.0)
        )
        for ((file, tracks, target) in cases) {
            assumeTrue("no $file", file.exists())
            source(file).use { src ->
                val run = Run(DvdPsExtractor(rawSubtitles, tracks), src).start().readToEnd()
                val lastAudio = run.out[0x80].times.last()
                run.seekTo((target * 1e6).toLong())
                run.readToEnd()
                val audio = run.out[0x80].times
                val video = run.out[0xE0]
                println("TABLE seek ${file.name} $target: audio from ${audio.first() / 1e6} to ${audio.last() / 1e6}, video from ${video.times.first() / 1e6} flag ${video.flags.first()}")
                assertTrue("${file.name} audio at ${audio.first()}", audio.first() / 1e6 in target - 1.0..target + 0.1)
                assertEquals(C.BUFFER_FLAG_KEY_FRAME, video.flags.first())
                assertTrue("${file.name} video at ${video.times.first()}", video.times.first() / 1e6 in target - 1.0..target + 1.6)
                // After a seek the time counts by the clock of the file, which is as long as its duration says
                assertEquals(minOf(lastAudio, run.out.map!!.durationUs).toDouble(), audio.last().toDouble(), 600_000.0)
                assertTrue((1 until audio.size).all { audio[it] >= audio[it - 1] })
            }
        }
    }

    @Test
    fun `a menu VOB with a dozen clock jumps keeps its time growing`() = big(
        File(iso, "VTS_04_0.VOB"), listOf(DiscTrack(0x80, "en"))
    ) { out, run ->
        val t = out[0x80].times
        assertEquals(2050, t.size)
        assertTrue("not monotonic", (1 until t.size).all { t[it] >= t[it - 1] })
        assertFalse(run.out.map!!.isSeekable)
    }

    // ---- builders of synthetic streams ----

    private fun sectors(data: ByteArray) = (0 until data.size / 2048).map { data.copyOfRange(it * 2048, (it + 1) * 2048) }

    private fun hasStream(sector: ByteArray, id: Int) = pesOffset(sector, 0, id) >= 0

    /** The offset of the start code of the PES packet [id] in the sector at [from], -1 if there is none. */
    private fun pesOffset(data: ByteArray, from: Int, id: Int): Int {
        var o = from + 14 + (data[from + 13].toInt() and 7)
        while (o + 6 <= from + 2048 && data[o].toInt() == 0 && data[o + 1].toInt() == 0 && data[o + 2].toInt() == 1) {
            if ((data[o + 3].toInt() and 0xFF) == id) return o
            o += 6 + (((data[o + 4].toInt() and 0xFF) shl 8) or (data[o + 5].toInt() and 0xFF))
        }
        return -1
    }

    private fun pack(scr: Long): ByteArray = byteArrayOf(
        0, 0, 1, 0xBA.toByte(),
        (0x44 or ((scr shr 30) and 7).toInt().shl(3) or ((scr shr 28) and 3).toInt()).toByte(),
        (scr shr 20).toByte(),
        ((((scr shr 15) and 0x1F).toInt() shl 3) or 4 or ((scr shr 13) and 3).toInt()).toByte(),
        (scr shr 5).toByte(),
        (((scr and 0x1F).toInt() shl 3) or 4).toByte(),
        1, 0x01, 0x89.toByte(), 0xC3.toByte(), 0xF8.toByte()
    )

    private fun pes(id: Int, pts: Long, payload: ByteArray): ByteArray {
        val ts = byteArrayOf(
            (0x21 or ((pts shr 30) and 7).toInt().shl(1)).toByte(), (pts shr 22).toByte(),
            ((((pts shr 15) and 0x7F).toInt() shl 1) or 1).toByte(), (pts shr 7).toByte(), (((pts and 0x7F).toInt() shl 1) or 1).toByte()
        )
        val length = 3 + 5 + payload.size
        return byteArrayOf(0, 0, 1, id.toByte(), (length shr 8).toByte(), length.toByte(), 0x81.toByte(), 0x80.toByte(), 5) + ts + payload
    }

    private fun ByteArray.padTo(size: Int): ByteArray {
        val rest = size - this.size
        return this + byteArrayOf(0, 0, 1, 0xBE.toByte(), ((rest - 6) shr 8).toByte(), (rest - 6).toByte()) + ByteArray(rest - 6) { 0xFF.toByte() }
    }

    private fun navSector() = (pack(0) + byteArrayOf(0, 0, 1, 0xBF.toByte(), 0, 2, 0, 0)).padTo(2048)
}
