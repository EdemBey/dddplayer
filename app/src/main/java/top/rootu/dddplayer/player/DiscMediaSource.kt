package top.rootu.dddplayer.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ExtractorsFactory
import top.rootu.dddplayer.disc.DiscFiles
import top.rootu.dddplayer.disc.DiscReader
import top.rootu.dddplayer.disc.DiscTitle
import java.io.IOException
import java.util.concurrent.Executors

/**
 * The main film of a Blu-ray or DVD, a folder or an image. The disc is read in the background first,
 * then its pieces are played as one video.
 */
@UnstableApi
class DiscMediaSource(
    private val context: Context,
    private val item: MediaItem,
    private val dataSourceFactory: DataSource.Factory,
    private val extractorsFactory: (DiscTitle) -> ExtractorsFactory,
    private val loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    private val messages: Messages,
    /** External subtitles. They are only possible for a film in one piece: pieces cannot be merged with a whole file. */
    private val subtitles: List<MediaSource>,
    private val onSubtitlesSkipped: () -> Unit,
    private val onTitle: (Uri, DiscTitle) -> Unit
) : CompositeMediaSource<Unit>() {

    /** Texts of the error screen. */
    class Messages(val encrypted: String, val noFilm: String, val noRanges: String)

    /** One preparation: what it has opened is closed with it, even if it is still being read. */
    private class Session {
        @Volatile
        var released = false
        var files: DiscFiles? = null
    }

    private val uri = item.localConfiguration!!.uri
    private var session: Session? = null
    private var error: IOException? = null
    private var film: MediaSource? = null

    override fun getMediaItem(): MediaItem = item

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        val current = Session()
        session = current
        val handler: Handler = Util.createHandlerForCurrentLooper()
        executor.execute {
            val result = runCatching { read(current) }
            handler.post {
                if (current.released) return@post
                result.onSuccess { (files, title) ->
                    onTitle(uri, title)
                    val source = build(files, title)
                    // Preparing may ask for a period at once
                    film = source
                    prepareChildSource(Unit, source)
                }.onFailure {
                    Log.w("DiscMediaSource", "The disc is not read", it)
                    error = it as? IOException ?: IOException(it)
                }
            }
        }
    }

    private fun read(session: Session): Pair<DiscFiles, DiscTitle> {
        val files = openDisc(context, uri, dataSourceFactory, messages.noRanges)
        synchronized(session) {
            session.files = files
            if (session.released) files.close()
        }
        val title = DiscReader.readMainTitle(files, uri.fragment?.toIntOrNull()) ?: throw refusal(messages.noFilm)
        if (DiscReader.isEncrypted(files, title)) throw refusal(messages.encrypted)
        Log.i("DiscMediaSource", "${title.kind}: ${title.segments.size} pieces, ${title.durationUs / 1_000_000} s")
        return files to title
    }

    /** Unlike a plain IOException, it is not taken for a network failure, and the disc is not read again. */
    private fun refusal(message: String) =
        DataSourceException(message, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)

    private fun build(files: DiscFiles, title: DiscTitle): MediaSource {
        val isNetwork = !Util.isLocalFileUri(uri)
        val extractors = extractorsFactory(title)
        val parts = title.segments.map { segment ->
            ProgressiveMediaSource.Factory({ DiscDataSource(files, segment, isNetwork) }, extractors)
                .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                .createMediaSource(item)
        }
        if (parts.size == 1) {
            return if (subtitles.isEmpty()) parts[0] else MergingMediaSource(parts[0], *subtitles.toTypedArray())
        }
        if (subtitles.isNotEmpty()) onSubtitlesSkipped()
        val whole = ConcatenatingMediaSource2.Builder().setMediaItem(item)
        parts.forEachIndexed { index, part -> whole.add(part, title.segments[index].durationUs / 1000) }
        return whole.build()
    }

    override fun maybeThrowSourceInfoRefreshError() {
        error?.let { throw it }
        super.maybeThrowSourceInfoRefreshError()
    }

    override fun onChildSourceInfoRefreshed(childSourceId: Unit, mediaSource: MediaSource, newTimeline: Timeline) =
        refreshSourceInfo(newTimeline)

    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        film!!.createPeriod(id, allocator, startPositionUs)

    override fun releasePeriod(mediaPeriod: MediaPeriod) = film!!.releasePeriod(mediaPeriod)

    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        film = null
        error = null
        val old = session ?: return
        session = null
        old.released = true
        // Closing may wait for a read that is going on, it is not for the playback thread
        executor.execute { synchronized(old) { old.files?.close() } }
    }

    private companion object {
        val executor = Executors.newCachedThreadPool { Thread(it, "DiscReader").apply { isDaemon = true } }
    }
}
