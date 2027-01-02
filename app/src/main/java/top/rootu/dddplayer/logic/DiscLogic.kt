package top.rootu.dddplayer.logic

import android.view.KeyEvent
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
        val hasFolders = listOf("file", "smb", TorBoxLogic.SCHEME).any { it.equals(scheme, ignoreCase = true) }
        return hasFolders && isDiscFolder(name)
    }

    /** A playlist that is not the main film of the disc is named after "#" in its address. */
    fun playlistFragment(playlist: Int): String = playlist.toString().padStart(5, '0')

    /** The BD_VK_* code of libbluray for a key of the remote, null if the disc knows no such key. */
    fun menuKey(keyCode: Int): Int? = when (keyCode) {
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_0
        KeyEvent.KEYCODE_MENU -> 11 // the pop-up menu
        KeyEvent.KEYCODE_DPAD_UP -> 12
        KeyEvent.KEYCODE_DPAD_DOWN -> 13
        KeyEvent.KEYCODE_DPAD_LEFT -> 14
        KeyEvent.KEYCODE_DPAD_RIGHT -> 15
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> 16
        KeyEvent.KEYCODE_PROG_RED -> 403
        KeyEvent.KEYCODE_PROG_GREEN -> 404
        KeyEvent.KEYCODE_PROG_YELLOW -> 405
        KeyEvent.KEYCODE_PROG_BLUE -> 406
        else -> null
    }

    /** A disc folder is called the same on every disc: the folder around it goes before, as the name of a file before its extension. */
    fun fileName(name: String, parentName: String): String =
        if (isDiscFolder(name) && parentName.isNotEmpty()) "$parentName.$name" else name
}
