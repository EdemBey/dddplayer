package top.rootu.dddplayer.player

import android.content.Context
import android.os.Build
import android.system.OsConstants
import android.os.SystemClock
import android.util.Log
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.alerts.Alert
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.BitSet
import java.util.Collections
import org.libtorrent4j.alerts.PieceFinishedAlert
import org.libtorrent4j.alerts.FileErrorAlert
import org.libtorrent4j.alerts.FilePrioAlert
import org.libtorrent4j.alerts.HashFailedAlert
import org.libtorrent4j.alerts.BlockFinishedAlert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.swig.deadline_flags_t
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.torrent_info
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.TorrentLogic
import top.rootu.dddplayer.logic.TorrentPeerTuner
import top.rootu.dddplayer.logic.TorrentQueueTuner
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.min

/** There is no room for the torrent even without what is watched already. */
class TorrentDiskFullException : IOException("Not enough free space")

/**
 * Встроенный торрент-клиент (libtorrent4j), стриминг как в TorrServer: качаются только окна вокруг мест чтения
 * (64 МБ вперед) и начало/конец открытого файла, остальное не качается. Раздача одна, ее файлы лежат в кэше
 * и удаляются при закрытии плеера, открытии другой раздачи и при следующем запуске.
 */
object TorrentEngine {

    private const val TAG = "TorrentEngine"
    // Сколько ждать метаданные magnet (как TorrServer: минута + 30 с) и раздачу в сессии после добавления
    private const val METADATA_TIMEOUT_MS = 90_000L
    private const val ADD_TIMEOUT_MS = 10_000L
    private const val WAIT_STEP_MS = 200L
    private const val HAVE_PIECE_MS = 500L
    private const val STALL_LOG_MS = 10_000L
    // A block the player waits for is stuck at a slow peer: how soon to ask the others for its piece.
    // Much sooner is worse: the blocks on their way are asked for again and again
    private const val STUCK_BLOCK_MS = 500L
    // Stuck means that this many others came meanwhile; if not, the whole swarm is slow, and asking again only harms.
    // Nor is a block that waits for the ones before it, see blocksInLine
    private const val STUCK_OTHER_BLOCKS = 16
    // Only in our build of libtorrent (EdemBey/libtorrent4j): the "deadline" is the block of the piece to load first, before everything else.
    // -1 - block: also cancel the requests for what is not wanted any more and ask for the new pieces at once
    // Lazy: a libtorrent4j class must not load before the shim below, nor in a player that opens no torrents
    private val START_BLOCK by lazy { deadline_flags_t.all() }
    // Added to the block: the player is waiting for it. libtorrent asks one more peer if that one would have sent it by now
    private const val HURRY = 1 shl 30
    private const val HURRY_MS = 100L
    private const val MAX_RETRY_INTERVAL_MS = 2_000L
    private const val FAR_DEADLINE_MS = 60_000
    // uTP yields the line to others and gains speed for seconds, but some peers behind NAT answer only to it:
    // new connections are TCP until something is waited for this long
    private const val UTP_AFTER_MS = 3_000L
    // The nearest 1/16 of the window goes first, then 1/8 and so on
    private val WINDOW_STEPS = listOf(16 to Priority.SIX, 8 to Priority.FIVE, 4 to Priority.DEFAULT, 2 to Priority.THREE, 1 to Priority.LOW)
    // How long the window of a closed stream stays: a seek closes one stream and opens another
    private const val CLOSED_WINDOW_MS = 3_000L
    private const val READ_CHUNK_BYTES = 256 * 1024
    // Блок libtorrent (default_block_size)
    private const val BLOCK_SIZE = 16 * 1024
    // У magnet число файлов до метаданных неизвестно: лишние приоритеты libtorrent отбросит
    private const val MAX_FILES = 65_536
    private val SESSION_PEERS = TorrentLogic.MAX_PEERS_OPTIONS.max() + 100
    private const val TRACKERS_TIMEOUT_MS = 5_000
    // Left free on the disk: the pieces on their way, the edges of the file and previews come on top of the window
    private const val DISK_RESERVE_BYTES = 64L * 1024 * 1024
    // With less than this downloaded, deleting it and starting anew does not help
    private const val MIN_TRIM_BYTES = 64L * 1024 * 1024
    // Часть пиров не отдает данные незнакомым клиентам: представляемся qBittorrent, как TorrServer
    private const val USER_AGENT = "qBittorrent/4.3.9"
    private const val PEER_FINGERPRINT = "-qB4390-"

