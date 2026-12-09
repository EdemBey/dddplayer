package top.rootu.dddplayer.player

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.decoder.av1.Libdav1dVideoRenderer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.video.Av1SampleDependencyParser
import androidx.media3.exoplayer.video.VideoRendererEventListener
import top.rootu.dddplayer.logic.Av1LoadGovernor
import top.rootu.dddplayer.logic.Av1OutputBuffers

/**
 * dav1d на слабом процессоре. Когда кадры выходят с опозданием, следующие неопорные кадры не декодируются:
 * неопорный кадр не служит опорой для других, поэтому его пропуск ничего не портит, только реже кадры, и
 * пропускается ровно столько, сколько не хватает. Стандартный рендерер такие кадры декодирует и выбрасывает
 * опоздавшими (работа впустую), а при отставании больше 0,5 с прыгает к ключевому кадру: картинка замирает
 * и скачет. Зерно выключается с выдержкой ([Av1LoadGovernor]), чтобы его вид не мигал.
 */
class Av1LightRenderer(
    allowedJoiningTimeMs: Long,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int,
    threads: Int,
    maxFrameDelay: Int,
    inputBuffers: Int,
    outputBuffers: Int,
    private val auto: Boolean
) : Libdav1dVideoRenderer(
    allowedJoiningTimeMs, eventHandler, eventListener, maxDroppedFramesToNotify,
    threads, maxFrameDelay, inputBuffers, outputBuffers, /* useCustomAllocator = */ false
) {
    private val parser = Av1SampleDependencyParser()
    private val governor = Av1LoadGovernor()
    private var skipped = 0
    // Для журнала (читается с главного потока раз в секунду, неточность в один кадр не важна)
    @Volatile var lateMaxUs = 0L
    @Volatile var lateSumUs = 0L
    @Volatile var lateFrames = 0
    val isLight: Boolean get() = governor.light
    val stage: Int get() = governor.stage
    /** Запас готовых кадров у текущего декодера (для журнала). */
    @Volatile var queueFrames = outputBuffers
        private set

    // Запас выбирается по видео до создания декодера: createDecoder у Libdav1dVideoRenderer final и берет
    // его из закрытого поля. Не вышло - остается значение из конструктора
    override fun onInputFormatChanged(formatHolder: FormatHolder) {
        formatHolder.format?.let { f ->
            val n = Av1OutputBuffers.count(
                f.width, f.height, Av1OutputBuffers.highBitDepth(f.initializationData.firstOrNull()),
                Runtime.getRuntime().maxMemory()
            )
            val field = OUTPUT_BUFFERS_FIELD
            if (field != null && runCatching { field.setInt(this, n) }.isSuccess) {
                queueFrames = n
                Log.i(TAG, "output buffers $n for ${f.width}x${f.height}")
            }
        }
        super.onInputFormatChanged(formatHolder)
    }

    /** Опоздание показанных кадров с прошлого вызова: (среднее, наибольшее) в мс. */
    fun takeLateness(): Pair<Int, Int> {
        val n = lateFrames
        val r = (if (n > 0) (lateSumUs / n / 1000).toInt() else 0) to (lateMaxUs / 1000).toInt()
        lateFrames = 0; lateSumUs = 0; lateMaxUs = 0
        return r
    }
    private var lastLogMs = 0L
    private var lastPositionUs = 0L
    // Сколько следующих неопорных кадров можно не декодировать
    private var skipCredit = 0

    private fun counters() =
        "rendered=${decoderCounters.renderedOutputBufferCount} dropped=${decoderCounters.droppedBufferCount} skipped=$skipped"

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        super.onQueueInputBuffer(buffer)
        val data = buffer.data ?: return
        // Парсеру нужны заголовки последовательности, они в ключевых кадрах
        if (buffer.isKeyFrame) {
            parser.queueInputBuffer(data.duplicate())
            return
        }
        if (!auto || skipCredit == 0 || buffer.isEncrypted) return
        // Сэмпл AV1 (temporal unit) может нести и опорный кадр, и неопорный: оставляем только опорную часть
        val limit = parser.sampleLimitAfterSkippingNonReferenceFrame(data.duplicate(), false)
        when {
            limit in 1 until data.limit() -> data.limit(limit)
            // Весь сэмпл неопорный. Пустой сэмпл dav1d не примет, а в MP4/MKV разделителя кадров нет:
            // подаем только разделитель (temporal delimiter), картинки из него не будет
            limit == 0 && data.limit() >= 2 -> {
                data.put(0, TD_HEADER)
                data.put(1, 0)
                data.limit(2)
            }
            else -> return
        }
        skipped++
        skipCredit--
        decoderCounters.skippedInputBufferCount++
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        lastPositionUs = positionUs
        super.render(positionUs, elapsedRealtimeUs)
    }

    // Показанный кадр: опоздал ли он относительно позиции (у onProcessedOutputBuffer время кадра не передается)
    override fun renderOutputBuffer(outputBuffer: VideoDecoderOutputBuffer, presentationTimeUs: Long, outputFormat: Format) {
        onFrameOut(outputBuffer.timeUs)
        super.renderOutputBuffer(outputBuffer, presentationTimeUs, outputFormat)
    }

    // Выброшенный опоздавшим кадр
    override fun dropOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
        onFrameOut(Long.MIN_VALUE)
        super.dropOutputBuffer(outputBuffer)
    }

    private fun onFrameOut(timeUs: Long) {
        val now = SystemClock.elapsedRealtime()
        val earlyUs = if (timeUs == Long.MIN_VALUE) Long.MIN_VALUE else timeUs - lastPositionUs
        val behind = earlyUs < -BEHIND_US
        if (timeUs != Long.MIN_VALUE) {
            val late = maxOf(0L, -earlyUs)
            lateSumUs += late
            lateFrames++
            if (late > lateMaxUs) lateMaxUs = late
        }
        // Решение о пропуске действует на кадр через ~15 кадров конвейера, поэтому не флаг «сейчас опаздываем»,
        // а счет: каждый опоздавший кадр разрешает пропустить один следующий неопорный. Пропуск заменяет
        // выбрасывание уже декодированного кадра и стоит ноль, поэтому опозданий становится меньше, пока
        // пропускается ровно столько, сколько не хватает
        if (behind) skipCredit = minOf(skipCredit + 1, MAX_SKIP_CREDIT)
        if (auto && governor.onFrame(if (behind) -Av1LoadGovernor.LATE_US - 1 else 0, now)) {
            Av1Tuning.setLight(governor.light)
            Av1Tuning.setFilterCut((governor.stage - 1).coerceAtLeast(0))
            Log.i(TAG, "stage=${governor.stage} ${counters()}")
        }
        // Раз в 5 с в лог: по нему видно, справляется ли декодер
        if (now - lastLogMs >= 5_000) {
            lastLogMs = now
            Log.i(TAG, "stats stage=${governor.stage} ${counters()}")
        }
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamWasReset: Boolean) {
        super.onPositionReset(positionUs, joining, sampleStreamWasReset)
        parser.reset()
        skipCredit = 0
        governor.onReset(SystemClock.elapsedRealtime())
    }

    override fun onStarted() {
        super.onStarted()
        governor.onReset(SystemClock.elapsedRealtime())
    }

    override fun onDisabled() {
        // Итог для отчета тестировщика: показано, выброшено опоздавшими, не декодировано
        Log.i(TAG, "end ${counters()}")
        super.onDisabled()
        Av1Tuning.setLight(false)
        Av1Tuning.setFilterCut(0)
    }

    private companion object {
        const val TAG = "Av1LightRenderer"
        val OUTPUT_BUFFERS_FIELD = runCatching {
            Libdav1dVideoRenderer::class.java.getDeclaredField("numOutputBuffers").apply { isAccessible = true }
        }.onFailure { Log.w(TAG, "numOutputBuffers", it) }.getOrNull()
        // Media3 показывает кадры, опоздавшие до 30 мс, и выбрасывает остальные. Обычный показ - в пределах
        // ±25 мс (замер на эмуляторе), поэтому опоздавшим считаем кадр позже позиции больше чем на 25 мс
        const val BEHIND_US = 25_000L
        const val MAX_SKIP_CREDIT = 8
        // OBU_TEMPORAL_DELIMITER (тип 2) с has_size_field
        const val TD_HEADER: Byte = 0x12
    }
}
