package top.rootu.dddplayer.logic

/** Tells discs from other videos by name: an image, or the folder where a disc keeps its films. */
object DiscLogic {

    private val FOLDERS = setOf("bdmv", "video_ts")

    fun isImage(name: String): Boolean = name.endsWith(".iso", ignoreCase = true)

    fun isDiscFolder(name: String): Boolean = name.lowercase() in FOLDERS

    /** Whether a disc folder with these files has the table its film is found by. Without it only separate files can be played. */
    fun hasIndex(files: List<String>): Boolean =
        files.any { it.equals("PLAYLIST", ignoreCase = true) || it.equals("VIDEO_TS.IFO", ignoreCase = true) }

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
