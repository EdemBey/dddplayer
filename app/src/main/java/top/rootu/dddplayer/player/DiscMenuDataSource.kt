package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.InterruptedIOException

/** One continuous part of the video under a disc menu. It is read once, from the beginning. */
@UnstableApi
class DiscMenuDataSource(private val menu: DiscMenuClient, private val part: Int) : BaseDataSource(false) {

    private var uri: Uri? = null
    // The player reads in small pieces, and every question to the other process has its price
    private var piece = ByteArray(0)
    private var used = 0

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            // The player drops a load by an interruption
            if (Thread.interrupted()) throw InterruptedIOException()
            if (used < piece.size) {
                val count = minOf(length, piece.size - used)
                piece.copyInto(buffer, offset, used, used + count)
                used += count
                bytesTransferred(count)
                return count
            }
            piece = menu.read(part, PIECE) ?: return C.RESULT_END_OF_INPUT
            used = 0
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (uri == null) return
        uri = null
        transferEnded()
    }

    private companion object {
        const val PIECE = 128 * 1024
    }
}
