package top.rootu.dddplayer.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import top.rootu.dddplayer.logic.TextEncoding
import java.nio.charset.Charset

/** Media3 reads text subtitles only in Unicode: gives it those in old Windows encodings as UTF-8. */
@UnstableApi
class LegacyTextSubtitleParserFactory(
    private val delegate: SubtitleParser.Factory = DefaultSubtitleParserFactory()
) : SubtitleParser.Factory by delegate {

    override fun create(format: Format): SubtitleParser {
        if (format.sampleMimeType !in TEXT_TYPES) return delegate.create(format)
        // The header of ASS inside MKV: names of the styles must match those in the lines
        val header = format.initializationData.map { toUtf8(it, 0, it.size) ?: it }
        return Parser(delegate.create(format.buildUpon().setInitializationData(header).build()), format.initializationData)
    }

    /** Inside MKV every line comes alone: the encoding is found from all the lines so far, and then stays for the whole track. */
    private class Parser(private val delegate: SubtitleParser, header: List<ByteArray>) : SubtitleParser by delegate {
        /** Null when there was enough to be sure. */
        private var seen: ByteArray? = ByteArray(0)
        private var charset: Charset? = null

        init {
            header.forEach { learn(it, 0, it.size) }
        }

        private fun learn(data: ByteArray, offset: Int, length: Int) {
            val before = seen ?: return
            if ((offset until offset + length).none { data[it] < 0 }) return
            val all = before + data.copyOfRange(offset, offset + length) + '\n'.code.toByte()
            charset = TextEncoding.legacyCharset(all)
            seen = all.takeIf { it.count { byte -> byte < 0 } < ENOUGH_BYTES }
        }

        override fun parse(
            data: ByteArray, offset: Int, length: Int, outputOptions: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>
        ) {
            // Lines in UTF-8 may follow a header or credits in an old encoding
            if (TextEncoding.isSurelyUtf8(data, offset, length, charset)) return delegate.parse(data, offset, length, outputOptions, output)
            learn(data, offset, length)
            val utf8 = charset?.let { String(data, offset, length, it).toByteArray() }
                ?: return delegate.parse(data, offset, length, outputOptions, output)
            delegate.parse(utf8, 0, utf8.size, outputOptions, output)
        }

        // Interface delegation does not cover the default methods of Java
        override fun reset() = delegate.reset()
    }

    private companion object {
        /** Bytes above ASCII, about ten lines. */
        const val ENOUGH_BYTES = 200

        // TTML is XML and names its encoding itself
        val TEXT_TYPES = setOf(MimeTypes.APPLICATION_SUBRIP, MimeTypes.TEXT_SSA, MimeTypes.TEXT_VTT)

        /** Null if it needs no conversion. */
        fun toUtf8(data: ByteArray, offset: Int, length: Int): ByteArray? =
            TextEncoding.legacyCharset(data, offset, length)?.let { String(data, offset, length, it).toByteArray() }
    }
}
