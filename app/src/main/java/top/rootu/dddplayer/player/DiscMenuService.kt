package top.rootu.dddplayer.player

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.OkHttpClient
import top.rootu.dddplayer.R
import top.rootu.dddplayer.disc.DiscFiles
import top.rootu.dddplayer.disc.DiscJava
import top.rootu.dddplayer.disc.DiscMenuEngine
import top.rootu.dddplayer.disc.IDiscMenu
import top.rootu.dddplayer.disc.IDiscMenuListener
import top.rootu.dddplayer.utils.LegacyTls.withLegacyTrust
import java.io.File
import kotlin.concurrent.thread

/** Runs the menu of a disc in a process of its own, which ends together with the menu, see [DiscMenuEngine]. The screen is the player's. */
@UnstableApi
class DiscMenuService : Service() {

    private var isTaken = false
    private var language = ""
    private var country = ""
    @Volatile private var engine: DiscMenuEngine? = null
    private var bitmap: Bitmap? = null

    override fun onBind(intent: Intent): IBinder = binder

    override fun onUnbind(intent: Intent): Boolean {
        Process.killProcess(Process.myPid())
        return false
    }

    private val binder = object : IDiscMenu.Stub() {
        @Synchronized
        override fun open(disc: Uri, language: String, country: String, listener: IDiscMenuListener) {
            // The last menu has not been let go yet. The system starts the process again for the new one
            if (isTaken) Process.killProcess(Process.myPid())
            isTaken = true
            this@DiscMenuService.language = language
            this@DiscMenuService.country = country
            thread(name = "DiscOpen") {
                val files = runCatching { openWithMenu(disc) }.onFailure { Log.w(TAG, "The disc is not opened", it) }.getOrNull()
                if (files == null || !DiscMenuEngine.isAvailable) return@thread tell { listener.onFailed(0) }
                engine = DiscMenuEngine(files, News(listener, (files as? SavedTables)?.takeIf { disc.scheme == "smb" }))
                startEngine()
            }
        }

        override fun start() = startEngine()
        override fun key(code: Int) { engine?.key(code) }
        override fun topMenu() { engine?.topMenu() }
        override fun click(x: Int, y: Int) { engine?.click(x, y) }
        override fun filmDone() { engine?.filmDone() }
        // The keys wait for the end of this call
        override fun findFilm() { thread(name = "DiscFilm") { engine?.let { runCatching { it.mainPlaylist } } } }
        override fun drained(part: Int) { engine?.drained(part) }

        override fun read(part: Int, length: Int): ByteArray? {
            val buffer = ByteArray(length)
            val read = engine?.read(part, buffer, 0, length) ?: -1
            return if (read < 0) null else buffer.copyOf(read)
        }

        @Synchronized
        override fun picture(withBackground: Boolean): Bitmap? {
            val (width, height) = engine?.pictureSize() ?: return null
            val target = bitmap?.takeIf { it.width == width && it.height == height }
                ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap = it }
            return target.takeIf { engine?.draw(it, withBackground) == true }
        }
    }

    /** Null if there is nothing to show a menu from: a DVD, or a disc saved without it. */
    private fun openWithMenu(disc: Uri): DiscFiles? {
        SmbConnections.init(this)
        val http = OkHttpDataSource.Factory(OkHttpClient.Builder().withLegacyTrust().build())
        val files = openDisc(applicationContext, disc, SmbRoutingDataSource.Factory(DefaultDataSource.Factory(this, http)), getString(R.string.disc_no_ranges))
        val index = files.open("BDMV/index.bdmv") ?: files.open("index.bdmv")
        index?.close()
        if (index == null) files.close()
        return files.takeIf { index != null }
    }

    /** Not for the main thread: dozens of libraries of the Java machine are loaded here. */
    private fun startEngine() {
        val java = DiscJava.installed(filesDir)?.also { DiscJava.prepare(it, File(applicationInfo.nativeLibraryDir, "libdiscjava.so")) }
        engine?.start(
            java, filesDir.resolve("disc-menu").apply { mkdirs() },
            cacheDir.resolve("disc-menu").apply { mkdirs() }, language, country
        )
    }

    /** @param tables small files of a disc on SMB: TorBox limits the number of requests */
    private class News(private val to: IDiscMenuListener, private var tables: SavedTables?) : DiscMenuEngine.Listener {
        override fun onReady() = Unit
        override fun onFailed(reason: Int) = tell { to.onFailed(reason) }
        override fun onPicture() = tell { to.onPicture() }
        override fun onPart(part: Int, cut: Boolean) {
            // While the disc shows its logo: before that it would take the processor from the Java machine
            tables?.saveAll()
            tables = null
            tell { to.onPart(part, cut) }
        }
        override fun onDrain(part: Int) = tell { to.onDrain(part) }
        override fun onStill(paused: Boolean) = tell { to.onStill(paused) }
        override fun onFilm(playlist: Int, isMain: Boolean, startMs: Long, audioPid: Int, subtitlePid: Int) =
            tell { to.onFilm(playlist, isMain, startMs, audioPid, subtitlePid) }
    }

    private companion object {
        const val TAG = "DiscMenu"

        /** The screen may be gone, then this process ends soon too. */
        fun tell(news: () -> Unit) {
            try {
                news()
            } catch (e: RemoteException) {
                Log.w(TAG, "Nobody listens", e)
            }
        }
    }
}
