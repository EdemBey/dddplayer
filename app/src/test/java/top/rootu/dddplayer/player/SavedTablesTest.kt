package top.rootu.dddplayer.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import top.rootu.dddplayer.disc.DiscBytes
import top.rootu.dddplayer.disc.DiscFiles
import top.rootu.dddplayer.disc.LocalFiles
import java.io.File
import java.nio.file.Files
import java.util.Collections

class SavedTablesTest {

    private val temp = Files.createTempDirectory("ddd-tables").toFile()
    private val cache = File(temp, "cache")
    private val opened = Collections.synchronizedList(ArrayList<String>())
    private val local = LocalFiles(File(temp, "disc"))
    private val server = object : DiscFiles by local {
        override fun open(path: String): DiscBytes? = local.open(path)?.also { opened += path.lowercase() }
        override fun close() = Unit
    }

    init {
        for (path in listOf("index.bdmv", "PLAYLIST/1.mpls", "PLAYLIST/2.mpls", "JAR/a/b/c.png", "STREAM/1.m2ts", "BACKUP/index.bdmv")) {
            File(temp, "disc/BDMV/$path").apply { parentFile!!.mkdirs() }.writeText("text of $path")
        }
    }

    @After
    fun clean() {
        temp.deleteRecursively()
    }

    private fun DiscFiles.text(path: String): String = open(path)!!.use { file ->
        ByteArray(file.size.toInt()).also { file.read(0, it, 0, it.size) }.decodeToString()
    }

    private fun waitFor(count: Int) {
        val end = System.currentTimeMillis() + 5000
        while ((cache.list().orEmpty().count { !it.startsWith("part") }) < count && System.currentTimeMillis() < end) Thread.sleep(5)
    }

    @Test
    fun tablesAreFetchedOnceAndVideoIsNotKept() {
        SavedTables(server, cache).use { disc ->
            assertEquals("text of PLAYLIST/1.mpls", disc.text("BDMV/PLAYLIST/1.MPLS"))
            assertEquals("text of STREAM/1.m2ts", disc.text("BDMV/STREAM/1.m2ts"))
            assertNull(disc.open("BDMV/PLAYLIST/3.mpls"))
            waitFor(2)
        }
        opened.clear()
        SavedTables(server, cache).use { assertEquals("text of PLAYLIST/2.mpls", it.text("BDMV/PLAYLIST/2.mpls")) }
        assertEquals(emptyList<String>(), opened)
    }

    @Test
    fun everythingForTheMenuIsFetchedAhead() {
        SavedTables(server, cache).use { disc ->
            disc.saveAll()
            waitFor(4)
        }
        assertEquals(listOf("bdmv/index.bdmv", "bdmv/jar/a/b/c.png", "bdmv/playlist/1.mpls", "bdmv/playlist/2.mpls"), opened.sorted())
    }

    @Test
    fun anotherDiscAtTheSamePlaceIsReadAgain() {
        SavedTables(server, cache).use { it.text("BDMV/index.bdmv") }
        File(temp, "disc/BDMV/index.bdmv").writeText("another disc is here")
        SavedTables(server, cache).use { assertEquals("another disc is here", it.text("BDMV/index.bdmv")) }
    }

    @Test
    fun anUnfinishedFileIsNotKeptAndIsAskedForAgain() {
        var isWhole = false
        SavedTables(server, cache, { path, target -> target.writeText(if (isWhole) "text of index.bdmv" else "?") }).use { disc ->
            // It is read from the disc itself
            assertEquals("text of index.bdmv", disc.text("BDMV/index.bdmv"))
            assertEquals(listOf("bdmv/index.bdmv"), opened)
            assertEquals(0, cache.list()!!.size)
            isWhole = true
            assertEquals("text of index.bdmv", disc.text("BDMV/index.bdmv"))
            assertEquals(1, opened.size)
        }
    }
}
