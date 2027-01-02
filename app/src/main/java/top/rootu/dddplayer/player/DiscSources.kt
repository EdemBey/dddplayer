package top.rootu.dddplayer.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.share.File as SmbFile
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.disc.DiscBytes
import top.rootu.dddplayer.disc.DiscEntry
import top.rootu.dddplayer.disc.DiscFiles
import top.rootu.dddplayer.disc.DiscSegment
import top.rootu.dddplayer.disc.IsoFiles
import top.rootu.dddplayer.disc.LocalFiles
import top.rootu.dddplayer.logic.DiscLogic
import top.rootu.dddplayer.logic.SmbAddress
import top.rootu.dddplayer.logic.SmbLogic
import top.rootu.dddplayer.logic.TorBoxLogic
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.min

/** Opens the disc at [uri]: an image through [dataSourceFactory], or a folder. */
@UnstableApi
internal fun openDisc(context: Context, uri: Uri, upstream: DataSource.Factory, noRangesMessage: String): DiscFiles {
    val torBoxKey = { SettingsRepository.getInstance(context).getTorBoxApiKey() }
    val dataSourceFactory = ResolvingDataSource.Factory(upstream) { spec ->
        val ref = TorBoxLogic.parseUri(spec.uri) ?: return@Factory spec
        spec.withUri(Uri.parse(TorBoxClient.requestDownloadUrl(torBoxKey(), ref.torrentId, ref.fileId)))
    }
    TorBoxLogic.parseDiscUri(uri)?.let { (torrentId, folder) ->
        val key = torBoxKey()
        val torrent = TorBoxClient.getTorrent(key, torrentId) ?: throw IOException("No such torrent")
        val files = TorBoxFiles(torrent.files, folder) { file ->
            DataSourceBytes(TorBoxLogic.buildUri(torrentId, file), dataSourceFactory, noRangesMessage, file.size) { e ->
                TorBoxClient.linkFailed(torrentId, file.id, e)
            }
        }
        return SavedTables(files, cacheOf(context, uri)) { path, target ->
            TorBoxClient.download(key, torrentId, (files.file(path) ?: throw IOException("No $path")).id, target)
        }
    }
    if (DiscLogic.isImage(uri.lastPathSegment.orEmpty())) {
        val ref = TorBoxLogic.parseUri(uri)
        val image = DataSourceBytes(uri, dataSourceFactory, noRangesMessage) { e ->
            if (ref != null) TorBoxClient.linkFailed(ref.torrentId, ref.fileId, e)
        }
        try {
            return IsoFiles(image)
        } catch (e: Throwable) {
            image.close()
            throw e
        }
    }
    if (uri.scheme.equals("smb", ignoreCase = true)) {
        return SavedTables(SmbFiles(SmbConnections.addressOf(uri) ?: throw IOException("Bad address")), cacheOf(context, uri))
    }
    return LocalFiles(File(uri.path ?: throw IOException("Bad address")))
}

/** Tens of MB for a disc with a rich menu, so only the last few discs are kept. */
private fun cacheOf(context: Context, disc: Uri): File {
    val all = File(context.cacheDir, "disc-tables")
    val own = File(all, UUID.nameUUIDFromBytes(disc.buildUpon().fragment(null).build().toString().toByteArray()).toString())
    own.mkdirs()
    val now = System.currentTimeMillis()
    own.setLastModified(now)
    // The process of a menu ends at once, whatever it was saving. The other process may be saving right now
    own.listFiles().orEmpty().forEach { if (it.name.startsWith("part") && now - it.lastModified() > 3_600_000) it.delete() }
    all.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(3).forEach { it.deleteRecursively() }
    return own
}

/**
 * Random access over any [DataSource]. The tables of a disc are small and lie close to each other, so blocks are kept
 * and short gaps are read through: otherwise every table would be a new request to the server.
 */
