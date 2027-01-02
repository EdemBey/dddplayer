package top.rootu.dddplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import top.rootu.dddplayer.disc.DiscEntry
import top.rootu.dddplayer.logic.TorBoxFile

class TorBoxFilesTest {

    private val disc = TorBoxFiles(
        listOf(
            TorBoxFile(1, "Film/BDMV/index.bdmv", "index.bdmv", 3),
            TorBoxFile(2, "Film/BDMV/PLAYLIST/00001.mpls", "00001.mpls", 3),
            TorBoxFile(3, "Film/BDMV/PLAYLIST/00002.mpls", "00002.mpls", 3),
            TorBoxFile(4, "Film/BDMV/STREAM/00001.m2ts", "00001.m2ts", 100),
            TorBoxFile(5, "Film/Extras/a.mkv", "a.mkv", 5)
        ), "Film/BDMV"
    ) { error("Not read here") }

    @Test
    fun foldersAreMadeOfTheNames() {
        assertEquals(
            listOf(DiscEntry("index.bdmv", false, 3), DiscEntry("PLAYLIST", true, 0), DiscEntry("STREAM", true, 0)), disc.list("")
        )
        assertEquals(listOf("00001.mpls", "00002.mpls"), disc.list("playlist/")!!.map { it.name })
        assertEquals(3, disc.file("Playlist/00002.MPLS")!!.id)
        assertNull(disc.list("JAR"))
        assertNull(disc.open("PLAYLIST/00003.mpls"))
    }
}
