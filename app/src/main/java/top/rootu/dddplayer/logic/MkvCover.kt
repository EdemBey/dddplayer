package top.rootu.dddplayer.logic

import java.util.Locale

/**
 * Finds a cover picture among the attachments of a Matroska file (mkvmerge puts cover.jpg, cover_land.jpg,
 * small_cover.jpg there). Reads only the EBML headers it needs: the Segment's top-level elements up to the
 * first Cluster, and the Attachments element, directly or through the SeekHead.
 */
object MkvCover {
    data class Cover(val name: String, val mime: String, val offset: Long, val length: Long)

    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_ATTACHMENTS = 0x1941A469L
    private const val ID_ATTACHED_FILE = 0x61A7L
    private const val ID_FILE_NAME = 0x466EL
    private const val ID_FILE_MIME = 0x4660L
    private const val ID_FILE_DATA = 0x465CL
    private const val ID_CLUSTER = 0x1F43B675L
    private const val MAX_TOP_LEVEL = 64
    private const val MAX_SMALL_ELEMENT = 64 * 1024L

    private class Element(val id: Long, val dataStart: Long, val size: Long) {
        val end get() = if (size < 0) Long.MAX_VALUE else dataStart + size
    }

    /**
     * @param size file size
     * @param read reads exactly [length] bytes at [position] (fewer only at the end of the file)
     */
    fun find(size: Long, read: (position: Long, length: Int) -> ByteArray): Cover? {
        val header = readElement(read, 0, size) ?: return null
        val segment = readElement(read, header.end, size)?.takeIf { it.id == ID_SEGMENT } ?: return null
        val segmentEnd = minOf(segment.end, size)
        var attachmentsAt: Long? = null
        var pos = segment.dataStart
        repeat(MAX_TOP_LEVEL) {
            if (pos >= segmentEnd) return@repeat
            val e = readElement(read, pos, segmentEnd) ?: return null
            when (e.id) {
                ID_ATTACHMENTS -> return pickCover(read, e)
                ID_SEEK_HEAD -> attachmentsAt = attachmentsAt ?: seekPosition(read, e)?.let { segment.dataStart + it }
                ID_CLUSTER -> {
                    val at = attachmentsAt ?: return null
                    val a = readElement(read, at, segmentEnd)?.takeIf { it.id == ID_ATTACHMENTS } ?: return null
                    return pickCover(read, a)
                }
            }
            if (e.size < 0) return null
            pos = e.end
        }
        return null
    }

    private fun seekPosition(read: (Long, Int) -> ByteArray, seekHead: Element): Long? {
        if (seekHead.size !in 0..MAX_SMALL_ELEMENT) return null
        for (seek in children(read, seekHead).filter { it.id == ID_SEEK }) {
            val fields = children(read, seek)
            val id = fields.firstOrNull { it.id == ID_SEEK_ID }?.let { uint(read, it) }
            if (id == ID_ATTACHMENTS) return fields.firstOrNull { it.id == ID_SEEK_POSITION }?.let { uint(read, it) }
        }
        return null
    }

    private fun pickCover(read: (Long, Int) -> ByteArray, attachments: Element): Cover? {
        val covers = children(read, attachments).filter { it.id == ID_ATTACHED_FILE }.mapNotNull { file ->
            val fields = children(read, file)
            val name = fields.firstOrNull { it.id == ID_FILE_NAME }?.let { text(read, it) }.orEmpty()
            val mime = fields.firstOrNull { it.id == ID_FILE_MIME }?.let { text(read, it) }.orEmpty()
            val data = fields.firstOrNull { it.id == ID_FILE_DATA } ?: return@mapNotNull null
            Cover(name, mime, data.dataStart, data.size).takeIf { mime.startsWith("image/") && data.size > 0 }
        }
        return covers.minByOrNull { rank(it.name) }
    }

    // Matroska's names first (cover, then the landscape and small ones), then any picture
    private fun rank(name: String): Int = when (name.substringBeforeLast('.').lowercase(Locale.ROOT)) {
        "cover" -> 0
        "cover_land" -> 1
        "small_cover" -> 2
        "small_cover_land" -> 3
        else -> if (TorrentLogic.posterRank(name) != null) 4 else 5
    }

    private fun children(read: (Long, Int) -> ByteArray, parent: Element): List<Element> {
        val list = mutableListOf<Element>()
        var pos = parent.dataStart
        while (pos < parent.end && list.size < MAX_TOP_LEVEL) {
            val e = readElement(read, pos, parent.end) ?: break
            list += e
            if (e.size < 0) break
            pos = e.end
        }
        return list
    }

    private fun readElement(read: (Long, Int) -> ByteArray, position: Long, limit: Long): Element? {
        val b = read(position, 12)
        if (b.isEmpty()) return null
        val idLength = vintLength(b[0]) ?: return null
        if (idLength > 4 || b.size < idLength + 1) return null
        var id = 0L
        for (i in 0 until idLength) id = (id shl 8) or (b[i].toLong() and 0xFF)
        val sizeLength = vintLength(b[idLength]) ?: return null
        if (b.size < idLength + sizeLength) return null
        var size = (b[idLength].toLong() and 0xFF) and (0xFFL shr sizeLength)
        var allOnes = size == (0xFFL shr sizeLength)
        for (i in 1 until sizeLength) {
            val v = b[idLength + i].toLong() and 0xFF
            size = (size shl 8) or v
            allOnes = allOnes && v == 0xFFL
        }
        val dataStart = position + idLength + sizeLength
        if (dataStart > limit) return null
        return Element(id, dataStart, if (allOnes) -1 else size)
    }

    private fun vintLength(first: Byte): Int? {
        val v = first.toInt() and 0xFF
        for (i in 0 until 8) if (v and (0x80 shr i) != 0) return i + 1
        return null
    }

    private fun uint(read: (Long, Int) -> ByteArray, e: Element): Long? {
        if (e.size !in 1..8) return null
        return read(e.dataStart, e.size.toInt()).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
    }

    private fun text(read: (Long, Int) -> ByteArray, e: Element): String? =
        if (e.size !in 0..1024) null else String(read(e.dataStart, e.size.toInt()), Charsets.UTF_8).trimEnd('\u0000')
}