@UnstableApi
internal class DataSourceBytes(
    private val uri: Uri,
    private val factory: DataSource.Factory,
    private val noRangesMessage: String,
    /** If it is known, the server is not asked about it. */
    knownSize: Long? = null,
    private val onFailed: (IOException) -> Unit = {}
) : DiscBytes {

    private var source: DataSource? = null
    /** The block [source] is at the beginning of. */
    private var nextBlock = 0L
    private var closed = false
    private val blocks = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, ByteArray>) = size > MAX_BLOCKS
    }

    override val size: Long = knownSize ?: synchronized(this) {
        // Not from the beginning: only then a server shows whether it can send a part
        val rest = reopen(1L)
        val opened = source!!
        val isHttp = (opened.uri ?: uri).scheme?.startsWith("http", ignoreCase = true) == true
        val hasRanges = opened.responseHeaders.keys.any { it.equals("Content-Range", ignoreCase = true) }
        drop()
        if (isHttp && !hasRanges) {
            throw DataSourceException(noRangesMessage, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        if (rest == C.LENGTH_UNSET.toLong()) throw IOException("The length of the image is unknown")
        rest + 1
    }

    @Synchronized
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IOException("Closed")
        if (length == 0) return 0
        if (position >= size) return -1
        val index = position / BLOCK_SIZE
        val block = blocks[index] ?: load(index)
        val inBlock = (position % BLOCK_SIZE).toInt()
        val count = min(length, block.size - inBlock)
        System.arraycopy(block, inBlock, buffer, offset, count)
        return count
    }

    private fun load(index: Long): ByteArray {
        try {
            if (source == null || index < nextBlock || index - nextBlock > MAX_GAP) {
                // A search by time goes back in short steps, the next ones are taken together with this one
                val isStepBack = nextBlock - index in 1..MAX_STEP_BACK
                val first = if (isStepBack) maxOf(0L, index - MAX_GAP) else index
                reopen(first * BLOCK_SIZE)
                nextBlock = first
            }
            while (true) {
                val block = readBlock()
                blocks[nextBlock] = block
                if (nextBlock++ == index) return block
            }
        } catch (e: IOException) {
            // The next read, a retry of the player, begins with a new connection
            drop()
            onFailed(e)
            throw e
        }
    }

    private fun readBlock(): ByteArray {
        val block = ByteArray(min(BLOCK_SIZE, size - nextBlock * BLOCK_SIZE).toInt())
        var done = 0
        while (done < block.size) {
            val read = source!!.read(block, done, block.size - done)
            if (read <= 0) throw IOException("The image ends too early")
            done += read
        }
        return block
    }

    private fun reopen(position: Long): Long {
        drop()
        if (closed) throw IOException("Closed")
        val opened = factory.createDataSource()
        source = opened
        try {
            return opened.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
        } catch (e: IOException) {
            drop()
            throw e
        }
    }

    private fun drop() {
        val old = source ?: return
        source = null
        try {
            old.close()
        } catch (_: IOException) {
            // Nothing more is read from it
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        blocks.clear()
        drop()
    }

    private companion object {
        const val BLOCK_SIZE = 64 * 1024L
        const val MAX_BLOCKS = 32

        // In blocks
        const val MAX_GAP = 4L
        const val MAX_STEP_BACK = 32L
    }
}

/** A disc folder on an SMB server. */
internal class SmbFiles(private val root: SmbAddress) : DiscFiles {

    private fun address(path: String) =
        root.copy(path = path.split('/').filter { it.isNotEmpty() }.fold(root.path, SmbLogic::childPath))

    override fun list(path: String): List<DiscEntry>? = orNull {
        SmbConnections.list(address(path)).map { DiscEntry(it.name, it.isDirectory, it.size, it.modified) }
    }

    override fun open(path: String): DiscBytes? = orNull {
        val file = SmbConnections.openFile(address(path))
        try {
            SmbBytes(file, address(path))
        } catch (e: Throwable) {
            file.close()
            throw e
        }
    }

    private fun <T> orNull(block: () -> T): T? = try {
        block()
    } catch (e: SMBApiException) {
        when (e.status) {
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_NOT_A_DIRECTORY -> null
            else -> throw IOException(e)
        }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        // smbj throws runtime exceptions when the connection is lost
        throw IOException(e)
    }

    override fun close() = Unit

    private class SmbBytes(private var file: SmbFile, private val address: SmbAddress) : DiscBytes {
        override val size: Long = file.getFileInformation(FileStandardInformation::class.java).endOfFile

        private val ahead = ReadAhead(fetch = ::fetch)

        @Synchronized
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
            if (position >= size) -1 else ahead.read(position, buffer, offset, length, size - position)

        private fun fetch(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            return try {
                file.read(buffer, position, offset, length)
            } catch (e: SMBApiException) {
                throw IOException(e)
            } catch (_: Exception) {
                // The connection is lost, also after a menu waited for a while: the file is opened again, once
                try {
                    val again = SmbConnections.openFile(address)
                    close()
                    file = again
                    again.read(buffer, position, offset, length)
                } catch (e: IOException) {
                    throw e
                } catch (e: Exception) {
                    throw IOException(e)
                }
            }
        }

        @Synchronized
        override fun close() {
            try {
                file.close()
            } catch (_: Exception) {
                // The server closes it together with the session
            }
        }
    }
}

/** The bytes of one [DiscSegment] as a single file. */
@UnstableApi
internal class DiscDataSource(
    private val files: DiscFiles,
    private val segment: DiscSegment,
    isNetwork: Boolean
) : BaseDataSource(isNetwork) {

    private class Piece(val file: DiscBytes, val fileStart: Long, val start: Long, val length: Long)

    private val opened = ArrayList<DiscBytes>()
    private var pieces = emptyList<Piece>()
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        var joined = 0L
        val parts = segment.paths.mapNotNull { path ->
            val file = files.open(path) ?: return@mapNotNull null
            opened.add(file)
            (joined to file).also { joined += file.size }
        }
        if (parts.isEmpty()) throw DataSourceException(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)

        val list = ArrayList<Piece>()
        var length = 0L
        for (range in segment.ranges) {
            for ((fileStart, file) in parts) {
                val from = maxOf(range.first, fileStart)
                val end = minOf(range.last + 1, fileStart + file.size)
                if (from >= end) continue
                list.add(Piece(file, from - fileStart, length, end - from))
                length += end - from
            }
        }
        pieces = list
        if (dataSpec.position > length) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        position = dataSpec.position
        remaining = length - position
        if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = min(remaining, dataSpec.length)
        started = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val piece = pieces.first { position < it.start + it.length }
        val inPiece = position - piece.start
        val wanted = minOf(length.toLong(), remaining, piece.length - inPiece).toInt()
        val read = piece.file.read(piece.fileStart + inPiece, buffer, offset, wanted)
        if (read <= 0) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        position += read
        remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        opened.forEach { it.close() }
        opened.clear()
        pieces = emptyList()
        if (started) {
            started = false
            transferEnded()
        }
    }
}
