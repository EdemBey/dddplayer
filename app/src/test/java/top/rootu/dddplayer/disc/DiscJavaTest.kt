package top.rootu.dddplayer.disc

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
class DiscJavaTest {

    private val dir = Files.createTempDirectory("ddd-disc-java").toFile()
    private val filesDir = File(dir, "files").apply { mkdirs() }
    private val cacheDir = File(dir, "cache").apply { mkdirs() }
    private val target = File(filesDir, "disc-java-1")

    @After
    fun clean() {
        dir.deleteRecursively()
    }

    private fun zip(vararg files: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            for ((name, text) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
            }
        }
    }.toByteArray()

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun install(answer: ByteArray, sha256: String = sha256(answer), code: Int = 200, onProgress: (Int) -> Unit = {}) {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(answer.toResponseBody()).build()
        }.build()
        DiscJava.install(target, cacheDir, "http://example.com/a.zip", sha256, client, onProgress)
    }

    /** Nothing is left that could be taken for an installed Java. */
    private fun assertNothingLeft() {
        assertArrayEquals(emptyArray<String>(), filesDir.list())
        assertArrayEquals(emptyArray<String>(), cacheDir.list())
    }

    @Test
    fun theArchiveIsUnpackedInPlaceOfTheOldOne() {
        File(target, "old").apply { parentFile!!.mkdirs() }.writeText("old")
        File(filesDir, "disc-java-0/jre").mkdirs()
        val progress = mutableListOf<Int>()
        install(zip("lib/server/libjvm.so" to "jvm", "release" to "17")) { progress += it }
        assertEquals("jvm", File(target, "lib/server/libjvm.so").readText())
        assertFalse(File(target, "old").exists())
        assertArrayEquals(arrayOf(target.name), filesDir.list())
        assertArrayEquals(emptyArray<String>(), cacheDir.list())
        assertEquals(100, progress.last())
    }

    @Test
    fun aChangedArchiveIsNotUnpacked() {
        assertThrows(IOException::class.java) { install(zip("release" to "17"), sha256 = sha256(ByteArray(1))) }
        assertNothingLeft()
    }

    @Test
    fun anErrorOfTheServerIsReported() {
        assertThrows(IOException::class.java) { install(ByteArray(0), code = 404) }
        assertNothingLeft()
    }

    @Test
    fun aFileOutsideTheFolderIsRefused() {
        assertThrows(IOException::class.java) { install(zip("../evil" to "x")) }
        assertNothingLeft()
    }

    @Test
    fun aFailedSnapshotIsNotMadeAgain() {
        val server = File(target, "jre/lib/server").apply { mkdirs() }
        DiscJava.prepare(target, File(dir, "no such program"))
        // Java ignores an empty file
        assertArrayEquals(arrayOf("classes.jsa"), server.list())
        assertEquals(0L, File(server, "classes.jsa").length())
    }

    @Test
    fun aReadySnapshotStays() {
        val snapshot = File(target, "jre/lib/server/classes.jsa").apply { parentFile!!.mkdirs(); writeText("ready") }
        DiscJava.prepare(target, File(dir, "no such program"))
        assertEquals("ready", snapshot.readText())
    }
}
