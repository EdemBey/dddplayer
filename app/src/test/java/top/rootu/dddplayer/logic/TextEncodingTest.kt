package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TextEncodingTest {

    private fun streamName(chunk: ByteArray) = TextEncoding.streamNames(listOf(chunk)).single()

    private fun checkName(name: String, charset: String) =
        assertEquals(name, streamName(name.toByteArray(charset(charset))))

    @Test
    fun `names of one file share the encoding`() {
        val gbk = charset("GB18030")
        // Alone "中文" has the same bytes as "ЦРОД"
        assertEquals(listOf("中文", null, "国语", "English"),
            TextEncoding.streamNames(listOf("中文".toByteArray(gbk), null, "国语".toByteArray(gbk), "English".toByteArray())))
        assertEquals(listOf("Дубляж", "Оригинал"),
            TextEncoding.streamNames(listOf("Дубляж".toByteArray(), "Оригинал".toByteArray(charset("windows-1251")))))
    }

    @Test
    fun `cyrillic windows encoding`() =
        listOf("DVD-Гоблин", "Многоголосый 1", "Ёлка", "Дубляж [AC3]", "Від Їжака", "Беларускі ўзор", "ДУБЛЯЖ", "Дубляж", "РУССКИЙ", "Українська", "УКРАЇНСЬКА", "Київ", "Вперёд!", "Привіт.", "Пойдём.").forEach { checkName(it, "windows-1251") }

    @Test
    fun `western windows encoding`() =
        listOf("Français", "Größe", "Español – 5.1", "¿Él? Año 1º", "çà et là", "Café", "Fuß").forEach { checkName(it, "windows-1252") }

    @Test
    fun `chinese encodings`() {
        listOf("国语", "普通话 5.1", "英语", "中文", "欢迎光临", "你的亲事").forEach { checkName(it, "GB18030") }
        listOf("國語", "粵語 AC3", "國際", "謝謝。").forEach { checkName(it, "Big5") }
    }

    @Test
    fun `utf-8 and ascii stay as they are`() =
        listOf("Дубляж", "Français", "日本語", "English").forEach { checkName(it, "UTF-8") }

    @Test
    fun `everything after a zero is dropped`() {
        assertEquals("English", streamName("English\u0000\u0000".toByteArray()))
        assertEquals("Дубляж", streamName("Дубляж\u0000".toByteArray() + byteArrayOf(-51, -51, -51)))
    }

    @Test
    fun `utf-8 cut inside a letter keeps the rest`() =
        assertEquals("Дубля", streamName("Дубляж".toByteArray().copyOf(11)))

    @Test
    fun `damaged utf-8 and utf-16 are not legacy`() {
        assertNull(TextEncoding.legacyCharset("Привет, мир".toByteArray() + byteArrayOf(-51)))
        assertNull(TextEncoding.legacyCharset("été à ".toByteArray() + byteArrayOf(-61)))
        assertNull(TextEncoding.legacyCharset(byteArrayOf(-1, -2) + "Привет".toByteArray(Charsets.UTF_16LE)))
    }

    @Test
    fun `replacement characters inside valid utf-8 are not damage`() =
        assertNull(TextEncoding.legacyCharset("Le caf\uFFFD est l\uFFFD".toByteArray()))
}
