package top.rootu.dddplayer.disc

import android.graphics.Bitmap
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * The disc's own Blu-ray menu, run by libbluray (discmenu/disc_menu.c). Once in the life of a process: the Java
 * machine of the disc cannot be started again, so the process ends together with the menu screen.
 *
 * libbluray asks for files and tells its news through messages, both are served by one thread of this class.
 */
class DiscMenuEngine(private val files: DiscFiles, private val listener: Listener) {

    /** Called on a background thread of the engine. */
    interface Listener {
        fun onReady()
        fun onFailed(reason: Int)
        fun onPicture()
        /** Video goes on in this [part]; [cut] means that the previous ones must not be shown any longer. */
        fun onPart(part: Int, cut: Boolean)
        /** The disc waits until everything up to this part has been shown, see [drained]. */
        fun onDrain(part: Int)
        fun onStill(paused: Boolean)
        /** A whole film was chosen, [isMain] if it is the one that plays without the menu. The menu sleeps until [filmDone]. Without a chosen track its PID is 0, subtitles that were turned off are -1. */
        fun onFilm(playlist: Int, isMain: Boolean, startMs: Long, audioPid: Int, subtitlePid: Int)
    }

    private val opened = HashMap<Long, DiscBytes>()
    private var lastId = 0L
    private var started = false
    private val buffer = ByteArray(256 * 1024)

    /** In libbluray paths begin with "BDMV/", but that folder itself may be the root here. */
    private val isInsideBdmv by lazy { files.list("BDMV") == null }

    /** The playlist of the main film. It takes a while: the tables are many. */
    val mainPlaylist: Int? by lazy { DiscReader.readMainTitle(files)?.playlist }

    private fun local(path: String): String {
        val clean = path.replace('\\', '/').trim('/')
        return if (isInsideBdmv) clean.replaceFirst(Regex("^BDMV(/|$)", RegexOption.IGNORE_CASE), "") else clean
    }

    /** @param java the folder of [DiscJava], null if it is not installed: then only menus without Java work */
    fun start(java: File?, data: File, cache: File, language: String, country: String) {
        if (!started) {
            started = true
            Thread({ serve() }, "DiscMenu").start()
        }
        nativeStart(java?.path.orEmpty(), data.path, cache.path, language, country)
    }

    private fun serve() {
        val message = LongArray(5)
        while (true) {
            val path = nativeNext(message)
            val (type, a, b, c, d) = message.toList()
            when (type.toInt()) {
                MSG_LIST, MSG_OPEN, MSG_READ, MSG_CLOSE -> try {
                    answer(type.toInt(), path.orEmpty(), a, b, c.toInt())
                } catch (e: IOException) {
                    Log.w("DiscMenu", "The disc is not read: $path", e)
                    nativeReply(-1, 0, null, null)
                }
                MSG_PICTURE -> listener.onPicture()
                MSG_PART -> listener.onPart(a.toInt(), b != 0L)
                MSG_STILL -> listener.onStill(a != 0L)
                MSG_FILM -> listener.onFilm(a.toInt(), a.toInt() == runCatching { mainPlaylist }.getOrNull(), b, c.toInt(), d.toInt())
                MSG_DRAIN -> listener.onDrain(a.toInt())
                MSG_FAILED -> listener.onFailed(a.toInt())
                MSG_READY -> listener.onReady()
            }
        }
    }

    private fun answer(type: Int, path: String, id: Long, position: Long, length: Int) {
        when (type) {
            MSG_LIST -> {
                val entries = files.list(local(path))
                nativeReply(if (entries == null) -1 else 0, 0, null, entries?.joinToString("\n") { it.name })
            }
            MSG_OPEN -> {
                val file = files.open(local(path)) ?: return nativeReply(-1, 0, null, null)
                opened[++lastId] = file
                nativeReply(lastId, file.size, null, null)
            }
            MSG_READ -> {
                val read = opened[id]?.read(position, buffer, 0, minOf(length, buffer.size)) ?: -1
                nativeReply(read.toLong(), 0, buffer, null)
            }
            MSG_CLOSE -> {
                opened.remove(id)?.close()
                nativeReply(0, 0, null, null)
            }
        }
    }

    /** @param code a BD_VK_* code of libbluray */
    fun key(code: Int) = nativeCommand(CMD_KEY, code, 0)
    fun topMenu() = nativeCommand(CMD_MENU, 0, 0)
    /** In the coordinates of the picture. */
    fun click(x: Int, y: Int) = nativeCommand(CMD_CLICK, x, y)
    fun filmDone() = nativeCommand(CMD_FILM_DONE, 0, 0)
    fun drained(part: Int) = nativeDrained(part)

    /** Bytes of [part]: -1 at its end, 0 if nothing came in a short while. */
    fun read(part: Int, buffer: ByteArray, offset: Int, length: Int): Int = nativeRead(part, buffer, offset, length)

    /** Width and height of the menu, null before it is drawn for the first time. */
    fun pictureSize(): Pair<Int, Int>? = nativePictureSize().takeIf { it != 0L }?.let { (it shr 32).toInt() to it.toInt() }
    fun draw(bitmap: Bitmap, withBackground: Boolean): Boolean = nativePicture(bitmap, withBackground)

    private external fun nativeStart(java: String, data: String, cache: String, language: String, country: String)
    private external fun nativeNext(out: LongArray): String?
    private external fun nativeReply(result: Long, size: Long, data: ByteArray?, names: String?)
    private external fun nativeCommand(type: Int, a: Int, b: Int)
    private external fun nativeDrained(part: Int)
    private external fun nativeRead(part: Int, buffer: ByteArray, offset: Int, length: Int): Int
    private external fun nativePictureSize(): Long
    private external fun nativePicture(bitmap: Bitmap, background: Boolean): Boolean

    companion object {
        /** False on a device whose processor the library is not built for. */
        val isAvailable: Boolean by lazy { runCatching { System.loadLibrary("discmenu") }.isSuccess }

        const val FAIL_JAVA = 3

        // The same numbers are in disc_menu.c
        private const val MSG_LIST = 1
        private const val MSG_OPEN = 2
        private const val MSG_READ = 3
        private const val MSG_CLOSE = 4
        private const val MSG_PICTURE = 5
        private const val MSG_PART = 6
        private const val MSG_STILL = 7
        private const val MSG_FILM = 8
        private const val MSG_DRAIN = 9
        private const val MSG_FAILED = 10
        private const val MSG_READY = 11
        private const val CMD_KEY = 0
        private const val CMD_MENU = 1
        private const val CMD_CLICK = 2
        private const val CMD_FILM_DONE = 3
    }
}
