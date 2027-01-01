package top.rootu.dddplayer.player

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Media notification (seek bar, play/pause, lock screen) and the foreground state that keeps playback alive
 * in the background. The player itself stays with the player screen, this service only shows its MediaSession.
 */
// shortcut: the player dies with its activity ("Don't keep activities"), move it here if that becomes a problem
@UnstableApi
class PlaybackService : MediaSessionService() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        current?.let(::addSession)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = current

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // There is no player to bring back after the process dies
        return START_NOT_STICKY
    }

    // Any closed task of the app comes here (the old PiP window, the start screen), and Media3 would pause a player that
    // is still buffering. The player's own task releases it, see detach()
    override fun onTaskRemoved(rootIntent: Intent?) = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        sessions.forEach(::removeSession)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PlaybackService"
        private var instance: PlaybackService? = null

        // The last opened player: only one notification, even if an older player is still in the background
        private var current: MediaSession? = null

        /** Main thread. Safe to repeat: the system stops the service of a paused player some time after it leaves the screen. */
        fun attach(context: Context, session: MediaSession) {
            current = session
            val service = instance
            if (service == null) {
                try {
                    context.startService(Intent(context, PlaybackService::class.java))
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "Not allowed to start from the background", e)
                }
                return
            }
            service.sessions.filter { it !== session }.forEach(service::removeSession)
            service.addSession(session)
        }

        /** Main thread, before the session is released. [stop] - no new session will follow. */
        fun detach(context: Context, session: MediaSession, stop: Boolean) {
            if (current !== session) return
            current = null
            instance?.let { if (it.isSessionAdded(session)) it.removeSession(session) }
            if (stop) {
                instance = null
                context.stopService(Intent(context, PlaybackService::class.java))
            }
        }
    }
}
