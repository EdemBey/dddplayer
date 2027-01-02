package top.rootu.dddplayer.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.CastLogic
import top.rootu.dddplayer.logic.CastPlaylist
import top.rootu.dddplayer.logic.DiscLogic
import top.rootu.dddplayer.logic.StreamTypeLogic
import top.rootu.dddplayer.logic.TorrentLogic
import top.rootu.dddplayer.model.MediaItem
import top.rootu.dddplayer.ui.CastControlActivity
import top.rootu.dddplayer.ui.FileBrowserActivity
import top.rootu.dddplayer.ui.PipReturnCallbacks
import top.rootu.dddplayer.ui.PlayerActivity
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** The other device that plays our video. */
data class CastDevice(val name: String, val host: String, val port: Int)

/**
 * Playing on another device of the home network. One server, two jobs:
 * - a TV with "Receive video" on answers the search, opens what it is sent and obeys the remote control;
 * - a phone that plays "through the phone" gives the TV everything by its own links: files, folders, servers of its apps.
 */
@UnstableApi
class CastService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var search: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var watchJob: Job? = null
    private val strings by lazy { ContextCompat.getContextForLanguage(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_TV) proxy?.let { current ->
            thread(name = "CastStop") { runCatching { CastClient.control(current.device, "stop") } }
        }
        if (intent?.action == ACTION_STOP_PROXY || intent?.action == ACTION_STOP_TV) dropProxy()
        val isReceiver = SettingsRepository.getInstance(this).isCastReceiverEnabled()
        try {
            createChannel()
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            )
        } catch (e: Exception) {
            // Started by the system from the background: the next opening of the app starts it again
            Log.w(TAG, "Not allowed in the foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (isReceiver) answerSearch() else stopAnswering()
        if (proxy != null) keepAwake() else letSleep()
        if (!isReceiver && proxy == null) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return if (isReceiver) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        stopAnswering()
        letSleep()
        dropProxy()
        synchronized(CastService) {
            server?.close()
            server = null
        }
        super.onDestroy()
    }

    // ==================== RECEIVER ====================

    private fun answerSearch() {
        if (search != null) return
        val port = server(this).port
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
        } catch (e: Exception) {
            Log.w(TAG, "The search is not answered: ${e.message}")
            return
        }
        search = socket
        // Without it Wi-Fi drops broadcasts to save power
        multicastLock = (applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("dddplayer-cast")?.apply { setReferenceCounted(false); acquire() }
        val answer = JSONObject().put("name", deviceName(this)).put("port", port).toString().toByteArray()
        thread(name = "CastSearch", isDaemon = true) {
            val buffer = ByteArray(256)
            while (!socket.isClosed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    if (String(packet.data, 0, packet.length) == SEARCH) socket.send(DatagramPacket(answer, answer.size, packet.socketAddress))
                } catch (e: java.io.IOException) {
                    if (!socket.isClosed) Thread.sleep(1000) // the network is changing
                }
            }
        }
    }

    private fun stopAnswering() {
        search?.close()
        search = null
        multicastLock?.release()
        multicastLock = null
    }

    // ==================== PROXY ====================

    @Suppress("DEPRECATION")
    private fun keepAwake() {
        if (wakeLock == null) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dddplayer:cast").apply { acquire() }
            wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dddplayer:cast")?.apply { acquire() }
        }
        watchJob?.cancel()
        // The TV has closed our video or has gone: no reason to drain the battery
        watchJob = scope.launch {
            var misses = 0
            while (misses < MAX_MISSES) {
                delay(WATCH_MS)
                val current = proxy ?: break
                val state = withContext(Dispatchers.IO) { runCatching { CastClient.state(current.device, current.token) }.getOrNull() }
                misses = if (state?.isOurs == true) 0 else misses + 1
                if (state?.isOurs == true && state.title != null && state.title != current.title) {
                    current.title = state.title // the next episode
                    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
                }
            }
            start(this@CastService, ACTION_STOP_PROXY)
        }
    }

    private fun letSleep() {
        watchJob?.cancel()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(CHANNEL, strings.getString(R.string.cast_title), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL).apply {
        val current = proxy
        setSmallIcon(R.drawable.ic_cast)
        setOngoing(true)
        val open = if (current == null) Intent(this@CastService, FileBrowserActivity::class.java)
        else CastControlActivity.intent(this@CastService, current.device, current.title, viaPhone = true)
        setContentIntent(
            PendingIntent.getActivity(
                this@CastService, 0, open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
        if (current == null) {
            setContentTitle(strings.getString(R.string.cast_ready))
        } else {
            setContentTitle(current.title)
            setContentText(strings.getString(R.string.cast_playing_via_phone, current.device.name))
            addAction(
                0, strings.getString(R.string.cast_stop),
                PendingIntent.getService(
                    this@CastService, 1, Intent(this@CastService, CastService::class.java).setAction(ACTION_STOP_TV),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
        }
    }.build()

    /** The links given to the TV. They are secret: whoever knows [token] reads the files of the playlist. */
    class Proxy(val device: CastDevice, @Volatile var title: String, private val address: String) {
        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private val headers = CopyOnWriteArrayList<Map<String, String>>()
        private val indexes = HashMap<String, Int>()
        private val files = ConcurrentHashMap<String, String>()
        private val fileIds = HashMap<String, String>()

        fun link(item: MediaItem, url: String): String? {
            if (TorrentLogic.isMagnet(url)) return url
            if (DiscLogic.isDiscFolder(url.toUri().lastPathSegment.orEmpty())) return null // many files, not one
            val index = indexes.getOrPut(item.uuid) { headers.add(item.headers); headers.lastIndex }
            val base = "$address/$token/$index"
            if (CastLogic.isHttp(url)) return CastLogic.proxied(base, url)
            val name = (item.filename?.takeIf { url == item.uri.toString() } ?: url.toUri().lastPathSegment ?: "file").substringAfterLast('/')
            return file(index, url, name)
        }

        fun file(index: Int, url: String, name: String): String {
            val id = synchronized(fileIds) { fileIds.getOrPut(url) { files.size.toString().also { files[it] = url } } }
            return "${base(index)}/f/$id/${Uri.encode(name)}${CastLogic.fragment(url.toUri())}"
        }

        fun base(index: Int) = "$address/$token/$index"
        fun headersOf(index: Int) = headers.getOrNull(index)

        /** A torrent reopened for the TV after its player was closed: nobody else will delete its pieces. */
        fun close() {
            val torrents = files.values.mapNotNull { TorrentLogic.parseUri(it.toUri())?.infoHash }.distinct()
            if (torrents.isNotEmpty() && PlayerManager.activePlayer == null) {
                thread(name = "TorrentClose") { torrents.forEach { TorrentEngine.close(it) } }
            }
        }

        fun fileOf(path: String) = path.split('/').takeIf { it.size >= 3 && it[1] == "f" }?.let { files[it[2]] }
    }

    companion object {
        private const val TAG = "CastService"
        private const val CHANNEL = "cast"
        private const val NOTIFICATION_ID = 7200
        private const val ACTION_STOP_PROXY = "stop_proxy"
        private const val ACTION_STOP_TV = "stop_tv"
        const val PORT = 38383
        const val SEARCH = "DDDPLAYER?"
        // A page in a browser cannot add it to a request to another site without asking, and we never allow
        const val HEADER = "X-DDD-Cast"
        private const val WATCH_MS = 60_000L
        private const val MAX_MISSES = 5
        private const val MAX_TEXT = 16 * 1024 * 1024

        @Volatile private var proxy: Proxy? = null
        private var server: MiniHttpServer? = null

        /** Received and not opened yet: a playlist of thousands of channels does not fit in an Intent. */
        private var inbox: CastPlaylist? = null

        fun takeInbox(): CastPlaylist? = inbox.also { inbox = null }

        fun deviceName(context: Context): String =
            (if (Build.VERSION.SDK_INT >= 25) Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) else null)
                ?.takeIf { it.isNotBlank() } ?: Build.MODEL

        private fun start(context: Context, action: String? = null) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, CastService::class.java).setAction(action))
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Not allowed to start from the background", e)
            }
        }

        /** After a change of the setting, the start of the app and of the device. */
        fun applySetting(context: Context) {
            // Nobody else needs the app at every start of the device
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, CastBootReceiver::class.java),
                if (SettingsRepository.getInstance(context).isCastReceiverEnabled()) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP
            )
            if (SettingsRepository.getInstance(context).isCastReceiverEnabled() || isRunning()) start(context)
        }

        // Turned off while it is running: the service decides itself whether to stop
        private fun isRunning(): Boolean = synchronized(this) { server != null }

        /** @param address `http://ip:port` of this device as the TV sees it */
        fun openProxy(context: Context, device: CastDevice, title: String, ownAddress: String): Proxy {
            val port = server(context.applicationContext).port
            dropProxy()
            return Proxy(device, title, "http://$ownAddress:$port").also { proxy = it }
        }

        /** The TV has taken the links: serve them in the background. */
        fun startProxy(context: Context) = start(context)

        private fun dropProxy() {
            proxy?.close()
            proxy = null
        }

        fun stopProxy(context: Context) {
            // Also closes a server that was opened for a TV that has not answered
            if (proxy != null) start(context, ACTION_STOP_PROXY)
        }

        private fun server(context: Context): MiniHttpServer = synchronized(this) {
            val app = context.applicationContext
            server ?: MiniHttpServer(PORT) { reply(app, it) }.also { server = it }
        }

        private fun reply(context: Context, request: HttpRequest): HttpReply {
            val path = request.target.substringBefore('?')
            if (path.startsWith("/ddd/")) {
                if (!SettingsRepository.getInstance(context).isCastReceiverEnabled()) return HttpReply(403)
                if (request.headers[HEADER.lowercase()] == null || !CastLogic.isIpHost(request.headers["host"])) return HttpReply(403)
                return receive(context, request, path.removePrefix("/ddd/"))
            }
            return serve(context, request)
        }

        // ---------- the TV side ----------

        private fun receive(context: Context, request: HttpRequest, command: String): HttpReply = when (command) {
            "state" -> HttpReply(200, runBlocking(Dispatchers.Main) { stateJson(request.target.substringAfter("?token=", "")) }.toString())
            "play" -> {
                val playlist = CastLogic.decode(JSONObject(String(request.body)))
                when {
                    request.method != "POST" || playlist == null -> HttpReply(400)
                    !runBlocking(Dispatchers.Main) { open(context, playlist) } -> HttpReply(409)
                    else -> HttpReply(200, "{}")
                }
            }
            "control" -> if (request.method != "POST") HttpReply(400) else {
                val json = JSONObject(String(request.body))
                runBlocking(Dispatchers.Main) { control(json.optString("cmd"), json.optLong("positionMs")) }
                HttpReply(200, "{}")
            }
            else -> HttpReply(404)
        }

        /** Android 10+ opens screens of an app in the background only with "Display over other apps". */
        fun canOpenFromBackground(context: Context) = Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(context)

        private fun open(context: Context, playlist: CastPlaylist): Boolean {
            if (PipReturnCallbacks.startedScreens == 0 && !PlayerActivity.isOnScreen && !canOpenFromBackground(context)) return false
            // One video at a time: the old player must not go on under the new one
            PlayerManager.activePlayer?.stop()
            inbox = playlist
            context.startActivity(PlayerActivity.castIntent(context))
            return true
        }

        // Without the link: it may hold a signature or the token of a phone, and anyone in the network can ask
        private fun stateJson(token: String) = JSONObject().apply {
            val player = PlayerManager.activePlayer ?: return@apply
            val item = player.currentMediaItem ?: return@apply
            put("ours", item.localConfiguration?.uri?.let { CastLogic.isBehindProxy(it, token) } == true)
            putOpt("title", player.mediaMetadata.title?.toString())
            put("playing", player.playWhenReady)
            put("positionMs", player.currentPosition.coerceAtLeast(0))
            put("durationMs", player.duration.takeIf { it != C.TIME_UNSET && !player.isCurrentMediaItemLive } ?: 0)
            put("hasNext", player.hasNextMediaItem())
            put("hasPrevious", player.hasPreviousMediaItem())
        }

        private fun control(command: String, positionMs: Long) {
            val player = PlayerManager.activePlayer ?: return
            when (command) {
                "play" -> player.play()
                "pause" -> player.pause()
                "seek" -> player.seekTo(positionMs.coerceAtLeast(0))
                "next" -> player.seekToNextMediaItem()
                "previous" -> player.seekToPreviousMediaItem()
                "stop" -> player.stop()
            }
        }

        // ---------- the phone side ----------

        /** `/<token>/<item>/https/<host>/<path>` or `/<token>/<item>/f/<number>/<name>` */
        private fun serve(context: Context, request: HttpRequest): HttpReply {
            val current = proxy ?: return HttpReply(404)
            val prefix = "/${current.token}/"
            if (!request.target.startsWith(prefix)) return HttpReply(404)
            val index = request.target.removePrefix(prefix).substringBefore('/').toIntOrNull() ?: return HttpReply(404)
            val headers = current.headersOf(index) ?: return HttpReply(404)
            val path = request.target.removePrefix("$prefix$index")
            val url = current.fileOf(path.substringBefore('?')) ?: CastLogic.target(path) ?: return HttpReply(404)
            if (request.method != "GET" && request.method != "HEAD") return HttpReply(405)

            val range = CastLogic.parseRange(request.headers["range"])
            val start = range?.first ?: 0
            val spec = DataSpec.Builder().setUri(url).setPosition(start)
                .setLength(range?.second?.let { it - start + 1 } ?: C.LENGTH_UNSET.toLong()).build()
            val source = PlaybackHttp.sourceFactory(context, headers).createDataSource()
            try {
                return answer(source, spec, range, current.base(index)) { current.file(index, it, it.toUri().lastPathSegment ?: "file") }
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                runCatching { source.close() }
                // The TV handles the codes as if it asked the server itself
                return HttpReply(e.responseCode)
            } catch (e: Exception) {
                runCatching { source.close() }
                throw e
            }
        }

        private fun answer(source: DataSource, spec: DataSpec, range: Pair<Long, Long?>?, base: String, local: (String) -> String): HttpReply {
            val length = source.open(spec)
            val type = source.header("Content-Type")
            val final = source.uri ?: spec.uri
            val body = object : InputStream() {
                private val one = ByteArray(1)
                override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
                override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, len)
                override fun close() = source.close()
            }
            val headers = linkedMapOf("Accept-Ranges" to "bytes")
            type?.let { headers["Content-Type"] = it }

            var content: InputStream = body
            if (range == null || range == 0L to null) {
                val head = ByteArray(HLS_MARK.size)
                var count = 0
                while (count < head.size) {
                    val read = body.read(head, count, head.size - count)
                    if (read < 0) break
                    count += read
                }
                content = SequenceInputStream(head.inputStream(0, count), body)
                val streamType = StreamTypeLogic.fromResponse(type, final.path)
                val rewrite: ((String) -> String)? = when {
                    head.contentEquals(HLS_MARK) -> { text -> CastLogic.rewriteHls(text, final.toString(), base, local) }
                    streamType == androidx.media3.common.MimeTypes.APPLICATION_MPD -> { text -> CastLogic.rewriteDash(text, base) }
                    type?.contains("json", ignoreCase = true) == true -> { text -> CastLogic.rewriteJson(text, base) }
                    else -> null
                }
                if (rewrite != null) return HttpReply(200, headers, rewrite(content.use { readText(it) }).toByteArray())
                if (range == null) return HttpReply(200, headers, content, length)
            }
            val total = source.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: if (range.second == null && length >= 0) range.first + length else null
            if (length > 0) headers["Content-Range"] = "bytes ${range.first}-${range.first + length - 1}/${total ?: "*"}"
            return HttpReply(206, headers, content, length)
        }

        private val HLS_MARK = "#EXTM3U".toByteArray()

        private fun DataSource.header(name: String): String? =
            responseHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

        private fun readText(input: InputStream): String {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return out.toString("UTF-8")
                out.write(buffer, 0, read)
                if (out.size() > MAX_TEXT) throw java.io.IOException("The playlist is too long")
            }
        }
    }
}

/** "Receive video" goes on after a restart of the TV and an update of the app. */
@UnstableApi
class CastBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) CastService.applySetting(context)
    }
}
