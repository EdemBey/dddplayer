package top.rootu.dddplayer.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LegacyTextSubtitleParserFactoryTest {

    private fun cues(mimeType: String, file: ByteArray): List<String> {
        val parser = LegacyTextSubtitleParserFactory().create(Format.Builder().setSampleMimeType(mimeType).build())
        val out = mutableListOf<String>()
        parser.parse(file, SubtitleParser.OutputOptions.allCues()) { cues -> out += cues.cues.map { it.text.toString() } }
        return out
    }

    private val srt = "1\r\n00:00:01,000 --> 00:00:02,000\r\nПривет, это я\r\n\r\n2\r\n00:00:03,000 --> 00:00:04,000\r\n- Да?\r\n"

    @Test
    fun `srt is read in any of its encodings`() {
        val expected = listOf("Привет, это я", "- Да?")
        assertEquals(expected, cues(MimeTypes.APPLICATION_SUBRIP, srt.toByteArray(charset("windows-1251"))))
        assertEquals(expected, cues(MimeTypes.APPLICATION_SUBRIP, srt.toByteArray()))
        assertEquals(expected, cues(MimeTypes.APPLICATION_SUBRIP, byteArrayOf(-1, -2) + srt.toByteArray(Charsets.UTF_16LE)))
    }

    @Test
    fun `ass in a windows encoding`() {
        val ass = "[Script Info]\nPlayResX: 640\nPlayResY: 480\n\n[Events]\n" +
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
            "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Привет\n"
        assertEquals(listOf("Привет"), cues(MimeTypes.TEXT_SSA, ass.toByteArray(charset("windows-1251"))))
    }

    private fun checkText(charset: String, vararg lines: String) {
        val file = lines.withIndex().joinToString("") { (i, line) -> "${i + 1}\r\n00:00:0$i,000 --> 00:00:0$i,900\r\n$line\r\n\r\n" }
        assertEquals(charset, lines.toList(), cues(MimeTypes.APPLICATION_SUBRIP, file.toByteArray(charset(charset))))
    }

    @Test
    fun `line breaks of ass are not a part of the words`() {
        val out = mutableListOf<String>()
        val header = listOf("Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text", "[Script Info]\nPlayResX: 640\n")
        val format = Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).setInitializationData(header.map { it.toByteArray() }).build()
        LegacyTextSubtitleParserFactory().create(format).parse(
            "Dialogue: 0:00:00:00,0:00:01:00,0,0,Default,,0,0,0,,Нет.\\NПодожди.".toByteArray(charset("windows-1251")),
            SubtitleParser.OutputOptions.allCues()
        ) { cues -> out += cues.cues.map { it.text.toString() } }
        assertEquals(listOf("Нет.\nПодожди."), out)
    }

    @Test
    fun `chinese encodings`() {
        checkText("GB18030", "你好，我们现在要去哪里？", "我不知道，他说这里没有人。", "快点，我们没有时间了！", "你为什么不告诉我这个事情？")
        checkText("GB18030", "你現在沒有病，你從來沒有病。", "你們這些英軍俘虜！", "死於腳氣病，關於逃跑。", "總有一天我會離開這裡。")
        checkText("Big5", "你好，我們現在要去哪裡？", "我不知道，他說這裡沒有人。", "快點，我們沒有時間了！", "你為什麼不告訴我這個事情？")
    }

    @Test
    fun `european encodings are not taken for chinese`() {
        checkText("windows-1251", "Куда мы сейчас идём?", "Не знаю, он сказал, что здесь никого нет.", "ПОЧЕМУ ТЫ МНЕ НЕ СКАЗАЛ?", "Быстрее, у нас нет времени!")
        // Latin letters that look the same
        checkText("windows-1251", "Ты бы мoг хoть пpoвеpить", "Привет")
        checkText("windows-1251", "Куди ми зараз їдемо?", "Не знаю, він сказав, що тут нікого немає.", "Швидше, в нас немає часу!")
        checkText("windows-1252", "Où est-ce qu'on va ?", "Je ne sais pas, il a dit qu'il n'y a personne à côté.", "Dépêche-toi, ça presse déjà !")
        checkText("windows-1252", "Wohin gehen wir jetzt?", "Ich weiß nicht, die Tür wäre für uns geöffnet.", "Schöne Grüße!")
        checkText("windows-1252", "It is 30°C outside", "«Hallo»")
    }

    /** Lines of one track inside MKV, each parsed alone. */
    private fun checkTrack(charset: String, vararg lines: String) {
        val parser = LegacyTextSubtitleParserFactory().create(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build())
        val out = mutableListOf<String>()
        lines.forEach { line ->
            val sample = "1\n00:00:00,000 --> 00:00:01,000\n$line\n".toByteArray(charset(charset))
            parser.parse(sample, SubtitleParser.OutputOptions.allCues()) { cues -> out += cues.cues.map { it.text.toString() } }
            parser.reset() // as after a seek
        }
        assertEquals(charset, lines.toList(), out)
    }

    @Test
    fun `the encoding stays for the whole track`() {
        // Alone the last lines have the bytes of "ЦРОД", "зЮ" and "Я"
        checkTrack("GB18030", "你好，我们现在要去哪里？", "OK", "中文")
        checkTrack("windows-1252", "Où est-ce qu'on va ?", "çÞ", "ß")
        checkTrack("windows-1251", "Привет, это я", "Я", "- Б...")
        checkTrack("UTF-8", "Привет, это я", "Я", "中文")
    }

    @Test
    fun `utf-8 lines after credits in an old encoding`() {
        val parser = LegacyTextSubtitleParserFactory().create(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build())
        val out = mutableListOf<String>()
        fun parse(line: String, charset: String) =
            parser.parse("1\n00:00:00,000 --> 00:00:01,000\n$line\n".toByteArray(charset(charset)), SubtitleParser.OutputOptions.allCues()) { cues ->
                out += cues.cues.map { it.text.toString() }
            }
        val credits = "Субтитры: Иван Петров. ".repeat(12).trim()
        parse(credits, "windows-1251")
        parse("Куда мы сейчас идём?", "UTF-8")
        parse("Да?", "UTF-8")
        parse("It’s me", "UTF-8")
        parse("Не знаю", "windows-1251")
        parse("Я…", "windows-1251")
        assertEquals(listOf(credits, "Куда мы сейчас идём?", "Да?", "It’s me", "Не знаю", "Я…"), out)
    }

    @Test
    fun `style with a cyrillic name in the header of mkv`() {
        val cp1251 = charset("windows-1251")
        val header = "[Script Info]\nPlayResX: 640\nPlayResY: 480\n\n[V4+ Styles]\nFormat: Name, Fontname, Fontsize, Alignment\n" +
            "Style: Обычный,Arial,20,8\n"
        val format = Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).setInitializationData(
            listOf("Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text".toByteArray(), header.toByteArray(cp1251))
        ).build()
        val anchors = mutableListOf<Int>()
        LegacyTextSubtitleParserFactory().create(format).parse(
            "Dialogue: 0:00:00:00,0:00:01:00,0,0,Обычный,,0,0,0,,Привет".toByteArray(cp1251), SubtitleParser.OutputOptions.allCues()
        ) { cues -> anchors += cues.cues.map { it.lineAnchor } }
        // Alignment 8 is the top of the screen
        assertEquals(listOf(Cue.ANCHOR_TYPE_START), anchors)
    }
}
