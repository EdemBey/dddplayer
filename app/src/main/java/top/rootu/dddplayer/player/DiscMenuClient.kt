package top.rootu.dddplayer.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import androidx.media3.common.util.UnstableApi
import top.rootu.dddplayer.disc.DiscMenuEngine
import top.rootu.dddplayer.disc.IDiscMenu
import top.rootu.dddplayer.disc.IDiscMenuListener
import java.io.IOException

/** The menu of a [disc] from [DiscMenuService]. The [listener] is called on the main thread, until [close]. */
@UnstableApi
class DiscMenuClient(
    private val context: Context,
    private val disc: Uri,
    private val language: String,
    private val country: String,
    private val listener: DiscMenuEngine.Listener
) : ServiceConnection {

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var service: IDiscMenu? = null
    private var isOpened = false
    private var isClosed = false
    private var isBound = false

    fun open() {
        isBound = true
        if (!context.bindService(Intent(context, DiscMenuService::class.java), this, Context.BIND_AUTO_CREATE)) news { listener.onFailed(0) }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (isClosed || isOpened) return
        val connected = IDiscMenu.Stub.asInterface(binder)
        try {
            connected.open(disc, language, country, proxy)
            service = connected
            isOpened = true
        } catch (e: RemoteException) {
            // That was the process of the last menu. The system starts a new one and connects to it
            Log.i(TAG, "The process is started again", e)
        }
    }

    override fun onServiceDisconnected(name: ComponentName) {
        service = null
        if (!isOpened) return
        // Otherwise the system starts it again, for nobody
        unbind()
        news { listener.onFailed(0) }
    }

    private fun unbind() {
        if (isBound) context.unbindService(this)
        isBound = false
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        service = null
        unbind()
    }

    fun start() = ask { it.start() }
    fun key(code: Int) = ask { it.key(code) }
    fun topMenu() = ask { it.topMenu() }
    fun click(x: Int, y: Int) = ask { it.click(x, y) }
    fun filmDone() = ask { it.filmDone() }
    fun findFilm() = ask { it.findFilm() }
    fun drained(part: Int) = ask { it.drained(part) }
    fun picture(withBackground: Boolean): Bitmap? = ask { it.picture(withBackground) }

    /** Called by the player on its loading thread, see [IDiscMenu.read]. */
    @Throws(IOException::class)
    fun read(part: Int, length: Int): ByteArray? = try {
        (service ?: throw IOException("The menu is closed")).read(part, length)
    } catch (e: RemoteException) {
        throw IOException(e)
    }

    private fun <T> ask(question: (IDiscMenu) -> T): T? = try {
        service?.let(question)
    } catch (e: RemoteException) {
        // onServiceDisconnected tells about it
        Log.w(TAG, "The menu is gone", e)
        null
    }

    private fun news(action: () -> Unit) {
        main.post { if (!isClosed) action() }
    }

    private val tellPicture = Runnable { if (!isClosed) listener.onPicture() }

    private val proxy = object : IDiscMenuListener.Stub() {
        override fun onFailed(reason: Int) = news { listener.onFailed(reason) }
        // Each costs 8 MB, and only the last one matters
        override fun onPicture() {
            main.removeCallbacks(tellPicture)
            main.post(tellPicture)
        }
        override fun onPart(part: Int, cut: Boolean) = news { listener.onPart(part, cut) }
        override fun onDrain(part: Int) = news { listener.onDrain(part) }
        override fun onStill(paused: Boolean) = news { listener.onStill(paused) }
        override fun onFilm(playlist: Int, isMain: Boolean, startMs: Long, audioPid: Int, subtitlePid: Int) =
            news { listener.onFilm(playlist, isMain, startMs, audioPid, subtitlePid) }
    }

    private companion object {
        const val TAG = "DiscMenu"
    }
}
