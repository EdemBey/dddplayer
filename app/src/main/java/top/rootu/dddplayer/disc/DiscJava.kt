package top.rootu.dddplayer.disc

import android.os.Build
import android.os.Process
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * The Java machine for menus written in Java (BD-J), as most of them are. It is too big for the APK and few people
 * need it, so it is downloaded once, on the first such disc. Built by discmenu/build.sh.
 */
object DiscJava {

    private const val VERSION = "2"
    private const val URL = "https://github.com/EdemBey/dddplayer/releases/download/disc-java-$VERSION/disc-java-%s.zip"

    /** ABI to SHA-256 of its archive. */
    private val archives = mapOf(
        "armeabi-v7a" to "473e5625aebf342cee0e29d4c063fdb4071de137c266b2e6f3165d8935ab5d72",
        "arm64-v8a" to "1c775f7c09f1ad98ec8175edd844e57c6042a7f1ad75c431f901ae4fadac863b",
        "x86_64" to "9c6518909a07143984b25f9b78cdda10d355940251d2dab7267b2697e3413404"
    )

    private val abi: String
        get() = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS.first() else Build.SUPPORTED_32_BIT_ABIS.first()

    val isSupported: Boolean get() = abi in archives

    private fun folder(filesDir: File) = File(filesDir, "disc-java-$VERSION")

    fun installed(filesDir: File): File? = folder(filesDir).takeIf { it.isDirectory }

    /** Not for the main thread. Unfinished files stay in [cacheDir] if the process is killed. [onProgress] gets percents. */
    @Throws(IOException::class)
    fun install(filesDir: File, cacheDir: File, client: OkHttpClient, onProgress: (Int) -> Unit) =
        install(folder(filesDir), cacheDir, URL.format(abi), archives.getValue(abi), client, onProgress)

    /** One at a time: an abandoned one may still be at work on the same files. */
    @Synchronized
    internal fun install(target: File, cacheDir: File, url: String, sha256: String, client: OkHttpClient, onProgress: (Int) -> Unit) {
        val archive = File(cacheDir, "disc-java.zip")
        val unpacked = File(cacheDir, "disc-java")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val length = response.body.contentLength()
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                archive.outputStream().use { output ->
                    val input = response.body.byteStream()
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        done += read
                        if (length > 0) onProgress((done * 100 / length).toInt())
                    }
                }
            }
            // Its libraries are loaded into the app, so nothing but the known archive will do
            if (digest.digest().joinToString("") { "%02x".format(it) } != sha256) throw IOException("Wrong checksum")
            unpacked.deleteRecursively()
            unzip(archive, unpacked)
            target.deleteRecursively()
            if (!unpacked.renameTo(target)) throw IOException("Cannot move to $target")
            // The previous versions, 60-100 MB each
            target.parentFile?.listFiles().orEmpty().forEach { if (it.name.startsWith("disc-java-") && it != target) it.deleteRecursively() }
        } finally {
            archive.delete()
            unpacked.deleteRecursively()
        }
    }

    /**
     * Java starts twice as fast from a snapshot of its classes. The snapshot fits only this very device, so it is made
     * here, once, in a few seconds. Not for the main thread. [program] is discmenu/java_snapshot.c.
     */
    fun prepare(java: File, program: File) {
        val server = File(java, "jre/lib/server")
        val snapshot = File(server, "classes.jsa")
        if (snapshot.exists()) return
        val part = File(server, "classes.tmp")
        part.delete()
        val isMade = try {
            ProcessBuilder(program.path, File(java, "jre").path, part.path).start().waitFor() == 0
        } catch (_: IOException) {
            false
        }
        if (isMade && part.renameTo(snapshot)) return
        part.delete()
        Log.w("DiscMenu", "No snapshot of Java, it will start slower")
        // Java ignores an empty one, and the next time nobody waits for the same failure
        runCatching { snapshot.createNewFile() }
    }

    private fun unzip(archive: File, target: File) {
        val root = target.canonicalPath + File.separator
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val file = File(target, entry.name)
                if (!file.canonicalPath.startsWith(root)) throw IOException("Bad path ${entry.name}")
                if (entry.isDirectory) {
                    file.mkdirs()
                } else {
                    file.parentFile?.mkdirs()
                    file.outputStream().use { zip.copyTo(it) }
                }
            }
        }
    }
}