    init {
        // libtorrent4j 2.x ждет от libc getifaddrs/freeifaddrs/__pwrite_chk (Android 7+): на Android 6 их дает
        // libtorrentshim (torrentshim/shim.c), загруженная до первого класса libtorrent4j
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            try {
                System.loadLibrary("torrentshim")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Torrent shim failed to load", e)
            }
        }
    }

    private lateinit var appContext: Context
    @Volatile
    private var session: SessionManager? = null
    private var saveDir: File? = null
    /**
     * Открытая раздача. [id] - экземпляр в сессии (torrent_handle.id): после пересоздания хеш тот же,
     * а алерты старого экземпляра - чужие. [trackers] и [urlSeeds] - для пересоздания, [file] - файл, открытый последним.
     */
    internal class Torrent(val trackers: List<String>, val urlSeeds: List<String>, val tuner: TorrentPeerTuner?, val queueTuner: TorrentQueueTuner) {
        @Volatile
        var id = -1L
        var file: Int? = null
        @Volatile
        var numPieces = 0
        // Блоки (16 КБ) недокачанных кусков, уже записанные на диск: плеер читает их сразу, не дожидаясь
        // всего куска и проверки хеша - как responsive-чтение TorrServer. Кусок 16 МБ иначе ждать десятки секунд
        val blocks = ConcurrentHashMap<Int, BitSet>()
        val blocksReceived = AtomicInteger()
        val enabledFiles: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap())
        // libtorrent stops loading after such an error
        @Volatile
        var diskError: String? = null
        // The disk is full or the files are gone: the next opening adds the torrent anew, see switchFile
        @Volatile
        var needsNewFiles = false
        // Pieces with the frames of seek previews; guarded by wanted
        val previewPieces = HashMap<Int, PreviewWant>()
        // The stream of the player that moved its window last
        @Volatile
        var reader: FileStream? = null

        /** How many blocks of an unfinished [piece] in a row from [block] on are here. */
        fun readyBlocks(piece: Int, block: Int): Int =
            blocks[piece]?.let { synchronized(it) { it.nextClearBit(block) - block } } ?: 0
    }
    /** A piece asked for by [count] frames of seek previews. */
    internal class PreviewWant(var priority: Priority = Priority.LOW, var count: Int = 0)

    // Открытые раздачи по хешу (hex): у каждого плеера своя, плееры друг друга не вытесняют
    private val torrents = ConcurrentHashMap<String, Torrent>()
    private val magnets = ConcurrentHashMap<String, String>()
    // .torrent files opened in this run, to read them again after close(). Not magnets: peers do not give
    // the metadata of a private torrent, and its hash must not go to the public trackers
    private val files = ConcurrentHashMap<String, ByteArray>()
    @Volatile
    private var extraTrackers: List<String> = emptyList()

    // Куски, которые сейчас нужны открытым файлам, с приоритетом (окна чтения и концы файлов)
    private val wanted = HashMap<FileStream, List<Pair<IntRange, Priority>>>()
    // Сколько байт держать в окне при предзагрузке перед стартом (считает плеер), 0 - обычное окно
    @Volatile
    private var preloadBytes = 0L
    /** Окно загрузки впереди места чтения: объем буфера из настроек или 64 МБ в режиме "Авто". */
    @Volatile
    var windowBytes = TorrentLogic.DEFAULT_WINDOW_BYTES
    // Будит потоки, ждущие кусок, добавление раздачи или метаданные
    private val signal = Object()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    @Synchronized
    private fun session(): SessionManager = session ?: run {
        // Внутренний кэш, не externalCacheDir: /sdcard - это FUSE, и mmap-запись libtorrent роняет
        // FuseDaemon MediaProvider (Android 14 ATV), а вместе с ним система убивает плеер
        val dir = File(appContext.cacheDir, "torrents")
        // Файлы прошлого запуска не нужны: раздачу при необходимости откроем заново
        dir.deleteRecursively()
        dir.mkdirs()
        saveDir = dir
        // Свежий список публичных трекеров, как у TorrServer; не вышло - хватит встроенного
        thread(name = "TorrentTrackers", isDaemon = true) {
            extraTrackers = fetchTrackerList()
            // Первая раздача обычно добавлена раньше, чем пришел список: дополняем ее
            addTrackersToOpen(extraTrackers)
        }
        val settings = SettingsPack()
            .setString(settings_pack.string_types.user_agent.swigValue(), USER_AGENT)
        settings.setPeerFingerprint(PEER_FINGERPRINT.toByteArray())
        // Пока плеер не открыл файл, кусков не нужно ни одного: раздача "завершена", и libtorrent
        // рвет связь с сидами - потом пиров искать заново (0 пиров минуту после метаданных)
        settings.setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false)
        // Стриминг, как у сервера Stremio (тоже libtorrent): кусок 16 МБ качается блоками со всех пиров,
        // а не целиком у одного (whole_pieces_threshold 20 с по умолчанию), пиры подключаются быстро
        mapOf(
            settings_pack.int_types.whole_pieces_threshold to 1,
            // By default the first 4 pieces are random, whatever the priorities: with pieces of 16 MB the start waits for 64 MB
            settings_pack.int_types.initial_picker_threshold to 0,
            // Of the whole session, more than of a torrent: the next episode's magnet opens while the old torrent is still there
            settings_pack.int_types.connections_limit to SESSION_PEERS,
            // Slow peers give way to new ones: 10% every 20 s
            settings_pack.int_types.peer_turnover to 10,
            settings_pack.int_types.peer_turnover_interval to 20,
            // 15 s by default. A peer behind NAT connects to us itself, but not while our own attempt is still waiting
            settings_pack.int_types.peer_connect_timeout to 3,
            settings_pack.int_types.connection_speed to 200,
            settings_pack.int_types.torrent_connect_boost to 255,
            settings_pack.int_types.min_reconnect_time to 1,
            settings_pack.int_types.request_timeout to 10,
            settings_pack.int_types.piece_timeout to 5,
            settings_pack.int_types.max_out_request_queue to 1500,
            // 3 by default, see TorrentQueueTuner
            settings_pack.int_types.request_queue_time to TorrentQueueTuner.SHORT,
            settings_pack.int_types.max_queued_disk_bytes to 16 * 1024 * 1024,
            // Writing through mmap to a full disk is a SIGBUS, not an error
            settings_pack.int_types.disk_write_mode to settings_pack.mmap_write_mode_t.always_pwrite.swigValue()
        ).forEach { (key, value) -> settings.setInteger(key.swigValue(), value) }
        settings.setBoolean(settings_pack.bool_types.smooth_connects.swigValue(), false)
        // By default one answering tracker is enough: a public one from our list would leave the torrent's own unasked
        settings.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
        settings.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
        settings.setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), false)
        settings.setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), false)
        SessionManager(false).also { sm ->
            sm.addListener(object : AlertListener {
                override fun types(): IntArray = intArrayOf(
                    AlertType.PIECE_FINISHED.swig(), AlertType.ADD_TORRENT.swig(), AlertType.METADATA_RECEIVED.swig(),
                    AlertType.BLOCK_FINISHED.swig(), AlertType.HASH_FAILED.swig(), AlertType.FILE_PRIO.swig(),
                    AlertType.FILE_ERROR.swig(), AlertType.TORRENT_ERROR.swig()
                )
                override fun alert(alert: Alert<*>) {
                    if (alert is AddTorrentAlert && alert.handle().isValid) {
                        torrents[alert.handle().infoHash().toHex()]?.takeIf { it.id == -1L }?.id = alert.handle().swig().id()
                    }
                    // Алерты удаленной раздачи приходят и после удаления (и после пересоздания с тем же хешем):
                    // раздачу ищем по экземпляру, у удаленной id - 0 и ее нет среди открытых
                    val torrent = (alert as? TorrentAlert<*>)?.takeIf { it !is AddTorrentAlert }?.let { a ->
                        val id = a.handle().swig().id()
                        torrents.values.firstOrNull { it.id == id }
                    }
                    if (torrent != null) when (alert) {
                        is BlockFinishedAlert -> {
                            torrent.blocksReceived.incrementAndGet()
                            torrent.blocks.getOrPut(alert.pieceIndex()) { BitSet() }
                                .let { synchronized(it) { it.set(alert.blockIndex()) } }
                            torrent.reader?.onBlockFinished(alert.pieceIndex())
                        }
                        // libtorrent has just given all pieces of the file the same priority (see enableFile)
                        is FilePrioAlert -> applyPriorities(torrent, alert.handle(), torrent.numPieces)
                        is PieceFinishedAlert -> {
                            // Its blocks stay known: havePiece() is true only later, when the whole piece is written
                            // Кусок под чтением готов - открываем окно впереди
                            val streams = synchronized(wanted) { wanted.keys.filter { it.torrent === torrent } }
                            streams.forEach { it.onPieceFinished(alert.pieceIndex()) }
                        }
                        is HashFailedAlert -> torrent.blocks.remove(alert.pieceIndex())
                        // Out of memory is the only one libtorrent goes on after
                        is FileErrorAlert -> if (alert.error().value != OsConstants.ENOMEM) torrent.diskError = alert.error().message
                        is TorrentErrorAlert -> torrent.diskError = alert.error().message
                    }
                    synchronized(signal) { signal.notifyAll() }
                }
            })
            sm.start(SessionParams(settings))
            session = sm
        }
    }

    private val utpLock = Any()
    private var isUtpOn = false

    private fun setOutgoingUtp(isOn: Boolean) = synchronized(utpLock) {
        if (isUtpOn != isOn) {
            isUtpOn = isOn
            session?.applySettings(SettingsPack().setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), isOn))
        }
    }

    private var queueSeconds = TorrentQueueTuner.SHORT

    /** The setting is of the whole session: the longest queue any open torrent needs. Called under the lock of the engine. */
    private fun updateQueueSeconds() {
        val seconds = torrents.values.maxOfOrNull { it.queueTuner.seconds } ?: TorrentQueueTuner.SHORT
        if (seconds == queueSeconds) return
        Log.d(TAG, "Seconds of requests: $queueSeconds -> $seconds")
        queueSeconds = seconds
        session?.applySettings(SettingsPack().setInteger(settings_pack.int_types.request_queue_time.swigValue(), seconds))
    }

    private fun fetchTrackerList(): List<String> = try {
        val connection = URL(TorrentLogic.TRACKERS_LIST_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = TRACKERS_TIMEOUT_MS
        connection.readTimeout = TRACKERS_TIMEOUT_MS
        connection.inputStream.bufferedReader().use { TorrentLogic.parseTrackerList(it.readText()) }
    } catch (e: Exception) {
        Log.w(TAG, "Trackers list: ${e.message}")
        emptyList()
    }

    /**
     * Добавляет magnet и ждет метаданные (DHT, трекеры) до [METADATA_TIMEOUT_MS].
     * Раздача добавляется один раз и сразу та, что будет играть: метаданные не качаются отдельной раздачей.
     */
    fun openMagnet(magnet: String): Pair<String, TorrentInfo> {
        val params = AddTorrentParams.parseMagnetUri(magnet)
        val hash = params.infoHashes.best.toHex()
        // The history keeps a .torrent file as a magnet with the hash only
        files[hash]?.let { return openTorrent(it) }
        magnets[hash] = magnet // reopened with its own trackers when the file is read again after close()
        add(hash, params, MAX_FILES, isPrivate = false)
        return hash to awaitMetadata(awaitHandle(hash).also { it.resume() })
    }

    /** Adds a torrent from the bytes of a .torrent file. */
    fun openTorrent(file: ByteArray): Pair<String, TorrentInfo> {
        // Not TorrentInfo(file): in libtorrent 2.1 it has neither the trackers nor the web seeds of the file
        val error = error_code()
        val params = AddTorrentParams(add_torrent_params.load_torrent_buffer(Vectors.bytes2byte_vector(file), error))
        if (error.failed()) throw IOException("Bad .torrent file: ${error.message()}")
        // A copy: the original belongs to params (see awaitMetadata)
        val info = TorrentInfo(torrent_info(params.torrentInfo.swig()))
        val hash = info.infoHash().toHex()
        files[hash] = file
        add(hash, params, info.numFiles(), info.isPrivate)
        return hash to info
    }

    /** Добавляет раздачу, ничего не качая (куски включает чтение). Уже открытая - не трогается. */
    @Synchronized
    private fun add(
        hash: String, params: AddTorrentParams, fileCount: Int, isPrivate: Boolean, queueTuner: TorrentQueueTuner = TorrentQueueTuner()
    ) {
        val sm = session()
        if (torrents.containsKey(hash) && sm.find(Sha1Hash.parseHex(hash)) != null) return
        // Свой пустой каталог на экземпляр: файлы прошлого экземпляра удаляются асинхронно,
        // и в том же каталоге новый сначала проверял бы их хеши (CHECKING_FILES, десятки секунд без загрузки)
        params.savePath = File(saveDir!!, "${hash}_${System.currentTimeMillis()}").absolutePath
        params.trackers = TorrentLogic.trackersOf(params.trackers, extraTrackers, isPrivate)
        params.filePriorities(Priority.array(Priority.IGNORE, fileCount))
        val maxPeers = SettingsRepository.getInstance(appContext).getTorrentMaxPeers()
        val tuner = if (maxPeers == TorrentLogic.AUTO_MAX_PEERS) TorrentPeerTuner() else null
        params.maxConnections = tuner?.limit ?: maxPeers
        // Added paused, as by default, but resumed by us: the queue of libtorrent does it up to a second later.
        // Not before some pieces are wanted: the trackers would get "paused" instead of "started", and no statistics
        params.flags = params.flags.or_(TorrentFlags.PAUSED).and_(TorrentFlags.AUTO_MANAGED.inv())
        setOutgoingUtp(false)
        torrents[hash] = Torrent(params.trackers, params.urlSeeds, tuner, queueTuner)
        updateQueueSeconds()
        SessionHandle(sm.swig()).asyncAddTorrent(params)
    }

    /**
     * Закрывает раздачу [hash] и удаляет ее файлы (плеер, открывший ее, закрыт).
     * Раздачи других плееров (например, нового поверх старого в PiP) не трогает.
     */
    @Synchronized
    fun close(hash: String) {
        session?.let { remove(it, hash) }
    }

    private fun remove(sm: SessionManager, hash: String) {
        val torrent = torrents.remove(hash) ?: return
        updateQueueSeconds()
        val sha = Sha1Hash.parseHex(hash)
        sm.find(sha)?.let { sm.remove(it, SessionHandle.DELETE_FILES) }
        synchronized(wanted) { wanted.keys.removeAll { it.torrent === torrent } }
        // Удаление асинхронное: пока старый экземпляр в сессии, добавление того же хеша отклоняется
        // как дубликат, а find() отдает умирающую раздачу - без пиров и с чужими кусками
        val start = System.currentTimeMillis()
        synchronized(signal) {
            waitUninterrupted({ sm.find(sha)?.isValid != true || System.currentTimeMillis() - start >= ADD_TIMEOUT_MS }) {
                signal.wait(WAIT_STEP_MS)
            }
        }
    }

    // A seek interrupts the loading. Between removing a torrent and adding it anew that would lose it
    private inline fun waitUninterrupted(isDone: () -> Boolean, pause: () -> Unit) {
        var isInterrupted = false
        while (!isDone()) {
            try {
                pause()
            } catch (_: InterruptedException) {
                isInterrupted = true
            }
        }
        if (isInterrupted) Thread.currentThread().interrupt()
    }

    @Synchronized
    private fun addTrackersToOpen(trackers: List<String>) {
        torrents.keys.forEach { hash ->
            val handle = session?.find(Sha1Hash.parseHex(hash))?.takeIf { it.isValid } ?: return@forEach
            if (handle.torrentFile()?.isPrivate == true) return@forEach
            val known = handle.trackers().map { it.url() }.toSet()
            trackers.filter { it !in known }.forEach { handle.addTracker(AnnounceEntry(it)) }
        }
    }

    /**
     * Переход к другому файлу раздачи: куски прошлого больше не нужны. Удалить один файл libtorrent не умеет,
     * поэтому раздача пересоздается без файлов (метаданные уже есть). Прошлый файл, который еще читают
     * (плеер заранее открыл следующую серию), не трогаем - удалится на следующем переходе.
     * The same when there is no room left on the disk ([Torrent.needsNewFiles]): what is watched goes away, and the loading
     * goes on from the place being read, while the player plays its buffer.
     * @return true - раздача пересоздана, нужен новый handle
     */
    @Synchronized
    private fun switchFile(hash: String, fileIndex: Int, info: TorrentInfo, handle: TorrentHandle): Boolean {
        val torrent = torrents[hash] ?: return false
        val previous = torrent.file
        torrent.file = fileIndex
        // The trouble may have passed since then
        val isTrim = torrent.needsNewFiles &&
            (torrent.diskError != null || freeBytes() == 0L || !File(handle.savePath(), info.files().filePath(fileIndex)).exists())
        torrent.needsNewFiles = isTrim
        if (!isTrim && (previous == null || previous == fileIndex)) return false
        if (synchronized(wanted) { wanted.keys.any { it.torrent === torrent && !it.closed && (if (isTrim) !it.isBackground else it.fileIndex == previous) } }) return false
        val oldDir = File(handle.savePath())
        // Пиры - сразу к новой раздаче: иначе их искать заново (трекеры, DHT), минуты без данных
        val peers = handle.peerInfo().map { it.ip() }
        remove(session(), hash)
        if (isTrim) awaitDeleted(oldDir)
        add(hash, AddTorrentParams().apply { torrentInfo = info; trackers = torrent.trackers; urlSeeds = torrent.urlSeeds }, info.numFiles(), info.isPrivate, torrent.queueTuner)
        torrents[hash]?.file = fileIndex
        val fresh = awaitHandle(hash)
        // ip() - "tcp://host:port" или "utp://[v6]:port": схему отрезаем
        peers.map { it.substringAfter("://") }.forEach { address ->
            val port = address.substringAfterLast(':').toIntOrNull() ?: return@forEach
            val host = address.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
            runCatching { fresh.swig().connect_peer(TcpEndpoint(host, port).swig()) }
        }
        return true
    }

    // The disk thread deletes the files after the torrent has left the session
    private fun awaitDeleted(dir: File) {
        val start = System.currentTimeMillis()
        waitUninterrupted({ dir.walk().none { it.isFile } || System.currentTimeMillis() - start >= ADD_TIMEOUT_MS }) { Thread.sleep(WAIT_STEP_MS) }
    }

    /** How much the torrents may still take on the disk. */
    private fun freeBytes(): Long = (appContext.cacheDir.usableSpace - DISK_RESERVE_BYTES).coerceAtLeast(0)

    /**
     * Открывает файл раздачи для чтения. Раздачу из прошлого запуска (продолжить просмотр) ищет по хешу через DHT.
     */
    fun openFile(hash: String, fileIndex: Int): FileStream {
        // shortcut: без исходной ссылки (раздача из прошлого запуска) только DHT и общие трекеры
        if (!torrents.containsKey(hash)) files[hash]?.let { openTorrent(it) } ?: openMagnet(magnets[hash] ?: TorrentLogic.magnetForHash(hash))
        var handle = awaitHandle(hash)
        val info = awaitMetadata(handle)
        if (fileIndex >= info.numFiles()) throw IOException("No file $fileIndex in torrent")
        if (switchFile(hash, fileIndex, info, handle)) handle = awaitHandle(hash).also { awaitMetadata(it) }
        // Куски файла с приоритетом 0 libtorrent пишет в .parts, а не в сам файл: файл включаем,
        // а что качать, решают приоритеты кусков (FileStream сразу их выставит)
        val torrent = torrents[hash] ?: throw IOException("Torrent closed")
        enableFile(torrent, handle, info, fileIndex)
        return FileStream(handle, torrent, info, fileIndex, File(handle.savePath(), info.files().filePath(fileIndex))).also { handle.resume() }
    }

    /**
     * Downloads a small file of an open torrent (a poster next to the video) without switching the played file.
     * Null if it is too big or did not arrive in [timeoutMs].
     */
    fun readSmallFile(hash: String, fileIndex: Int, timeoutMs: Long): ByteArray? {
        val handle = awaitHandle(hash)
        val info = awaitMetadata(handle)
        val torrent = torrents[hash] ?: return null
        val storage = info.files()
        val size = storage.fileSize(fileIndex)
        if (fileIndex >= info.numFiles() || size <= 0 || size > TorrentLogic.MAX_POSTER_BYTES) return null
        val path = File(handle.savePath(), storage.filePath(fileIndex))
        // Pieces of a priority-0 file go to .parts, not to the file (see openFile)
        enableFile(torrent, handle, info, fileIndex)
        // The stream's edge ranges cover a small file whole, with top priority
        val stream = FileStream(handle, torrent, info, fileIndex, path, isBackground = true)
        handle.resume()
        try {
            val offset = storage.fileOffset(fileIndex)
            val pieces = TorrentLogic.pieceAt(offset, 0, info.pieceLength())..TorrentLogic.pieceAt(offset, size - 1, info.pieceLength())
            val end = System.currentTimeMillis() + timeoutMs
            synchronized(signal) {
                while (pieces.any { !handle.havePiece(it) }) {
                    if (!handle.isValid || System.currentTimeMillis() > end) return null
                    signal.wait(WAIT_STEP_MS)
                }
            }
            return path.readBytes()
        } finally {
            stream.close()
        }
    }

    /**
     * Reads parts of a torrent's file (a cover inside an MKV) without switching the played file.
     * [block] gets a reader of exact byte ranges; null if the reading takes longer than [timeoutMs].
     */
    fun <T> readFile(hash: String, fileIndex: Int, timeoutMs: Long, block: (size: Long, read: (Long, Int) -> ByteArray) -> T): T? {
        val handle = awaitHandle(hash)
        val info = awaitMetadata(handle)
        val torrent = torrents[hash] ?: return null
        if (fileIndex >= info.numFiles()) return null
        enableFile(torrent, handle, info, fileIndex)
        val stream = FileStream(handle, torrent, info, fileIndex, File(handle.savePath(), info.files().filePath(fileIndex)), isBackground = true)
        handle.resume()
        // FileStream.read waits for pieces as long as needed: a watchdog interrupts it after the timeout
        val reader = Thread.currentThread()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = thread(isDaemon = true, name = "torrent-read-timeout") {
            try { Thread.sleep(timeoutMs) } catch (_: InterruptedException) { return@thread }
            if (!done.get()) reader.interrupt()
        }
        try {
            return block(stream.size) { position, length ->
                val n = min(length.toLong(), stream.size - position).toInt().coerceAtLeast(0)
                val out = ByteArray(n)
                var got = 0
                while (got < n) {
                    val r = stream.read(out, got, n - got, position + got)
                    if (r <= 0) break
                    got += r
                }
                if (got == n) out else out.copyOf(got)
            }
        } catch (_: InterruptedException) {
            return null
        } finally {
            done.set(true)
            watchdog.interrupt()
            Thread.interrupted() // a late interrupt must not leak to the caller
            stream.close()
        }
    }

    /**
     * Состояние раздачи для экрана плеера: скорость (байт/с), пиры, скачано из файла и его размер,
     * скачано подряд от места просмотра, [room] - how much more fits on the disk, [atMs] - when [fileDone] was read (monotonic).
     */
    data class Stats(
        val downloadRate: Long, val peers: Int, val fileDone: Long, val fileSize: Long, val readyAhead: Long, val room: Long, val atMs: Long
    )

    /** [positionMs] из [durationMs] - место просмотра: от него считается "скачано подряд" (длительность неизвестна - от начала). */
    // Под общей блокировкой с add/switchFile: torrentFile() не должен пережить удаление раздачи
    @Synchronized
    fun stats(hash: String, fileIndex: Int, positionMs: Long, durationMs: Long, playbackSpeed: Float): Stats? {
        val sm = session ?: return null
        val handle = sm.find(Sha1Hash.parseHex(hash))?.takeIf { it.isValid } ?: return null
        // The pieces come with it: havePiece waits for libtorrent each time, and hundreds of calls took 24 s on a TV box
        val status = handle.status(TorrentHandle.QUERY_PIECES)
        if (!status.hasMetadata()) return null
        val info = handle.torrentFile() ?: return null
        if (fileIndex >= info.numFiles()) return null
        val done = handle.fileProgress().getOrNull(fileIndex) ?: 0L
        val at = SystemClock.elapsedRealtime()
        val storage = info.files()
        val size = storage.fileSize(fileIndex)
        // The bytes before the start of the stream are not needed and may stay missing, but the estimate may get there
        val streamStart = torrents[hash]?.reader?.takeIf { it.fileIndex == fileIndex && !it.closed }?.startPosition ?: 0L
        val position = maxOf(TorrentLogic.byteAt(positionMs, durationMs, size), streamStart)
        val blocks = torrents[hash]?.blocks
        val have = status.pieces()
        val ready = TorrentLogic.readyFrom(storage.fileOffset(fileIndex), position, size, info.pieceLength(), { it < have.size() && have.getBit(it) }, BLOCK_SIZE) { piece, block ->
            blocks?.get(piece)?.let { synchronized(it) { it.get(block) } } == true
        }
        val bytesPerSecond = if (durationMs > 0) (size * 1000.0 / durationMs * playbackSpeed).toLong() else 0
        torrents[hash]?.tuner?.takeIf { bytesPerSecond > 0 }?.let { tuner ->
            val before = tuner.limit
            val limit = tuner.update(
                System.nanoTime() / 1_000_000, positionMs, status.downloadPayloadRate().toLong(), bytesPerSecond, status.isFinished, status.numConnections()
            )
            if (limit != before) {
                Log.d(TAG, "Limit of peers: $before -> $limit")
                handle.swig().set_max_connections(limit)
            }
        }
        torrents[hash]?.queueTuner?.update(
            System.nanoTime() / 1_000_000, positionMs, status.downloadPayloadRate().toLong(), bytesPerSecond, status.isFinished, status.numPeers()
        )
        updateQueueSeconds()
        // After an error nothing more is downloaded
        val room = if (torrents[hash]?.diskError != null) 0L else freeBytes() / info.pieceLength() * info.pieceLength()
        return Stats(status.downloadPayloadRate().toLong(), status.numPeers(), done, size, ready, room, at)
    }

    /** A file of an open torrent for seek previews: read without a [FileStream], which would move the download window. */
    class PeekFile internal constructor(
        private val torrent: Torrent, private val handle: TorrentHandle, val path: File, val size: Long,
        private val fileOffset: Long, private val pieceLength: Int, private val numPieces: Int
    ) {
        fun pieceAt(position: Long): Int = TorrentLogic.pieceAt(fileOffset, position, pieceLength)

        /** How many bytes can be read at [position], 0 if it is not downloaded. */
        fun readyBytes(position: Long): Long {
            if (!handle.isValid) return 0L
            val piece = pieceAt(position)
            // As for the player: the blocks of an unfinished piece are on the disk already
            val inPiece = ((fileOffset + position) % pieceLength).toInt()
            val blocks = torrent.readyBlocks(piece, inPiece / BLOCK_SIZE)
            if (blocks > 0) return blocks.toLong() * BLOCK_SIZE - inPiece % BLOCK_SIZE
            return if (handle.havePiece(piece)) TorrentLogic.bytesLeftInPiece(fileOffset, position, pieceLength) else 0L
        }

        /**
         * Asks for the piece at [position]. [isUrgent]: the user is looking at this place; see [hurry] for its turn among the
         * pieces of the player. Otherwise only if everything the player wants is downloaded.
         * False if the piece was not asked for. Null if it has to wait: with [isAlone] a piece does not share the speed with
         * another urgent one, except the piece at [instead] that it takes the place of.
         */
        fun want(position: Long, isUrgent: Boolean, isAlone: Boolean, instead: Long?): Boolean? {
            val piece = pieceAt(position)
            synchronized(wanted) {
                if (!isUrgent && !hasPieces(Priority.LOW)) return false
                val urgent = torrent.previewPieces.filterValues { it.priority != Priority.LOW }.keys
                if (isUrgent && isAlone && TorrentLogic.mustWait(piece, instead?.let(::pieceAt), urgent)) return null
                // Neighbouring frames are often in the same piece
                val want = torrent.previewPieces.getOrPut(piece) { PreviewWant() }
                want.count++
                if (isUrgent && want.priority == Priority.LOW) want.priority = Priority.DEFAULT
            }
            applyPriorities(torrent, handle, numPieces)
            return true
        }

        /**
         * While the user is looking puts the piece before those of the player if it has a reserve, and back behind them when it
         * is left without the piece it reads. To be called again and again: the player goes on meanwhile.
         */
        fun hurry(position: Long, isUrgent: Boolean) {
            val piece = pieceAt(position)
            synchronized(wanted) {
                val want = torrent.previewPieces[piece] ?: return
                val wasFirst = want.priority == Priority.TOP_PRIORITY
                val priority = when (TorrentLogic.previewTurn(isUrgent, wasFirst) { hasPieces(if (it) Priority.TOP_PRIORITY else Priority.DEFAULT) }) {
                    TorrentLogic.PreviewTurn.LAST -> Priority.LOW
                    TorrentLogic.PreviewTurn.FIRST -> Priority.TOP_PRIORITY
                    TorrentLogic.PreviewTurn.AFTER_PLAYER -> Priority.DEFAULT
                }
                if (priority == want.priority) return
                want.priority = priority
                if (wasFirst) dropDeadline(piece)
                if (applyPriorities(torrent, handle, numPieces) && priority == Priority.TOP_PRIORITY) handle.setPieceDeadline(piece, 0)
            }
        }

        fun forget(position: Long) {
            val piece = pieceAt(position)
            synchronized(wanted) {
                val want = torrent.previewPieces[piece] ?: return
                if (--want.count > 0) return
                torrent.previewPieces.remove(piece)
                if (want.priority == Priority.TOP_PRIORITY) dropDeadline(piece)
            }
            applyPriorities(torrent, handle, numPieces)
        }

        private fun dropDeadline(piece: Int) {
            if (handle.isValid && !handle.havePiece(piece)) handle.resetPieceDeadline(piece)
        }

        /** Whether the player has all it wants with this priority or a higher one. */
        private fun hasPieces(from: Priority): Boolean {
            if (!handle.isValid) return false
            // One call for all pieces, as in [stats]
            val have = handle.status(TorrentHandle.QUERY_PIECES).pieces()
            return wanted.filterKeys { it.torrent === torrent }.all { (stream, ranges) ->
                ranges.all { (range, priority) ->
                    priority.swig() < from.swig() || range.all { it >= numPieces || (it < have.size() && have.getBit(it)) || stream.hasRest(it) }
                }
            }
        }
    }

    /** Null if the torrent is not open. */
    @Synchronized
    fun peek(hash: String, fileIndex: Int): PeekFile? {
        val torrent = torrents[hash] ?: return null
        val handle = session?.find(Sha1Hash.parseHex(hash))?.takeIf { it.isValid } ?: return null
        val info = handle.torrentFile() ?: return null
        if (fileIndex >= info.numFiles()) return null
        val storage = info.files()
        return PeekFile(
            torrent, handle, File(handle.savePath(), storage.filePath(fileIndex)), storage.fileSize(fileIndex),
            storage.fileOffset(fileIndex), info.pieceLength(), info.numPieces()
        )
    }

    /** Works later, after the disk thread, and overwrites the priorities of all pieces: they are set again on [FilePrioAlert]. */
    private fun enableFile(torrent: Torrent, handle: TorrentHandle, info: TorrentInfo, fileIndex: Int) {
        torrent.numPieces = info.numPieces()
        // Once: until the alert libtorrent wants the whole file, and the peers would be asked for pieces of the old place
        if (fileIndex in torrent.enabledFiles) return
        handle.filePriority(fileIndex, Priority.DEFAULT)
        // The torrent may have been added anew meanwhile
        if (handle.swig().id() == torrent.id) torrent.enabledFiles += fileIndex
    }

    /** Предзагрузка перед стартом: окно чтения растягивается до [bytes] (0 - обычное окно). */
    fun setPreload(bytes: Long) {
        val isSame = preloadBytes == bytes
        preloadBytes = bytes
        val streams = synchronized(wanted) { wanted.keys.toList() }
        // More room may have appeared on the disk
        streams.forEach { if (!isSame || it.isCut) it.refreshWindow() }
    }

    /** Нужные куски открытых файлов - на загрузку, остальные - не качать (как clearPriority в TorrServer). */
    private fun setWanted(stream: FileStream, ranges: List<Pair<IntRange, Priority>>?, handle: TorrentHandle, numPieces: Int) {
        synchronized(wanted) { if (ranges == null) wanted.remove(stream) else wanted[stream] = ranges }
        applyPriorities(stream.torrent, handle, numPieces)
    }

    /** Пиры успели отключиться - сразу спрашиваем трекеры и DHT, а не ждем следующего анонса. */
    private fun findPeers(handle: TorrentHandle) {
        if (handle.isValid && handle.status().numPeers() == 0) {
            handle.forceReannounce()
            handle.forceDHTAnnounce()
        }
    }

    private fun applyPriorities(torrent: Torrent, handle: TorrentHandle, numPieces: Int): Boolean {
        val priorities = Array(numPieces) { Priority.IGNORE }
        synchronized(wanted) {
            // Только потоки этой раздачи: у других плееров свои раздачи со своими кусками
            wanted.filterKeys { it.torrent === torrent }.values.forEach { list ->
                list.forEach { (r, prio) -> for (p in r) if (prio.swig() > priorities[p].swig()) priorities[p] = prio }
            }
            torrent.previewPieces.forEach { (p, want) ->
                val prio = want.priority
                if (p < numPieces && prio.swig() > priorities[p].swig()) priorities[p] = prio
            }
            if (!handle.isValid) return false
            // Under the lock: an older list applied after a newer one would leave the player without its pieces
            handle.prioritizePieces(priorities)
        }
        return true
    }

    // Раздача появляется в сессии асинхронно, после ADD_TORRENT
    private fun awaitHandle(hash: String): TorrentHandle {
        val sm = session()
        val sha = Sha1Hash.parseHex(hash)
        val start = System.currentTimeMillis()
        synchronized(signal) {
            while (true) {
                sm.find(sha)?.takeIf { it.isValid }?.let { handle ->
                    // The alert of a hybrid torrent may come with its other hash
                    torrents[hash]?.takeIf { it.id == -1L }?.id = handle.swig().id()
                    return handle
                }
                if (System.currentTimeMillis() - start > ADD_TIMEOUT_MS) throw IOException("Torrent was not added")
                signal.wait(WAIT_STEP_MS)
            }
        }
    }

    private fun awaitMetadata(handle: TorrentHandle): TorrentInfo {
        val start = System.currentTimeMillis()
        synchronized(signal) {
            while (!handle.status().hasMetadata()) {
                if (System.currentTimeMillis() - start > METADATA_TIMEOUT_MS) throw IOException("Torrent metadata not found")
                if (System.currentTimeMillis() - start > UTP_AFTER_MS) setOutgoingUtp(true)
                signal.wait(WAIT_STEP_MS)
            }
        }
        val shared = handle.torrentFile() ?: throw IOException("Torrent metadata not found")
        // torrentFile() - указатель внутрь раздачи: после ее удаления (переход к другому файлу, закрытие)
        // это освобожденная память и падение в JNI. Держим свою копию
        return TorrentInfo(torrent_info(shared.swig()))
    }

    /**
     * Чтение одного файла раздачи. Окно загрузки едет за местом чтения.
     * Начало и конец файла качаются сразу при открытии: там заголовок и индекс контейнера.
     */
    class FileStream internal constructor(
        internal val handle: TorrentHandle,
        internal val torrent: Torrent,
        info: TorrentInfo,
        internal val fileIndex: Int,
        private val path: File,
        // A cover or a poster read next to the player: must not take the peers away from it
        internal val isBackground: Boolean = false
    ) : Closeable {

        private val storage = info.files()
        val size: Long = storage.fileSize(fileIndex)
        private val fileOffset = storage.fileOffset(fileIndex)
        private val pieceLength = info.pieceLength()
        private val numPieces = info.numPieces()
        private val lastPiece = if (size > 0) TorrentLogic.pieceAt(fileOffset, size - 1, pieceLength) else 0
        private val readahead = TorrentLogic.readaheadPieces(pieceLength)
        private val edges = TorrentLogic.edgeRanges(fileOffset, size, pieceLength)
        // Changed by the reading thread only, under the lock
        @Volatile
        private var windowFrom = -1
        private var windowEnd = -1
        // The piece at windowFrom is loaded from this block on. The blocks before it come after the whole window, or never
        @Volatile
        private var startBlock = 0
        // All that the reader needs of the piece at windowFrom is here
        private var isHere = false
        // libtorrent says so itself: some alerts were lost, see awaitData
        private var isWhole = false
        // Of the first read: a seek opens a new stream
        @Volatile
        internal var startPosition = 0L
            private set
        // The window is smaller than it should be: no room on the disk
        @Volatile
        internal var isCut = false
            private set
        // For the whole stream, not for a block: a swarm slower than the video would cancel its requests all the time
        private var retryAfter = STUCK_BLOCK_MS
        private var retriedAt = 0L
        private var retriedReceived = 0
        @Volatile
        internal var closed = false
            private set
        private var file: RandomAccessFile? = null

        // The start and the end of the file (header, index) early too, but after the place being read:
        // with one slow peer they would keep it waiting for tens of seconds
        private val edgeWants = edges.map { it to Priority.FIVE }
        // Without them while a place in the middle is waited for: they would take a part of the speed
        private var edgesNow = edgeWants

        init {
            // After a seek the window of the closed stream keeps the peers busy until the first read
            val isSeek = !isBackground && synchronized(wanted) { wanted.keys.any { it.torrent === torrent && it.closed } }
            if (!isSeek) {
                setWanted(this, edgeWants, handle, numPieces)
                findPeers(handle)
            }
        }

        /** Читает с [position] файла не дальше конца куска. Ждет кусок сколько нужно; отмена плеером - InterruptedException. */
        // Чтение блоками: экстрактор MKV читает индекс по несколько байт, и seek файла + вызовы libtorrent
        // на каждое такое чтение растягивают открытие на 15 с
        private val chunk = ByteArray(READ_CHUNK_BYTES)
        private var chunkStart = 0L
        private var chunkLength = 0

        fun read(buffer: ByteArray, offset: Int, length: Int, position: Long): Int {
            if (position < chunkStart || position >= chunkStart + chunkLength) {
                val piece = TorrentLogic.pieceAt(fileOffset, position, pieceLength)
                val inPiece = ((fileOffset + position) % pieceLength).toInt()
                val block = inPiece / BLOCK_SIZE
                if (piece != windowFrom || block < startBlock) {
                    if (windowFrom < 0) startPosition = position
                    moveWindow(piece, block)
                    // The next piece is here already: the swarm keeps up
                    if (isHere) retryAfter = STUCK_BLOCK_MS
                }
                val ready = awaitData(piece, block).toLong() * BLOCK_SIZE - inPiece % BLOCK_SIZE
                val limit = min(ready, TorrentLogic.bytesLeftInPiece(fileOffset, position, pieceLength))
                val toRead = min(READ_CHUNK_BYTES.toLong(), limit).toInt()
                val f = file ?: try {
                    RandomAccessFile(path, "r").also { file = it }
                } catch (e: FileNotFoundException) {
                    torrent.needsNewFiles = true
                    throw IOException(e)
                }
                f.seek(position)
                val n = f.read(chunk, 0, toRead)
                if (n <= 0) {
                    torrent.needsNewFiles = true
                    Log.w(TAG, "Short read: file $fileIndex at $position, on disk ${f.length()} of $size, exists=${path.exists()}")
                    return n
                }
                chunkStart = position
                chunkLength = n
            }
            val from = (position - chunkStart).toInt()
            val n = min(length, chunkLength - from)
            System.arraycopy(chunk, from, buffer, offset, n)
            return n
        }

        @Synchronized
        internal fun onPieceFinished(piece: Int) {
            if (piece == windowFrom || isCut) refreshWindow()
        }

        /** The window may grow: the piece being read may never be complete, see [hasRest]. */
        @Synchronized
        internal fun onBlockFinished(piece: Int) {
            if (!isHere && hasRest(piece)) refreshWindow()
        }

        /** Whether [piece] is the one being read and only the blocks before the start of the reading are missing. */
        internal fun hasRest(piece: Int): Boolean {
            val from = startBlock
            return piece == windowFrom &&
                torrent.readyBlocks(piece, from) > TorrentLogic.lastBlock(fileOffset, size, piece, pieceLength, BLOCK_SIZE) - from
        }

        /** Окно заново (изменился размер предзагрузки). */
        @Synchronized
        internal fun refreshWindow() {
            val from = windowFrom
            if (from >= 0) moveWindow(from, startBlock)
        }

        // The window ahead of the reader with steps of priority, like TorrServer. No deadlines: they make the pieces equal
        @Synchronized
        private fun moveWindow(piece: Int, block: Int) {
            if (closed) return
            val isJump = (piece !in windowFrom..windowEnd || (piece == windowFrom && block < startBlock)) && !isBackground
            if (piece != windowFrom) isWhole = false
            windowFrom = piece
            startBlock = block
            if (isBackground) return setWanted(this, edgeWants + (piece..piece to Priority.TOP_PRIORITY), handle, numPieces)
            torrent.reader = this
            // The window of the stream before the seek has done its job
            synchronized(wanted) { wanted.keys.removeAll { it.closed && it.torrent === torrent } }
            val window = maxOf(TorrentLogic.windowPieces(pieceLength, windowBytes), (preloadBytes / pieceLength).toInt() + 1)
            isHere = isWhole || hasRest(piece)
            edgesNow = if (isHere || edges.any { piece in it }) edgeWants else emptyList()
            val ahead = if (isHere) window
            else TorrentLogic.waitingPieces(pieceLength, (session?.downloadRate() ?: 0).toInt(), window)
            val end = min(piece + ahead, lastPiece)
            val room = freeBytes() / pieceLength
            isCut = room < end - piece
            windowEnd = if (isCut) {
                val have = handle.status(TorrentHandle.QUERY_PIECES).pieces()
                TorrentLogic.lastFittingPiece(piece, end, room) { it < have.size() && have.getBit(it) }
            } else end
            // The steps follow the speed: with a fixed near part a fast swarm would load mostly what is far ahead
            val steps = WINDOW_STEPS.map { (part, priority) -> piece..min(piece + maxOf(ahead / part, 1), windowEnd) to priority }
            setWanted(this, edgesNow + steps + (piece..piece to Priority.TOP_PRIORITY), handle, numPieces)
            // After a seek the peers would first send all that was asked for the old place
            handle.setPieceDeadline(piece, if (isJump && !isHere) -1 - block else block, START_BLOCK)
        }

        /** Takes [piece] and the next ones back from the peers that keep them, to be asked for anew from those that answer. */
        private fun retryPiece(piece: Int) {
            val stuck = piece..piece + (readahead - 1) / 2
            dropRequests(((stuck.last + 1..windowEnd) + edgesNow.flatMap { it.first }).filter { it !in stuck }, stuck.toList())
        }

        /**
         * Cancels what the peers have not sent yet, except the pieces to [keep] (not guaranteed, some may be cancelled too).
         * libtorrent has no call for it, but the first deadline cancels the requests of all pieces without one.
         * With nothing to keep the last of [spare] gets the deadline.
         */
        private fun dropRequests(keep: List<Int>, spare: List<Int> = emptyList()) {
            val previews = synchronized(wanted) { torrent.previewPieces.keys.toList() }
            // One call for all pieces: havePiece waits for libtorrent each time
            val have = handle.status(TorrentHandle.QUERY_PIECES).pieces()
            val isMissing = { p: Int -> p < have.size() && !have.getBit(p) }
            val kept = (keep + previews).filter(isMissing).ifEmpty { listOfNotNull(spare.drop(1).lastOrNull(isMissing)) }
            // While there is a deadline, a new one cancels nothing
            previews.filter(isMissing).forEach { handle.resetPieceDeadline(it) }
            kept.forEach { handle.setPieceDeadline(it, FAR_DEADLINE_MS) }
            // A synchronous call (not the cached status()): the deadlines are set and the cancelling is queued
            handle.status(true)
            // This lowers the priority of the piece, so all of them are set again
            kept.forEach { handle.resetPieceDeadline(it) }
            applyPriorities(torrent, handle, numPieces)
        }

        /** See [TorrentLogic.blocksInLine]. */
        private fun blocksInLine(piece: Int, block: Int): Int? {
            val blocks = torrent.blocks[piece]?.let { synchronized(it) { it.get(startBlock, maxOf(it.length(), startBlock)) } } ?: BitSet()
            return TorrentLogic.blocksInLine(blocks, block - startBlock, STUCK_OTHER_BLOCKS)
        }

        /** Waits for [block] of [piece]. How many blocks in a row from it on are here, [Int.MAX_VALUE] if the piece is complete. */
        private fun awaitData(piece: Int, block: Int): Int {
            val start = System.currentTimeMillis()
            var logged = start
            // Since when it is the turn of the block, or the line to it does not move
            var turnAt = start
            var received = torrent.blocksReceived.get()
            var inLine = -1
            var askedAt = start
            var hurriedAt = start
            while (true) {
                synchronized(signal) {
                    torrent.readyBlocks(piece, block).let { if (it > 0) return it }
                    if (!isHere) signal.wait(HURRY_MS)
                }
                // Only in case an alert was lost: libtorrent answers in up to 0.1 s on a TV box. Never under the lock: the alerts
                // wait for it, and the block is here long before the player learns of it
                if (isHere || System.currentTimeMillis() - askedAt >= HAVE_PIECE_MS) {
                    val isFirst = askedAt == start
                    askedAt = System.currentTimeMillis()
                    val isReady = handle.havePiece(piece)
                    if (piece == windowFrom && (isReady || isWhole || isHere)) synchronized(this) {
                        isWhole = isReady
                        refreshWindow()
                    }
                    if (isReady) return Int.MAX_VALUE
                    if (isFirst) findPeers(handle)
                }
                checkDisk(start)
                val now = System.currentTimeMillis()
                if (now - start > UTP_AFTER_MS) setOutgoingUtp(true)
                val line = blocksInLine(piece, block)
                // It moves if at least half of what comes is from it
                if (line != null && line > inLine && (line - inLine) * 2 >= torrent.blocksReceived.get() - received) {
                    inLine = line
                    turnAt = now
                    received = torrent.blocksReceived.get()
                }
                if (!isBackground && now - hurriedAt >= HURRY_MS) {
                    hurriedAt = now
                    handle.setPieceDeadline(piece, HURRY + block, START_BLOCK)
                }
                // Not under the lock: other readers and the alerts must not wait for it
                if (!isBackground && now - turnAt >= STUCK_BLOCK_MS && now - retriedAt >= retryAfter &&
                    torrent.blocksReceived.get() - maxOf(received, retriedReceived) >= STUCK_OTHER_BLOCKS
                ) {
                    retryPiece(piece)
                    retriedAt = now
                    retriedReceived = torrent.blocksReceived.get()
                    retryAfter = minOf(retryAfter * 2, MAX_RETRY_INTERVAL_MS)
                }
                if (now - logged >= STALL_LOG_MS) {
                    logged = now
                    val st = handle.status()
                    Log.d(TAG, "Waiting piece $piece ${(now - start) / 1000} s: has ${handle.pieceAvailability().getOrNull(piece)} of ${st.numPeers()} peers, ${st.downloadPayloadRate()} B/s, ${st.state()}")
                }
            }
        }

        /** What is waited for will not come if there is nowhere to write it. The player opens the file again after the error. */
        private fun checkDisk(waitingSince: Long) {
            val error = torrent.diskError
            val isFull = freeBytes() == 0L
            if (error == null && !isFull) return
            val isFinal = isFull && torrent.blocksReceived.get().toLong() * BLOCK_SIZE < MIN_TRIM_BYTES
            // The files of the previous torrent may still be being deleted
            if (isFinal && error == null && System.currentTimeMillis() - waitingSince < ADD_TIMEOUT_MS) return
            torrent.needsNewFiles = true
            if (isFinal) throw TorrentDiskFullException()
            Log.w(TAG, "Torrent is to be added anew: ${error ?: "no room on the disk"}")
            throw IOException(error ?: "No room on the disk")
        }

        // The window stays until the next stream sets its own. Without wanted pieces libtorrent tells the peers
        // it is not interested, they stop sending, and after every seek the speed grows from zero
        override fun close() {
            closed = true
            if (isBackground) setWanted(this, null, handle, numPieces)
            else thread(isDaemon = true, name = "TorrentWindow") {
                Thread.sleep(CLOSED_WINDOW_MS)
                // The torrent may be removed at any moment
                if (synchronized(wanted) { this in wanted }) runCatching { setWanted(this, null, handle, numPieces) }
            }
            try {
                file?.close()
            } finally {
                file = null
            }
        }
    }
}
