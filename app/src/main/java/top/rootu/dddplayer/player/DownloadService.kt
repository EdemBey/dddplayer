package top.rootu.dddplayer.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import top.rootu.dddplayer.R
import top.rootu.dddplayer.logic.DownloadLogic
import top.rootu.dddplayer.logic.TorrentLogic
import top.rootu.dddplayer.ui.FileBrowserActivity
import java.io.File
import kotlin.concurrent.thread

/** A video in the list of downloads. The list lives as long as the process. */
@UnstableApi
data class Download(
    val id: Int,
    val title: String,
    val state: State,
    val percent: Float = 0f,
    val bytes: Long = 0,
    val file: File? = null,
    /** [file] with its subtitles and the parts of a local HLS. */
    val files: List<File> = emptyList(),
    val error: DownloadException.Reason? = null
) {
    enum class State { QUEUED, RUNNING, DONE, FAILED }
}

/** Downloads videos one after another in the background: two streams at once would not look like a viewer. */
@UnstableApi
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val strings by lazy { ContextCompat.getContextForLanguage(this) }
    private val notifications by lazy { getSystemService(NOTIFICATION_SERVICE) as NotificationManager }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val current = list.value.firstOrNull { it.state == Download.State.RUNNING } ?: list.value.firstOrNull { it.state == Download.State.QUEUED }
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, progressNotification(current),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            )
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Not allowed in the foreground", e)
        }
        if (intent?.action == ACTION_CANCEL) cancel(intent.getIntExtra(EXTRA_ID, -1))
        next()
        return START_NOT_STICKY
    }

    private fun next() {
        if (job?.isActive == true) return
        val download = list.value.firstOrNull { it.state == Download.State.QUEUED }
        if (download == null) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        holdLocks()
        job = scope.launch {
            val running = running(download.id)
            try {
                val file = runInterruptible(Dispatchers.IO) { running.run() }
                MediaScannerConnection.scanFile(this@DownloadService, arrayOf(file.path), null, null)
                forget(download.id)
                update(download.id) { it.copy(state = Download.State.DONE, percent = 100f, file = file, files = running.files) }
                notifyResult(download, strings.getString(R.string.download_done))
            } catch (e: java.util.concurrent.CancellationException) {
                return@launch // by cancel(), it has started the next one
            } catch (e: Exception) {
                Log.w(TAG, "Download failed", e)
                val reason = (e as? DownloadException)?.reason
                update(download.id) { it.copy(state = Download.State.FAILED, error = reason) }
                notifyResult(download, errorText(strings, reason))
            }
            job = null
            next()
        }
    }

    private fun running(id: Int): VideoDownloader {
        var shownAt = 0L
        update(id) { it.copy(state = Download.State.RUNNING, error = null) }
        return downloaders.getOrPut(id) {
            val request = requests.getValue(id)
            VideoDownloader(request, PlaybackHttp.sourceFactory(this, request.headers), folder(this), { fraction, bytes ->
                val now = SystemClock.elapsedRealtime()
                if (now - shownAt >= PROGRESS_INTERVAL_MS) {
                    shownAt = now
                    update(id) { it.copy(percent = fraction * 100, bytes = bytes) }
                    instance?.showProgress(id)
                }
            })
        }
    }

    private fun showProgress(id: Int) {
        val download = list.value.firstOrNull { it.id == id && it.state == Download.State.RUNNING } ?: return
        notifications.notify(NOTIFICATION_ID, progressNotification(download))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, strings.getString(R.string.downloads), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun builder(title: String) = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_download)
        .setContentTitle(title)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, FileBrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE
            )
        )

    private fun progressNotification(download: Download?) = builder(download?.title ?: strings.getString(R.string.downloads)).apply {
        setOngoing(true)
        setOnlyAlertOnce(true)
        if (download == null) return@apply
        setProgress(100, download.percent.toInt(), download.percent == 0f)
        setContentText(statusText(strings, download))
        val cancel = Intent(this@DownloadService, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, download.id)
        addAction(
            0, strings.getString(R.string.cancel),
            PendingIntent.getService(
                this@DownloadService, download.id, cancel, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
    }.build()

    private fun notifyResult(download: Download, text: String) {
        notifications.notify(NOTIFICATION_ID + 1 + download.id, builder(download.title).setContentText(text).setAutoCancel(true).build())
    }

    @Suppress("DEPRECATION")
    private fun holdLocks() {
        if (wakeLock != null) return
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dddplayer:download").apply { acquire() }
        wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dddplayer:download")?.apply { acquire() }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        scope.cancel()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadService"
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 7300
        private const val ACTION_CANCEL = "cancel"
        private const val EXTRA_ID = "id"
        private const val PROGRESS_INTERVAL_MS = 1000L
        private const val FOLDER = "DDD Player"

        private var instance: DownloadService? = null
        private var lastId = 0
        private val requests = HashMap<Int, DownloadRequest>()
        private val downloaders = HashMap<Int, VideoDownloader>()
        private val list = MutableStateFlow<List<Download>>(emptyList())
        val downloads: StateFlow<List<Download>> = list

        private fun update(id: Int, change: (Download) -> Download) {
            while (true) {
                val old = list.value
                if (list.compareAndSet(old, old.map { if (it.id == id) change(it) else it })) return
            }
        }

        /** Main thread, from a visible screen. */
        fun add(context: Context, request: DownloadRequest) {
            if (requests.isEmpty()) deleteStaleParts(context)
            val id = ++lastId
            requests[id] = request
            list.value = list.value + Download(id, request.title, Download.State.QUEUED)
            start(context)
        }

        /** Goes on from where it stopped. */
        fun retry(context: Context, id: Int) {
            update(id) { it.copy(state = Download.State.QUEUED, error = null) }
            start(context)
        }

        /** Stops the download or takes a finished one off the list. The saved file stays. */
        fun cancel(id: Int) {
            val download = list.value.firstOrNull { it.id == id } ?: return
            val downloader = downloaders[id]
            forget(id)
            list.value = list.value.filter { it.id != id }
            downloader?.cancel()
            if (download.state == Download.State.RUNNING) instance?.job?.let { job ->
                job.invokeOnCompletion { downloader?.discard() }
                job.cancel()
                instance?.job = null
                instance?.next()
            } else downloader?.discard()
        }

        /** Deletes a finished download from the disk and takes it off the list. */
        fun delete(context: Context, download: Download) {
            val app = context.applicationContext
            CoroutineScope(Dispatchers.Main).launch {
                val isGone = withContext(Dispatchers.IO) {
                    download.files.forEach { it.delete() }
                    // The folder of a local HLS; stays if the user has put something else there
                    download.file?.parentFile?.takeIf { it != folder(app) }?.delete()
                    download.files.none { it.exists() }
                }
                // Galleries forget the video too
                MediaScannerConnection.scanFile(app, download.files.map { it.path }.toTypedArray(), null, null)
                if (isGone) cancel(download.id) else Toast.makeText(context, R.string.files_delete_failed, Toast.LENGTH_LONG).show()
            }
        }

        private fun forget(id: Int) {
            downloaders.remove(id)
            val request = requests.remove(id) ?: return
            // Opened again for the download after its player was closed: nobody else will delete its pieces
            val hash = TorrentLogic.parseUri(request.uri)?.infoHash ?: return
            if (PlayerManager.activePlayer == null) thread(name = "TorrentClose") { TorrentEngine.close(hash) }
        }

        private fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))

        fun statusText(context: Context, download: Download): String = when (download.state) {
            Download.State.QUEUED -> context.getString(R.string.download_queued)
            Download.State.RUNNING ->
                DownloadLogic.progress(download.percent, download.bytes, context.resources.getStringArray(R.array.file_size_units).toList())
            Download.State.DONE -> context.getString(R.string.download_done)
            Download.State.FAILED -> errorText(context, download.error)
        }

        private fun errorText(context: Context, reason: DownloadException.Reason?): String = context.getString(
            when (reason) {
                DownloadException.Reason.NO_SPACE -> R.string.download_no_space
                DownloadException.Reason.PROTECTED -> R.string.download_protected
                DownloadException.Reason.LIVE -> R.string.download_live
                null -> R.string.download_failed
            }
        )

        /** Download/DDD Player: seen by every file manager. The app's own folder if the system does not let us in. */
        fun folder(context: Context): File {
            val shared = @Suppress("DEPRECATION") File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
            val isWritable = runCatching {
                shared.mkdirs()
                File(shared, ".test").let { it.createNewFile() && it.delete() }
            }.getOrDefault(false)
            return if (isWritable) shared else File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir, FOLDER).apply { mkdirs() }
        }

        // Left by a process that was killed: there is nobody to finish them
        private fun deleteStaleParts(context: Context) {
            folder(context).listFiles { file -> file.name.startsWith(".") && file.name.endsWith(VideoDownloader.PART) }?.forEach { it.delete() }
        }
    }
}
