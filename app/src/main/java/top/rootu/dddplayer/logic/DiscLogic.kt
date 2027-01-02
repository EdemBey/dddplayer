package top.rootu.dddplayer.logic

import java.util.Locale

/** Tells discs from other videos by name: an image, or the folder where a disc keeps its films. */
object DiscLogic {

    /** What discs and the programs that copy them keep next to the films. */
    private val serviceFolders = setOf("CERTIFICATE", "AACS", "MAKEMKV", "ANY!", "AUDIO_TS", "JACKET_P", "@EADIR")

    private val FOLDERS = setOf("bdmv", "video_ts")

    fun isImage(name: String): Boolean = name.endsWith(".iso", ignoreCase = true)

    fun isDiscFolder(name: String): Boolean = name.lowercase() in FOLDERS

    /** Whether a disc folder with these files has the table its film is found by. Without it only separate files can be played. */
    fun hasIndex(files: List<String>): Boolean =
        files.any { it.equals("PLAYLIST", ignoreCase = true) || it.equals("VIDEO_TS.IFO", ignoreCase = true) }

    /**
     * The disc folder to show in place of the folder around it ("Film/BDMV"), null if it should stay a folder:
     * whatever lies next to the disc would become hidden.
     */
    fun discInside(folders: List<String>, files: List<String>): String? {
        val disc = folders.singleOrNull { isDiscFolder(it) } ?: return null
        val others = folders.any { it != disc && !it.startsWith(".") && it.uppercase(Locale.ROOT) !in serviceFolders }
        val media = files.any { FileBrowserLogic.isVideo(it) || FileBrowserLogic.isAudio(it) || FileBrowserLogic.isPlaylist(it) }
        return disc.takeIf { !others && !media }
    }

    /** @param name the last segment of the video's address */
    fun isDisc(scheme: String?, name: String?): Boolean {
        if (name == null) return false
        if (isImage(name)) return true
        // Folders can be listed only here
        val hasFolders = scheme.equals("file", ignoreCase = true) || scheme.equals("smb", ignoreCase = true)
        return hasFolders && isDiscFolder(name)
    }

    /** A disc folder is called the same on every disc: the folder around it goes before, as the name of a file before its extension. */
    fun fileName(name: String, parentName: String): String =
        if (isDiscFolder(name) && parentName.isNotEmpty()) "$parentName.$name" else name
}
