package top.rootu.dddplayer.disc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class DiscFilesTest {
    private class MemoryImage(data: ByteArray) : DiscBytes {
        private val data = data
        var closes = 0
        var reads = 0
        override val size: Long get() = data.size.toLong()
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (position < 0 || position >= data.size) return -1
            if (length == 0) return 0
            reads++
            val n = minOf(length.toLong(), data.size - position, 1024L).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, n)
            return n
        }
        override fun close() { closes++ }
    }

    private fun readAll(b: DiscBytes): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(3)
        var pos = 0L
        while (true) {
            val n = b.read(pos, buf, 0, buf.size)
            if (n <= 0) break
            out.write(buf, 0, n)
            pos += n
        }
        return out.toByteArray()
    }

    @Test
    fun localFilesAndBytes() {
        val dir = File(System.getProperty("java.io.tmpdir"), "ddd-disc-test-${System.nanoTime()}")
        val sub = File(dir, "VIDEO_TS")
        assertTrue(sub.mkdirs() || sub.exists())
        val f = File(sub, "VTS_01_1.VOB")
        f.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        try {
            val files = LocalFiles(dir)
            val entries = files.list("video_ts")
            assertNotNull(entries)
            assertEquals(1, entries!!.size)
            assertEquals("VTS_01_1.VOB", entries[0].name)
            assertEquals(5L, entries[0].size)
            assertNull(files.list("missing"))
            assertNull(files.list("../foo"))
            val bytes = files.open("video_ts/vts_01_1.vob")
            assertNotNull(bytes)
            assertEquals(5L, bytes!!.size)
            val buf = ByteArray(3)
            assertEquals(3, bytes.read(1, buf, 0, 3))
            assertArrayEquals(byteArrayOf(2, 3, 4), buf)
            assertEquals(1, bytes.read(4, buf, 0, 3))
            assertEquals(-1, bytes.read(5, buf, 0, 1))
            bytes.close()
            bytes.close()
            try {
                bytes.read(0, buf, 0, 1)
                throw AssertionError("read after close")
            } catch (_: IOException) {
            }
            assertNotNull(files.open("VIDEO_TS/VTS_01_1.VOB"))
            files.close()
            try {
                files.list("")
                throw AssertionError("list after close")
            } catch (_: IOException) {
            }
        } finally {
            f.delete()
            sub.delete()
            dir.delete()
        }
    }

    @Test
    fun udf1ShortLongSparseAndEmbedded() {
        val image = MemoryImage(TestDiscs.buildUdf(metadata = false))
        val files = IsoFiles(image)
        val root = files.list("")
        assertNotNull(root)
        assertEquals(setOf("HELLO.TXT", "LONG.BIN", "SPARSE.BIN", "EMBED.TXT"),
            root!!.map { it.name }.toSet())
        assertEquals(10L, root.first { it.name == "HELLO.TXT" }.size)

        val hello = files.open("hello.txt")!!
        assertEquals("Hello UDF!", String(readAll(hello)))
        hello.close()
        assertEquals(0, image.closes)

        val long = files.open("LONG.BIN")!!
        assertEquals("AAAABBBB", String(readAll(long)))
        long.close()

        val sparse = files.open("SPARSE.BIN")!!
        assertArrayEquals("WXYZ\u0000\u0000\u0000\u0000".toByteArray(), readAll(sparse))
        sparse.close()

        val embed = files.open("embed.txt")!!
        assertEquals("EMBEDDED", String(readAll(embed)))
        embed.close()

        assertNull(files.open("NOPE.TXT"))
        assertNull(files.list("../x"))
        files.close()
        assertTrue(image.closes >= 1)
        files.close()
    }

    @Test
    fun udf2MetadataAndMirrorFallback() {
        for (broken in listOf(false, true)) {
            val image = MemoryImage(TestDiscs.buildUdf(metadata = true, brokenPrimary = broken))
            val files = IsoFiles(image)
            val root = files.list("")
            assertNotNull(root)
            assertEquals(1, root!!.size)
            assertEquals("DATA.BIN", root[0].name)
            assertEquals(8L, root[0].size)
            val data = files.open("data.bin")!!
            assertEquals("META OK!", String(readAll(data)))
            data.close()
            files.close()
        }
    }

    @Test
    fun iso9660Fallback() {
        val content = "ISO 9660".toByteArray()
        val image = MemoryImage(TestDiscs.buildIso(content))
        val files = IsoFiles(image)
        val root = files.list("")
        assertNotNull(root)
        assertEquals(1, root!!.size)
        assertEquals("FILE.TXT", root[0].name)
        assertEquals(content.size.toLong(), root[0].size)
        val file = files.open("file.txt")!!
        assertArrayEquals(content, readAll(file))
        file.close()
        files.close()
    }

    @Test
    fun aFileOfACutImageEndsAtTheCut() {
        val content = ByteArray(10_000) { 7 }
        val image = TestDiscs.buildIso(content)
        val cut = image.copyOf(23 * 2048)
        val files = IsoFiles(MemoryImage(cut))
        val name = files.list("")!!.first { !it.isDirectory }.name
        val file = files.open(name)!!
        assertEquals(4096L, file.size)
        assertArrayEquals(content.copyOf(4096), readAll(file))
    }

    @Test
    fun malformedImagesDoNotThrow() {
        val empty = MemoryImage(ByteArray(1024))
        val f1 = IsoFiles(empty)
        assertNull(f1.list(""))
        assertNull(f1.open("x"))
        f1.close()

        val zeros = MemoryImage(ByteArray(700 * 2048))
        val f2 = IsoFiles(zeros)
        assertNull(f2.list(""))
        assertNull(f2.open("anything"))
        f2.close()
    }

    @Test
    fun allocationExtentContinuation() {
        val img = TestDiscs.buildUdf(metadata = false)
        val fe = 69 * 2048 // LONG.BIN FE at partition block 5 (absolute 64 + 5)
        // Replace its two short_ads with one continuation to AED at partition block 12.
        TestDiscs.le32(img, fe + 172, 8)
        TestDiscs.le32(img, fe + 176, 3L shl 30)
        TestDiscs.le32(img, fe + 180, 12)
        val aed = (64 + 12) * 2048
        TestDiscs.le16(img, aed, 258)
        TestDiscs.le32(img, aed + 20, 16)
        TestDiscs.le32(img, aed + 24, 4)
        TestDiscs.le32(img, aed + 28, 6)
        TestDiscs.le32(img, aed + 32, 4)
        TestDiscs.le32(img, aed + 36, 7)
        val files = IsoFiles(MemoryImage(img))
        val long = files.open("LONG.BIN")!!
        assertEquals("AAAABBBB", String(readAll(long)))
        long.close()
        files.close()
    }

    @Test
    fun cyclicAllocationContinuationTerminates() {
        val img = TestDiscs.buildUdf(metadata = false)
        // LONG.BIN file entry at partition block 5 (absolute sector 69): point its
        // first allocation descriptor at its own block as a continuation.
        val fe = 69 * 2048
        TestDiscs.le32(img, fe + 176, 3L shl 30)
        TestDiscs.le32(img, fe + 180, 5L)
        val files = IsoFiles(MemoryImage(img))
        assertNull(files.open("LONG.BIN"))
        files.close()
    }
}
