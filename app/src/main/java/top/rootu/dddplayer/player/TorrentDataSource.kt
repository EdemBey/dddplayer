package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import top.rootu.dddplayer.logic.TorrentLogic
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.math.min

/**
 * Чтение файла раздачи (torrent://хеш/индекс/имя) через [TorrentEngine]. Перемотка - чтение с нужного места:
 * движок сразу ставит дедлайны на куски с этой позиции.
 */
@UnstableApi
class TorrentDataSource : BaseDataSource(/* isNetwork= */ true) {

    private var stream: TorrentEngine.FileStream? = null
    private var uri: Uri? = null
    private var position = 0L
    private var bytesRemaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val ref = TorrentLogic.parseUri(dataSpec.uri)
            ?: throw DataSourceException(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        val opened = guarded(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED) {
            TorrentEngine.openFile(ref.infoHash, ref.fileIndex)
        }
        stream = opened
        if (dataSpec.position > opened.size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        position = dataSpec.position
        bytesRemaining = opened.size - position
        if (dataSpec.length != C.LENGTH_UNSET.toLong()) bytesRemaining = min(bytesRemaining, dataSpec.length)
        this.opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val current = stream ?: throw DataSourceException(PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val toRead = min(length.toLong(), bytesRemaining).toInt()
        val read = guarded(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) {
            current.read(buffer, offset, toRead, position)
        }
        // Данные кончились раньше размера файла - это сбой (файл пересоздан/удален), а не конец:
        // иначе плеер сочтет серию загруженной и уйдет на следующую. Ошибка IO - повтор на той же серии
        if (read <= 0) throw DataSourceException(
            IOException("Torrent file ended at $position of ${current.size}"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        )
        position += read
        bytesRemaining -= read
        bytesTransferred(read)
        return read
    }

    // Отмена загрузки плеером прерывает поток: ожидание куска бросает InterruptedException
    private inline fun <T> guarded(errorCode: Int, block: () -> T): T = try {
        block()
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException()
    } catch (e: DataSourceException) {
        throw e
    } catch (e: Exception) {
        throw DataSourceException(e as? IOException ?: IOException(e), errorCode)
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try {
            stream?.close()
        } finally {
            stream = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
