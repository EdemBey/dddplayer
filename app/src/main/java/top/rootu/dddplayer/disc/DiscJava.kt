package top.rootu.dddplayer.disc

import android.os.Build
import android.os.Process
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

    private const val VERSION = "1"
    private const val URL = "https://github.com/EdemBey/dddplayer/releases/download/disc-java-$VERSION/disc-java-%s.zip"

    /** ABI to SHA-256 of its archive. */
    private val archives = mapOf(
        "armeabi-v7a" to "6284b1dd7708565591e857591e5ffe0f563b6d88272da8f3f39a79b185d9ae92",
        "arm64-v8a" to "c2955248705eda0c8c2e7606a2862ca18ac4b157127854943d9f2773e150f7b3",
        "x86_64" to "00df99dfae4f501bb1796377fa7007ac83154945327fe11eaafc9387052d3612"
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
        } finally {
            archive.delete()
            unpacked.deleteRecursively()
        }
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
