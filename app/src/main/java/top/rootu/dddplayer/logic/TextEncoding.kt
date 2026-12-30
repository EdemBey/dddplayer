package top.rootu.dddplayer.logic

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/** Finds the encoding of old texts that do not name it: subtitle files and names of tracks in AVI. */
object TextEncoding {

    // Letters of windows-1251 below 0xC0: Ё and the Ukrainian and Belarusian ones. The Serbian ones are common in Chinese
    private val LOW_CAPITALS = setOf(0xA1, 0xA5, 0xA8, 0xAA, 0xAF, 0xB2)
    private val LOW_SMALL = setOf(0xA2, 0xB3, 0xB4, 0xB8, 0xBA, 0xBF)

    // Quotes, dashes, the ellipsis and the hard space of windows-1251
    private val PUNCTUATION = setOf(0x85, 0x91, 0x92, 0x93, 0x94, 0x96, 0x97, 0xA0, 0xAB, 0xBB)

    // The most frequent characters of dialogues and those of names of tracks, simplified and traditional
    private val FREQUENT_CHINESE = ("的一是不我你他她它了在有人这個个這们們来來到时時大地为為子中说說要就出会會可也对對生能而那得于着下自之年" +
        "过過发發后後作里裡用道行所然家种種事成方多经經么麼去法学學如都同现現当當没沒动動面起看定天分还還进進好小部其些主样樣" +
        "什吗嗎吧呢啊很想知谁誰她给給让讓话話谢謝国國语語粤粵际際英文字幕音配原声聲导導演评評论論双雙").toSet()

    /**
     * Null for UTF-8 (also slightly damaged) and UTF-16 with a mark at the beginning.
     * shortcut: only Cyrillic, Chinese and Western Windows encodings are told apart, others need statistics of letters;
     * a few short words alone may be misread.
     */
    fun legacyCharset(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): Charset? {
        if (length >= 2) {
            val mark = (bytes[offset].toInt() and 0xFF shl 8) or (bytes[offset + 1].toInt() and 0xFF)
            if (mark == 0xFEFF || mark == 0xFFFE) return null
        }
        val end = offset + length
        if ((offset until end).none { bytes[it] < 0 } || isUtf8(bytes, offset, length)) return null
        val utf8 = String(bytes, offset, length, Charsets.UTF_8)
        if (utf8.count { it == '\uFFFD' } * 3 <= utf8.count { it.code > 0x7F && it != '\uFFFD' }) return null
        return chineseCharset(bytes, offset, length)
            ?: charset(if (isCyrillic(bytes, offset, end)) "windows-1251" else "windows-1252")
    }

    /**
     * Valid UTF-8 in a track whose other lines are in [charset]. Pairs of Chinese bytes give it by chance more often.
     * One letter of two bytes is not enough: "Я…" in windows-1251 is valid too.
     */
    fun isSurelyUtf8(bytes: ByteArray, offset: Int, length: Int, charset: Charset?): Boolean =
        isUtf8(bytes, offset, length) && (
            String(bytes, offset, length, Charsets.UTF_8).count { it.code > 0x7F } >= 4 ||
                charset?.name()?.startsWith("windows") == true && (offset until offset + length).count { bytes[it] < 0 } >= 3
            )

