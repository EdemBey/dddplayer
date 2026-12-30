package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DataSourceBytesTest {

    private val data = ByteArray(2_000_000) { (it * 31 + it / 251).toByte() }
    private val opens = ArrayList<Long>()

    private inner class Server(private val ranges: Boolean) : DataSource {
        private var position = 0

        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            opens.add(dataSpec.position)
            position = dataSpec.position.toInt()
            return data.size - dataSpec.position
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position == data.size) return -1
            val count = minOf(length, data.size - position, 7000)
            System.arraycopy(data, position, buffer, offset, count)
            position += count
            return count
        }

        override fun getUri(): Uri = Uri.parse("http://host/film.iso")
        override fun getResponseHeaders() =
            if (ranges) mapOf("content-range" to listOf("bytes")) else emptyMap<String, List<String>>()
        override fun close() = Unit
    }

    private fun bytes(ranges: Boolean = true) =
        DataSourceBytes(Uri.parse("http://host/film.iso"), { Server(ranges) }, "no ranges")

    private fun check(bytes: DataSourceBytes, position: Int, length: Int) {
        val out = ByteArray(length)
        var done = 0
        while (done < length) done += bytes.read((position + done).toLong(), out, done, length - done)
        assertArrayEquals(data.copyOfRange(position, position + length), out)
    }

    @Test
    fun `close reads share a connection`() {
        val bytes = bytes()
        assertEquals(data.size.toLong(), bytes.size)
        for (position in listOf(32_768, 70_000, 10, 300_000, 69_000, 500_000, 65_530)) check(bytes, position, 100)
        assertEquals(listOf(1L, 0L), opens)
        check(bytes, 1_900_000, 100_000)
        assertEquals(3, opens.size)
        // Short steps back, as a search by time makes them
        for (position in 1_700_000 downTo 1_500_000 step 40_000) check(bytes, position, 100)
        assertEquals(4, opens.size)
        assertEquals(-1, bytes.read(data.size.toLong(), ByteArray(1), 0, 1))
    }

    @Test
    fun `a server without ranges is refused at once`() {
        val error = assertThrows(DataSourceException::class.java) { bytes(ranges = false) }
        assertEquals("no ranges", error.message)
        assertEquals(listOf(1L), opens)
    }
}
