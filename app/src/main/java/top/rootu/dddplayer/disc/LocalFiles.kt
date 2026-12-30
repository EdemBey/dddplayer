package top.rootu.dddplayer.disc

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Splits a disc path, rejecting "..". Empty list is the disc root. */
internal fun splitDiscPath(path: String): List<String>? {
    val parts = ArrayList<String>()
    for (part in path.split('/', '\\')) {
        if (part.isEmpty() || part == ".") continue
        if (part == "..") return null
        parts.add(part)
    }
    return parts
}

/** Case-insensitive access to a folder on the local file system. */
class LocalFiles(private val root: File) : DiscFiles {
    @Volatile
    private var closed = false

    private fun checkOpen() {
        if (closed) throw IOException("Closed")
    }

    private fun resolve(parts: List<String>): File? {
        var current = root
        if (!current.exists()) return null
        for (part in parts) {
            val children = current.listFiles() ?: return null
            current = children.firstOrNull { it.name == part }
                ?: children.firstOrNull { it.name.equals(part, ignoreCase = true) }
                ?: return null
        }
        return current
    }

    @Throws(IOException::class)
    override fun list(path: String): List<DiscEntry>? {
        checkOpen()
        val parts = splitDiscPath(path) ?: return null
        val dir = resolve(parts) ?: return null
        if (!dir.isDirectory) return null
        val children = dir.listFiles() ?: return null
        return children.map {
            DiscEntry(it.name, it.isDirectory, if (it.isDirectory) 0L else it.length())
        }.sortedBy { it.name.lowercase() }
    }

    @Throws(IOException::class)
    override fun open(path: String): DiscBytes? {
        checkOpen()
        val parts = splitDiscPath(path) ?: return null
        val file = resolve(parts) ?: return null
        if (!file.isFile) return null
        return LocalBytes(file)
    }

    override fun close() {
        closed = true
    }
}

/** Random access to a local file; safe to close from another thread. */
class LocalBytes(file: File) : DiscBytes {
    private val lock = Any()
    private val raf = RandomAccessFile(file, "r")
    private var closed = false
    override val size: Long = raf.length()

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        synchronized(lock) {
            if (closed) throw IOException("Closed")
            if (position < 0) throw IOException("Negative position")
            if (offset < 0 || length < 0 || offset > buffer.size - length) {
                throw IndexOutOfBoundsException("offset=$offset length=$length size=${buffer.size}")
            }
            if (length == 0) return 0
            if (position >= size) return -1
            val want = minOf(length.toLong(), size - position).toInt()
            raf.seek(position)
            val n = raf.read(buffer, offset, want)
            return if (n < 0) -1 else n
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            raf.close()
        }
    }
}