    private fun isUtf8(bytes: ByteArray, offset: Int, length: Int): Boolean = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, offset, length)) // reports errors, unlike String()
        true
    } catch (_: CharacterCodingException) {
        false
    }

    /** Calls [action] with the bounds of every word and the numbers of its letters above ASCII and Latin ones. */
    // A plain loop: on Android 9+ every step of Regex.findAll copies the whole text
    private inline fun forEachWord(bytes: ByteArray, start: Int, end: Int, action: (from: Int, to: Int, high: Int, latin: Int) -> Unit) {
        var from = start
        var high = 0
        var latin = 0
        for (i in start..end) {
            val c = if (i < end) bytes[i].toInt() and 0xFF else 0
            // The letter in "\N", a line break of ASS, is not a part of the next word
            val isEscape = i > start && bytes[i - 1] == '\\'.code.toByte() && (c == 'N'.code || c == 'n'.code || c == 'h'.code)
            when {
                isCapital(c) || isSmall(c) -> high++
                !isEscape && (c in 0x41..0x5A || c in 0x61..0x7A) -> latin++
                else -> {
                    if (high > 0) action(from, i, high, latin)
                    from = i + 1
                    high = 0
                    latin = 0
                }
            }
        }
    }

    private fun isCapital(c: Int) = c in 0xC0..0xDF || c in LOW_CAPITALS

    private fun isSmall(c: Int) = c >= 0xE0 || c in LOW_SMALL

    /** Cyrillic words have no Latin letters (or a few that look the same), Western ones have a few letters above ASCII ("Français"). */
    private fun isCyrillic(bytes: ByteArray, start: Int, end: Int): Boolean {
        var inLongWords = 0
        var inShortWords = 0
        var inMixedWords = 0
        forEachWord(bytes, start, end) { _, _, high, latin ->
            when {
                high > 2 && high > latin -> inLongWords += high
                latin > 0 -> inMixedWords += high
                high == 2 -> inShortWords += high
            }
        }
        // Two letters may be a French "çà"
        val cyrillic = inLongWords + if (inMixedWords == 0) inShortWords else 0
        return cyrillic > 0 && cyrillic >= inMixedWords
    }

    /** Most of the text is in words like "Слово", "слово" or "СЛОВО": in Chinese capital and small letters would be mixed. */
    private fun hasCyrillicWords(bytes: ByteArray, start: Int, end: Int): Boolean {
        var inWords = 0
        var single = 0
        forEachWord(bytes, start, end) { from, to, high, latin ->
            // A Chinese run falls into words at bytes that are neither letters nor punctuation
            val isWhole = listOf(from - 1, to).all { it !in start until end || bytes[it] >= 0 || (bytes[it].toInt() and 0xFF) in PUNCTUATION }
            val hasCase = isWhole && latin == 0 && high > 1 && (from + 1 until to).let { rest ->
                rest.all { isSmall(bytes[it].toInt() and 0xFF) } ||
                    isCapital(bytes[from].toInt() and 0xFF) && rest.all { isCapital(bytes[it].toInt() and 0xFF) }
            }
            if (hasCase) inWords += high else if (high == 1) single++
        }
        val letters = (start until end).count { bytes[it] < 0 && (bytes[it].toInt() and 0xFF) !in PUNCTUATION } - single
        return inWords > 0 && inWords * 10 >= letters * 9
    }

    /**
     * GBK or Big5: letters above ASCII go in pairs, most of them from the part of the table with common characters.
     * A few pairs may be damaged. A Cyrillic text breaks the pairs at the first word of an odd length.
     */
    private fun chineseCharset(bytes: ByteArray, offset: Int, length: Int): Charset? {
        val end = offset + length
        var pairs = 0
        var inRow = 0
        var gbk = 0
        var big5 = 0
        var broken = 0
        var previousEnd = -1
        var i = offset
        while (i < end) {
            val lead = bytes[i].toInt() and 0xFF
            if (lead < 0x80) {
                i++
                continue
            }
            // The text may be cut inside a pair
            if (i + 1 == end) break
            val trail = bytes[i + 1].toInt() and 0xFF
            if (lead == 0x80 || lead == 0xFF || trail < 0x40 || trail == 0x7F || trail == 0xFF) {
                broken++
                i++
                continue
            }
            pairs++
            if (previousEnd == i) inRow++
            if (lead in 0xB0..0xD7 && trail >= 0xA1) gbk++
            if (lead in 0xA4..0xC6 && (trail < 0x7F || trail >= 0xA1)) big5++
            i += 2
            previousEnd = i
        }
        if (pairs == 0 || broken * 20 > pairs || inRow * 2 < pairs) return null
        val gb18030 = charset("GB18030")
        val traditional = charset("Big5")
        val asGbk = String(bytes, offset, length, gb18030)
        val asBig5 = String(bytes, offset, length, traditional)
        val frequentGbk = asGbk.count { it in FREQUENT_CHINESE }
        val frequentBig5 = asBig5.count { it in FREQUENT_CHINESE }
        val frequent = maxOf(frequentGbk, frequentBig5)
        // "中文" has the bytes of "ЦРОД"
        if (hasCyrillicWords(bytes, offset, end) && frequent < maxOf(pairs, 2)) return null
        if (maxOf(gbk, big5) * 10 < pairs * 6 && frequent * 10 < pairs) return null
        val gbkScore = frequentGbk + gbk - 2 * asGbk.count { it == '\uFFFD' }
        val big5Score = frequentBig5 + big5 - 2 * asBig5.count { it == '\uFFFD' }
        return if (gbkScore >= big5Score) gb18030 else traditional
    }

    /** Names of the tracks in an AVI file, strings that end with a zero. One is too short to tell its encoding, so they vote together. */
    @JvmStatic
    fun streamNames(chunks: List<ByteArray?>): List<String?> {
        val names = chunks.map { chunk -> chunk?.indexOf(0)?.let { if (it == -1) chunk else chunk.copyOf(it) } }
        val legacy = names.filterNotNull().filter { legacyCharset(it) != null }
        val common = legacyCharset(legacy.fold(ByteArray(0)) { all, name -> all + name + '\n'.code.toByte() })
        return names.map { name ->
            when {
                name == null -> null
                // UTF-8 may be cut in the middle of the last letter
                name !in legacy -> String(name, Charsets.UTF_8).trimEnd('\uFFFD')
                else -> String(name, common ?: legacyCharset(name)!!)
            }
        }
    }
}
