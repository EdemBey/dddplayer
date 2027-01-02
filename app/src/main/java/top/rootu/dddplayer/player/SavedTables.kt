package top.rootu.dddplayer.player

import top.rootu.dddplayer.disc.DiscBytes
import top.rootu.dddplayer.disc.DiscEntry
import top.rootu.dddplayer.disc.DiscFiles
import top.rootu.dddplayer.disc.LocalBytes
import top.rootu.dddplayer.disc.splitDiscPath
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException

/**
 * Small files of a [disc] on a server. A menu reads a thousand of them one by one, and every one costs a few round trips:
 * here they are fetched several at once and stay in [cache] for the next time and for the other process.
 *
 * @param download saves the file at a path, called on several threads
 */
internal class SavedTables(
    private val disc: DiscFiles,
    private val cache: File,
    private val download: (path: String, target: File) -> Unit = { path, target -> copy(disc, path, target) }
) : DiscFiles {

    // The Java machine of a menu starts at the same time, and a TV box has few cores
    private val pool = Executors.newFixedThreadPool(THREADS) {
        Thread(it, "DiscTables").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private val saved = ConcurrentHashMap<String, FutureTask<File>>()
    private val begun = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val lists = ConcurrentHashMap<String, List<DiscEntry>>()

    override fun list(path: String): List<DiscEntry>? {
        val key = key(path) ?: return null
        return lists[key] ?: disc.list(path)?.also { lists[key] = it }
    }

    override fun open(path: String): DiscBytes? {
        val key = key(path) ?: return null
        val folder = key.substringBeforeLast('/', "")
        val siblings = list(folder) ?: return null
        val entry = siblings.find { !it.isDirectory && it.name.equals(key.substringAfterLast('/'), ignoreCase = true) } ?: return null
        if (!isTable(entry)) return disc.open(path)
        val task = task(folder, entry)
        if (begun.add(folder)) siblings.forEach { if (isTable(it)) saveLater(folder, it) }
        return try {
            // It may be far in the queue: then it is fetched right here
            task.run()
            LocalBytes(task.get())
        } catch (_: ExecutionException) {
            // It failed now or long ago in the background, or there is no room for it: read it without the cache
            saved.remove(join(folder, entry.name), task)
            disc.open(path)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException(e)
        } catch (e: CancellationException) {
            throw IOException(e)
        }
    }

    /** Fetches everything a menu may need, while the disc shows its logos. */
    fun saveAll() = inPool { saveFolder(if (list("BDMV") != null) "bdmv" else "") }

    private fun saveFolder(folder: String) {
        list(folder)?.forEach { entry ->
            if (!entry.isDirectory) {
                if (isTable(entry)) saveLater(folder, entry)
            } else if (entry.name.uppercase() !in NOT_FOR_MENU) {
                inPool { saveFolder(join(folder, entry.name)) }
            }
        }
    }

    private fun saveLater(folder: String, entry: DiscEntry) {
        if (saved.containsKey(join(folder, entry.name))) return
        val task = task(folder, entry)
        inPool { task.run() }
    }

    private fun inPool(action: () -> Unit) {
        try {
            pool.execute {
                try {
                    action()
                } catch (_: IOException) {
                    // Whoever needs the file asks for it again and gets the error
                }
            }
        } catch (_: RejectedExecutionException) {
            // Closed
        }
    }

    private fun task(folder: String, entry: DiscEntry): FutureTask<File> {
        val path = join(folder, entry.name)
        val new = FutureTask { save(path, entry) }
        return saved.putIfAbsent(path, new) ?: new
    }

    private fun save(path: String, entry: DiscEntry): File {
        val target = File(cache, UUID.nameUUIDFromBytes("$path|${entry.size}|${entry.modified}".toByteArray()).toString())
        if (target.exists() && target.length() == entry.size) return target
        cache.mkdirs()
        // Not while it is written: there it looks like a failure of the network, which is tried again and again
        if (cache.usableSpace < entry.size) throw IOException("No room for $path")
        // The menu and the player read the same disc in two processes
        val part = File.createTempFile("part", null, cache)
        try {
            download(path, part)
            if (part.length() != entry.size) throw IOException("$path is not whole")
            if (!part.renameTo(target)) throw IOException("Cannot save $target")
        } finally {
            part.delete()
        }
        return target
    }

    private fun key(path: String): String? = splitDiscPath(path)?.joinToString("/")?.lowercase()

    private fun join(folder: String, name: String) = (if (folder.isEmpty()) name else "$folder/$name").lowercase()

    private fun isTable(entry: DiscEntry) = !entry.isDirectory && entry.size <= MAX_TABLE &&
        !entry.name.endsWith(".m2ts", ignoreCase = true) && !entry.name.endsWith(".vob", ignoreCase = true)

    override fun close() {
        pool.shutdownNow()
        // Those who wait for a file must not wait forever
        saved.values.forEach { it.cancel(true) }
        disc.close()
    }

    private companion object {
        // A picture with the buttons of a Java menu is 2-4 MB
        const val MAX_TABLE = 8 * 1024 * 1024L
        const val THREADS = 6
        val NOT_FOR_MENU = setOf("STREAM", "BACKUP")

        fun copy(disc: DiscFiles, path: String, target: File) {
            val file = disc.open(path) ?: throw IOException("No $path")
            file.use { from ->
                target.outputStream().use { to ->
                    val buffer = ByteArray(64 * 1024)
                    var position = 0L
                    while (true) {
                        val read = from.read(position, buffer, 0, buffer.size)
                        if (read <= 0) break
                        to.write(buffer, 0, read)
                        position += read
                    }
                }
            }
        }
    }
}
