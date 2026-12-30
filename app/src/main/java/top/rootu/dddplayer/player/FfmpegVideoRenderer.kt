package top.rootu.dddplayer.player

import android.os.Handler
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** MPEG-4 Part 2 (XviD, DivX), MPEG-2 (DVD, TV) and VC-1 (Blu-ray) through [FfmpegVideoDecoder] when no hardware decoder can play it. */
@UnstableApi
class FfmpegVideoRenderer(
    allowedJoiningTimeMs: Long,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int,
    /** Whether the device has its own decoder for this type, which is to be tried even above its declared limits. */
    private val isDeviceFirst: (String) -> Boolean
) : DecoderVideoRenderer(allowedJoiningTimeMs, eventHandler, eventListener, maxDroppedFramesToNotify) {

    private var decoder: FfmpegVideoDecoder? = null

    override fun getName() = "FfmpegVideoRenderer"

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        when {
            !supports(format.sampleMimeType) -> C.FORMAT_UNSUPPORTED_TYPE
            format.cryptoType != C.CRYPTO_TYPE_NONE -> C.FORMAT_UNSUPPORTED_DRM
            // It cannot rotate: a decoder of the device that can is better even when the built-in ones go first
            format.rotationDegrees != 0 || isDeviceFirst(format.sampleMimeType!!) -> C.FORMAT_EXCEEDS_CAPABILITIES
            else -> C.FORMAT_HANDLED
        }
    )

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): FfmpegVideoDecoder =
        FfmpegVideoDecoder(CODECS.getValue(format.sampleMimeType!!), format.initializationData.firstOrNull()).also { decoder = it }

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        decoder!!.renderToSurface(outputBuffer, surface)
        outputBuffer.release()
    }

    // The only output is a surface, the base class drops frames for anything else
    override fun setDecoderOutputMode(outputMode: Int) = Unit

    override fun releaseDecoder() {
        super.releaseDecoder()
        decoder = null
    }

    companion object {
        /** Names of the decoders in FFmpeg. The one of MPEG-2 plays MPEG-1 too. */
        private val CODECS = mapOf(
            MimeTypes.VIDEO_MP4V to "mpeg4",
            MimeTypes.VIDEO_MPEG to "mpeg2video",
            MimeTypes.VIDEO_MPEG2 to "mpeg2video",
            MimeTypes.VIDEO_VC1 to "vc1"
        )

        fun supports(mimeType: String?): Boolean =
            mimeType in CODECS && runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)
    }
}
