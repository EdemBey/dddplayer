package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import top.rootu.dddplayer.disc.DiscMenuEngine
import java.io.InterruptedIOException

/** One continuous part of the video under a disc menu. It is read once, from the beginning. */
@UnstableApi
class DiscMenuDataSource(private val engine: DiscMenuEngine, private val part: Int) : BaseDataSource(false) {

    private var uri: Uri? = null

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
            val read = engine.read(part, buffer, offset, length)
            if (read < 0) return C.RESULT_END_OF_INPUT
            if (read > 0) {
                bytesTransferred(read)
                return read
            }
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (uri == null) return
        uri = null
        transferEnded()
    }
}
