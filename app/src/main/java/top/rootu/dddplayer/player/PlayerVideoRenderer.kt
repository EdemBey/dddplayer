package top.rootu.dddplayer.player

import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.Av1SampleDependencyParser
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.DolbyVisionLogic
import top.rootu.dddplayer.logic.HighSpeedFrameLogic
import java.nio.ByteBuffer

/**
 * Видеорендерер плеера (MediaCodec) с параметрами как в DefaultRenderersFactory и двумя поправками:
 *
 * - [mapDvToHevc] - режим совместимости Dolby Vision (подмена декодера DV на HEVC). Селектор декодеров видит
 *   только MIME-тип, поэтому профиль проверяется здесь: потоки без совместимого слоя HEVC (профиль 5 и др.)
 *   получают обычный выбор декодера вместо подмены;
 * - декодеры HiSilicon не умеют менять поверхность на ходу: после ухода в настройки (декодер переключен на
 *   временную поверхность) возврат на SurfaceView падал в setOutputSurface ("cannot change usage"),
 *   оверлей оставался зеленым. Для них декодер пересоздается при смене поверхности (штатный обход Media3);
 * - на ускорении частота на экране ограничена: в авто - ступенями [HighSpeedFrameLogic.CAP_LEVELS], когда плеер
 *   начал терять кадры, или фиксированным пределом из настроек;
 *   у H.264, HEVC и AV1 лишние неопорные кадры не декодируются (60 к/с на 2x лагало на слабых боксах),
 *   см. [HighSpeedFrameLogic].
 */
@UnstableApi
class PlayerVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val mapDvToHevc: Boolean,
    /** Частота кадров на ускорении из настроек: авто ([HighSpeedFrameLogic.DropDetector]), выкл или фиксированный предел */
    private val speedFps: Int
) : MediaCodecVideoRenderer(builder) {

    override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int =
        super.supportsFormat(selectorFor(mediaCodecSelector, format), format)

    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean
    ): List<MediaCodecInfo> =
        super.getDecoderInfos(selectorFor(mediaCodecSelector, format), format, requiresSecureDecoder)

    private fun selectorFor(selector: MediaCodecSelector, format: Format): MediaCodecSelector =
        if (mapDvToHevc && format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
            !DolbyVisionLogic.canPlayAsHevc(format.codecs)
        ) {
            MediaCodecSelector.DEFAULT
        } else {
            selector
        }

    private val dropDetector = HighSpeedFrameLogic.DropDetector()
    private val decodeBudget = HighSpeedFrameLogic.DecodeBudget()
    private val frameRateEstimator = HighSpeedFrameLogic.FrameRateEstimator()
    private var lastShownPtsUs: Long? = null
    private var hevcMaxTemporalId = 0
    private val av1Parser = Av1SampleDependencyParser()

    // Media3 в видеорендерере вызывает только этот хук (shouldSkipDecoderInputBuffer не используется)
    override fun shouldDiscardDecoderInputBuffer(buffer: DecoderInputBuffer): Boolean {
        val format = codecInputFormat
        val data = buffer.data
        frameRateEstimator.onInput(buffer.timeUs)
        // В MKV частота кадров часто не указана
        val frameRate = format?.frameRate?.takeIf { it > 0 } ?: frameRateEstimator.fps
        // Слои HEVC отслеживаем по всем кадрам: кадр "_N" неопорный только на верхнем слое
        val hevcHeader = if (format?.sampleMimeType == MimeTypes.VIDEO_H265 && data != null) {
            HighSpeedFrameLogic.hevcSliceHeader(data, data.position()).also {
                if (it >= 0) hevcMaxTemporalId = maxOf(hevcMaxTemporalId, it and 0xFF)
            }
        } else -1
        val capFps = capFps()
        if (capFps > 0 && format != null && !buffer.isEncrypted && data != null &&
            decodeBudget.shouldSkip(playbackSpeed, frameRate, capFps, buffer.isKeyFrame) {
                isNonReference(format, data, hevcHeader)
            }
        ) {
            buffer.clear()
            decoderCounters.skippedInputBufferCount++
            return true
        }
        return super.shouldDiscardDecoderInputBuffer(buffer)
    }

    private fun isNonReference(format: Format, data: ByteBuffer, hevcHeader: Int): Boolean = when (format.sampleMimeType) {
        MimeTypes.VIDEO_H264 -> HighSpeedFrameLogic.isNonReferenceAvcFrame(data, data.position())
        MimeTypes.VIDEO_H265 -> hevcHeader >= 0 && HighSpeedFrameLogic.isNonReferenceHevc(
            hevcHeader, if (format.maxSubLayers > 0) format.maxSubLayers - 1 else hevcMaxTemporalId
        )
        // Весь сэмпл (temporal unit) из неопорных кадров - так же решает Media3 для опоздавших кадров AV1
        MimeTypes.VIDEO_AV1 -> av1Parser.sampleLimitAfterSkippingNonReferenceFrame(
            data.asReadOnlyBuffer().flip() as ByteBuffer, false
        ) == 0
        else -> false
    }

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        // Парсеру AV1 нужны заголовки последовательности, они в ключевых кадрах
        val data = buffer.data
        if (codecInputFormat?.sampleMimeType == MimeTypes.VIDEO_AV1 && buffer.isKeyFrame && data != null) {
            av1Parser.queueInputBuffer(data)
        }
        super.onQueueInputBuffer(buffer)
    }

    override fun processOutputBuffer(
        positionUs: Long,
        elapsedRealtimeUs: Long,
        codec: MediaCodecAdapter?,
        buffer: ByteBuffer?,
        bufferIndex: Int,
        bufferFlags: Int,
        sampleCount: Int,
        bufferPresentationTimeUs: Long,
        isDecodeOnlyBuffer: Boolean,
        isLastBuffer: Boolean,
        format: Format
    ): Boolean {
        val capFps = capFps()
        if (capFps > 0 && codec != null && !isDecodeOnlyBuffer && !isLastBuffer &&
            HighSpeedFrameLogic.shouldSkipOutput(playbackSpeed, capFps, lastShownPtsUs, bufferPresentationTimeUs)
        ) {
            skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs)
            return true
        }
        val processed = super.processOutputBuffer(
            positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount,
            bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format
        )
        if (processed) lastShownPtsUs = bufferPresentationTimeUs
        return processed
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamWasReset: Boolean) {
        super.onPositionReset(positionUs, joining, sampleStreamWasReset)
        dropDetector.onPositionReset(SystemClock.elapsedRealtime())
        av1Parser.reset()
    }

    private fun capFps(): Float = when {
        speedFps == SettingsRepository.SPEED_FPS_AUTO ->
            dropDetector.capFps(playbackSpeed, SystemClock.elapsedRealtime(), decoderCounters.droppedBufferCount)
        playbackSpeed > 1f && speedFps > 0 -> speedFps.toFloat()
        else -> 0f
    }

    override fun codecNeedsSetOutputSurfaceWorkaround(name: String): Boolean =
        name.startsWith(HISILICON_DECODER_PREFIX) || super.codecNeedsSetOutputSurfaceWorkaround(name)

    private companion object {
        const val HISILICON_DECODER_PREFIX = "OMX.hisi."
    }
}
