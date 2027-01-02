package top.rootu.dddplayer.player

import top.rootu.dddplayer.disc.DiscBytes
import top.rootu.dddplayer.disc.DiscEntry
import top.rootu.dddplayer.disc.DiscFiles
import top.rootu.dddplayer.disc.splitDiscPath
import top.rootu.dddplayer.logic.TorBoxFile

/**
 * A disc folder inside a TorBox torrent. There is no folder on the server, only files with long names.
 *
 * @param root the disc folder in the names of [files]
 * @param stream random access to a file
 */
internal class TorBoxFiles(files: List<TorBoxFile>, root: String, private val stream: (TorBoxFile) -> DiscBytes) : DiscFiles {

    /** By the path from the disc folder in lower case. */
    private val byPath = files.mapNotNull { file ->
        val path = splitDiscPath(file.sortPath)?.joinToString("/") ?: return@mapNotNull null
        if (path.startsWith("$root/", ignoreCase = true)) path.drop(root.length + 1) to file else null
    }.associateBy { it.first.lowercase() }

    override fun list(path: String): List<DiscEntry>? {
        val folder = key(path) ?: return null
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        return byPath.filterKeys { it.startsWith(prefix) }.values.map { (name, file) ->
            val rest = name.drop(prefix.length)
            val isFolder = '/' in rest
            DiscEntry(rest.substringBefore('/'), isFolder, if (isFolder) 0 else file.size)
        }.distinctBy { it.name.lowercase() }.sortedBy { it.name.lowercase() }.ifEmpty { null }
    }

    fun file(path: String): TorBoxFile? = byPath[key(path)]?.second

    override fun open(path: String): DiscBytes? = file(path)?.let(stream)

    private fun key(path: String): String? = splitDiscPath(path)?.joinToString("/")?.lowercase()

    override fun close() = Unit
}
