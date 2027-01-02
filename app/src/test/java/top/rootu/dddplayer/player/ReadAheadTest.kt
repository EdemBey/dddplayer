package top.rootu.dddplayer.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ReadAheadTest {
    private val data = ByteArray(1000) { (it * 7).toByte() }
    private var requests = 0
    private var fails = false
    private val reader = ReadAhead(blockSize = 100) { position, buffer, offset, length ->
        requests++
        if (fails) throw IOException()
        val count = minOf(length, 90, data.size - position.toInt())
        if (count <= 0) -1 else count.also { data.copyInto(buffer, offset, position.toInt(), position.toInt() + it) }
    }

    private fun read(from: Int, length: Int): ByteArray {
        val buffer = ByteArray(length + 3)
        val count = reader.read(from.toLong(), buffer, 3, length, (data.size - from).toLong())
        return if (count < 0) ByteArray(0) else buffer.copyOfRange(3, 3 + count)
    }

    @Test
    fun `small reads in a row give the same bytes with few requests`() {
        var all = ByteArray(0)
        do {
            val next = read(all.size, 9)
            all += next
        } while (next.isNotEmpty())
        assertArrayEquals(data, all)
        assertEquals(13, requests) // 12 blocks, short answers of the server included, and the end
    }

    @Test
    fun `a jump and a step back read the right place`() {
        assertArrayEquals(data.copyOfRange(500, 510), read(500, 10))
        assertArrayEquals(data.copyOfRange(20, 30), read(20, 10))
        assertArrayEquals(data.copyOfRange(505, 515), read(505, 10))
        assertArrayEquals(data.copyOfRange(990, 1000), read(990, 50))
    }

    @Test
    fun `a failed request leaves nothing old behind`() {
        read(0, 10)
        fails = true
        assertThrows(IOException::class.java) { read(300, 10) }
        fails = false
        assertArrayEquals(data.copyOfRange(0, 10), read(0, 10))
        assertArrayEquals(data.copyOfRange(300, 310), read(300, 10))
    }

    @Test
    fun `only reads in a row are taken far ahead`() {
        val asked = ArrayList<Int>()
        val reader = ReadAhead { _, _, _, length -> length.also { asked += it } }
        val buffer = ByteArray(1024)
        var position = 0L
        repeat(1024) { position += reader.read(position, buffer, 0, buffer.size, 1L shl 30) }
        reader.read(50_000_000, buffer, 0, buffer.size, 1L shl 30)
        assertEquals(listOf(64, 128, 256, 512, 512, 64), asked.map { it / 1024 })
    }
}
