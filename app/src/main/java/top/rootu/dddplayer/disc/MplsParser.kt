package top.rootu.dddplayer.disc

/** One PlayItem of a Blu-ray playlist. Times are 45 kHz ticks. */
data class MplsPlayItem(val clip: String, val inTime: Long, val outTime: Long)

data class MplsStream(val pid: Int, val language: String?)

data class MplsPlaylist(
    val playItems: List<MplsPlayItem>,
    val audio: List<MplsStream>,
    val subtitles: List<MplsStream>,
    /** Entry mark times in microseconds from the title start. */
    val chaptersUs: List<Long>
)

/** Parser for Blu-ray playlists (BDMV/PLAYLIST mpls files). */
object MplsParser {
    private fun u16be(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)

    private fun u32be(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xff) shl 24) or
            ((b[o + 1].toLong() and 0xff) shl 16) or
            ((b[o + 2].toLong() and 0xff) shl 8) or
            (b[o + 3].toLong() and 0xff)

    private fun ascii(b: ByteArray, o: Int, len: Int): String =
        String(b, o, len, Charsets.ISO_8859_1).trimEnd('\u0000')

    fun parse(data: ByteArray): MplsPlaylist? {
        if (data.size < 0x28) return null
        if (String(data, 0, 4, Charsets.ISO_8859_1) != "MPLS") return null
        val listPos = u32be(data, 8)
        val markPos = u32be(data, 12)
        if (listPos < 0 || listPos + 10 > data.size) return null
        val listLen = u32be(data, listPos.toInt())
        val listEnd = minOf(listPos + 4 + listLen, data.size.toLong())
        if (listEnd < listPos + 10) return null
        val itemCount = u16be(data, listPos.toInt() + 6)
        val subCount = u16be(data, listPos.toInt() + 8)
        if (itemCount > 4096) return null
        var pos = listPos + 10
        val items = ArrayList<MplsPlayItem>(itemCount)
        val audio = ArrayList<MplsStream>()
        val subtitles = ArrayList<MplsStream>()

        for (i in 0 until itemCount) {
            if (pos + 2 > listEnd) return null
            val len = u16be(data, pos.toInt())
            val itemStart = pos + 2
            val itemEnd = itemStart + len
            if (len < 18 || itemEnd > listEnd || itemEnd > data.size) return null
            val clip = ascii(data, itemStart.toInt(), 5)
            if (clip.isEmpty()) return null
            val flags = u16be(data, itemStart.toInt() + 9)
            val multiAngle = ((flags shr 4) and 1) != 0
            val inTime = u32be(data, itemStart.toInt() + 12)
            val outTime = u32be(data, itemStart.toInt() + 16)
            items.add(MplsPlayItem(clip, inTime, outTime))

            var cursor = itemStart.toInt() + 32
            if (multiAngle) {
                if (cursor + 2 > itemEnd) return null
                val angles = data[cursor].toInt() and 0xff
                cursor += 2
                if (angles > 1) {
                    val skip = (angles - 1) * 10
                    if (cursor + skip > itemEnd) return null
                    cursor += skip
                }
            }
            // STN table
            if (cursor + 16 > itemEnd) {
                pos = itemEnd
                continue
            }
            val stnLen = u16be(data, cursor)
            val stnEnd = minOf((cursor + 2 + stnLen).toLong(), itemEnd, data.size.toLong()).toInt()
            if (stnLen < 14 || stnEnd < cursor + 16) {
                pos = itemEnd
                continue
            }
            val nVideo = data[cursor + 4].toInt() and 0xff
            val nAudio = data[cursor + 5].toInt() and 0xff
            val nPg = data[cursor + 6].toInt() and 0xff
            if (nVideo + nAudio + nPg > 512) return null
            var sp = cursor + 16
            repeat(nVideo) {
                val r = readStream(data, sp, stnEnd)
                if (r == null) {
                    sp = stnEnd
                    return@repeat
                }
                sp = r.second
            }
            if (sp < 0) sp = stnEnd
            repeat(nAudio) {
                val r = readStream(data, sp, stnEnd)
                if (r == null) {
                    sp = stnEnd
                } else {
                    sp = r.second
                    val stream = r.first
                    if (stream != null) {
                        audio.add(MplsStream(stream.pid, stream.language))
                    }
                }
            }
            repeat(nPg) {
                val r = readStream(data, sp, stnEnd)
                if (r == null) {
                    sp = stnEnd
                } else {
                    sp = r.second
                    val stream = r.first
                    if (stream != null) {
                        subtitles.add(MplsStream(stream.pid, stream.language))
                    }
                }
            }
            if (itemEnd <= pos) return null
            pos = itemEnd
        }

        val chapters = parseMarks(data, markPos, items)
        // Keep only the first STN stream set: repeated items share the same streams.
        return MplsPlaylist(items, audio.distinctBy { it.pid }, subtitles.distinctBy { it.pid }, chapters)
    }

    private class StreamInfo(val pid: Int, val language: String?)

    private fun readStream(data: ByteArray, start: Int, end: Int): Pair<StreamInfo?, Int>? {
        if (start < 0 || start >= end) return null
        val len1 = data[start].toInt() and 0xff
        val p1 = start + 1
        if (len1 < 3 || p1 + len1 > end) return null
        val type = data[p1].toInt() and 0xff
        val pid: Int
        when (type) {
            1 -> {
                if (len1 < 3) return null
                pid = u16be(data, p1 + 1)
            }
            2 -> {
                if (len1 < 5) return null
                pid = u16be(data, p1 + 3)
            }
            3, 4 -> {
                if (len1 < 4) return null
                pid = u16be(data, p1 + 2)
            }
            else -> return null
        }
        val p2 = p1 + len1
        if (p2 >= end) {
            return StreamInfo(pid, null) to end
        }
        val len2 = data[p2].toInt() and 0xff
        val q = p2 + 1
        if (len2 < 1 || q + len2 > end) {
            return StreamInfo(pid, null) to end
        }
        val coding = data[q].toInt() and 0xff
        var lang: String? = null
        val langOffset: Int = when (coding) {
            0x90, 0x91 -> 1
            0x92 -> 2
            0x03, 0x04, 0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0xa1, 0xa2 -> 2
            else -> -1
        }
        if (langOffset >= 0 && langOffset + 3 <= len2) {
            val bytes = data.copyOfRange(q + langOffset, q + langOffset + 3)
            val text = String(bytes, Charsets.ISO_8859_1).trimEnd('\u0000', ' ')
            if (text.length == 3 && text.all { it in 'a'..'z' || it in 'A'..'Z' }) {
                lang = text.lowercase()
            }
        }
        val next = q + len2
        return StreamInfo(pid, lang) to next
    }

    private fun parseMarks(data: ByteArray, markPos: Long, items: List<MplsPlayItem>): List<Long> {
        if (markPos < 0 || markPos + 6 > data.size) return emptyList()
        val p = markPos.toInt()
        val len = u32be(data, p)
        val end = minOf(markPos + 4 + len, data.size.toLong())
        if (end < markPos + 6) return emptyList()
        val count = minOf(u16be(data, p + 4).toLong(), (end - p - 6) / 14).toInt()
        if (count <= 0) return emptyList()
        val prefixUs = LongArray(items.size)
        var acc = 0L
        for (i in items.indices) {
            prefixUs[i] = acc
            val d = items[i].outTime - items[i].inTime
            if (d > 0) acc += ticksToUs(d)
        }
        val chapters = ArrayList<Long>(count)
        var q = p + 6
        for (i in 0 until count) {
            val type = data[q + 1].toInt() and 0xff
            val ref = u16be(data, q + 2)
            val time = u32be(data, q + 4)
            q += 14
            if (type != 1) continue
            val us = if (ref < items.size) {
                val delta = if (time >= items[ref].inTime) {
                    time - items[ref].inTime
                } else 0L
                prefixUs[ref] + ticksToUs(delta)
            } else {
                val base = items.firstOrNull()?.inTime ?: 0L
                if (time >= base) ticksToUs(time - base) else 0L
            }
            chapters.add(us)
        }
        return chapters
    }

    fun ticksToUs(ticks: Long): Long = ticks * 1_000_000L / 45_000L
}
