package top.rootu.dddplayer.logic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class MkvCoverTest {

    private fun id(v: Long): ByteArray {
        val n = when { v > 0xFFFFFF -> 4; v > 0xFFFF -> 3; v > 0xFF -> 2; else -> 1 }
        return ByteArray(n) { ((v shr (8 * (n - 1 - it))) and 0xFF).toByte() }
    }

    // 8-byte size: 0x01 marker + 7 bytes
    private fun el(id: Long, data: ByteArray): ByteArray {
        val size = ByteArray(8) { if (it == 0) 0x01 else ((data.size.toLong() shr (8 * (7 - it))) and 0xFF).toByte() }
        return id(id) + size + data
    }

    private fun uint(v: Long) = ByteArray(4) { ((v shr (8 * (3 - it))) and 0xFF).toByte() }

    private fun attached(name: String, mime: String, data: ByteArray) =
        el(0x61A7, el(0x466E, name.toByteArray()) + el(0x4660, mime.toByteArray()) + el(0x465C, data))

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)

    private fun mkv(attachmentsBeforeCluster: Boolean): ByteArray {
        val attachments = el(0x1941A469, attached("font.ttf", "font/ttf", byteArrayOf(9, 9)) +
            attached("small_cover.jpg", "image/jpeg", byteArrayOf(7)) + attached("cover.jpg", "image/jpeg", jpeg))
        val info = el(0x1549A966, byteArrayOf(0, 0))
        val cluster = el(0x1F43B675, ByteArray(32))
        val seekHeadLength = el(0x114D9B74, el(0x4DBB, el(0x53AB, uint(0x1941A469)) + el(0x53AC, uint(0)))).size
        val body = if (attachmentsBeforeCluster) info + attachments + cluster else info + cluster + attachments
        val attachmentsAt = (seekHeadLength + if (attachmentsBeforeCluster) info.size else info.size + cluster.size).toLong()
        val seekHead = el(0x114D9B74, el(0x4DBB, el(0x53AB, uint(0x1941A469)) + el(0x53AC, uint(attachmentsAt))))
        val out = ByteArrayOutputStream()
        out.write(el(0x1A45DFA3, byteArrayOf(0x42, 0x86.toByte(), 0x81.toByte(), 1)))
        out.write(el(0x18538067, seekHead + body))
        return out.toByteArray()
    }

    private fun reader(file: ByteArray): (Long, Int) -> ByteArray = { pos, len ->
        file.copyOfRange(pos.toInt().coerceAtMost(file.size), (pos + len).toInt().coerceAtMost(file.size))
    }

    @Test
    fun `cover after the cluster is found through the seek head`() {
        val file = mkv(attachmentsBeforeCluster = false)
        val cover = MkvCover.find(file.size.toLong(), reader(file))!!
        assertEquals("cover.jpg", cover.name)
        assertEquals("image/jpeg", cover.mime)
        assertArrayEquals(jpeg, reader(file)(cover.offset, cover.length.toInt()))
    }

    @Test
    fun `cover before the cluster is read directly`() {
        val file = mkv(attachmentsBeforeCluster = true)
        assertEquals("cover.jpg", MkvCover.find(file.size.toLong(), reader(file))?.name)
    }

    @Test
    fun `not a matroska file`() {
        val file = ByteArray(64) { 0x20 }
        assertNull(MkvCover.find(file.size.toLong(), reader(file)))
    }
}
