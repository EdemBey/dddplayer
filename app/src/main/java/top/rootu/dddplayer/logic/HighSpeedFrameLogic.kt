package top.rootu.dddplayer.logic

import java.nio.ByteBuffer

/**
 * Плавное видео на ускорении: 60 к/с на 2x - это 120 декодированных кадров в секунду, слабые
 * ТВ-боксы (Amlogic S905X4) не успевают и сбрасывают кадры пачками. Ограничиваем частоту
 * кадров на экране, разрешение не трогаем. Включается и ужесточается только когда плеер теряет
 * кадры ([DropDetector]): легкие файлы, которые бокс тянет, остаются на 60 к/с.
 */
object HighSpeedFrameLogic {

    /**
     * Ступени ограничения. Экран 60 Гц больше 60 к/с не покажет, но без ограничения декодер на 2x разбирает
     * все 120: на 60 у H.264 лишние кадры отбрасываются до декодера, нагрузка вдвое меньше, на экране то же.
     */
    val CAP_LEVELS = floatArrayOf(60f, 45f, 30f, 24f)

    /** Пропустить кадр на выходе: слишком близко к предыдущему показанному. 0.9 - запас на дрожание меток. */
    fun shouldSkipOutput(speed: Float, maxFps: Float, lastShownPtsUs: Long?, ptsUs: Long): Boolean {
        if (speed <= 1f || lastShownPtsUs == null) return false
        val gapUs = ptsUs - lastShownPtsUs
        return gapUs >= 0 && gapUs < 0.9f * 1_000_000 * speed / maxFps
    }

    /**
     * Бюджет декодирования: доля кадров, которую успеваем декодировать, копится покадрово
     * (в порядке декодирования). Сверх бюджета выкидываются только неопорные кадры. Для AV1: там по сетке
     * [isOnShowGrid] декодеру оставалось больше работы (4K на 2x: 30-37 к/с против 60).
     */
    class DecodeBudget {
        private var budget = 0f

        /** @return true - кадр можно не декодировать */
        fun shouldSkip(speed: Float, frameRate: Float, maxFps: Float, isKeyFrame: Boolean, isNonReference: () -> Boolean): Boolean {
            if (speed <= 1f || frameRate <= 0f) {
                budget = 0f
                return false
            }
            // Без ограничения сверху: на 1 и выше кадр всегда декодируется, остаток переносится
            budget += maxFps / (frameRate * speed)
            if (budget >= 1f || isKeyFrame || !isNonReference()) {
                budget = maxOf(budget - 1f, -1f)
                return false
            }
            return true
        }
    }

    /**
     * Кадр ближайший к ровной сетке показа ([maxFps] на экране): такие кадры декодируем, остальные неопорные
     * пропускаем. Для H.264 и HEVC: [DecodeBudget] выкидывал соседние с опорными кадры подряд, и показ шел
     * неровно (H.264 на 60: 40 к/с вместо 60, HEVC 4K на 45: 23 к/с).
     * Частота кадров неизвестна - true (ничего не пропускаем).
     */
    fun isOnShowGrid(ptsUs: Long, speed: Float, maxFps: Float, frameRate: Float): Boolean {
        if (frameRate <= 0f) return true
        val slotUs = (1_000_000 * speed / maxFps).toLong()
        val frameUs = (1_000_000 / frameRate).toLong()
        if (slotUs <= frameUs) return true
        val phase = ptsUs.mod(slotUs) // Math.floorMod(long,long) есть только с API 24
        return minOf(phase, slotUs - phase) * 2 < frameUs
    }

    /**
     * Ступень ограничения из [CAP_LEVELS]. На ускорении сразу 60: экран 60 Гц больше не покажет, а декодеру
     * легче. Каждый раз, когда за окно [WINDOW_MS] выброшено [DROPS] кадров и больше, опускается на следующую.
     * С ограничением сбросов нет, поэтому обратно (до 60) поднимаемся пробой: через [PROBE_MIN_MS] на ступень
     * выше. Пошли сбросы - сразу назад, а следующая проба вдвое позже (до [PROBE_MAX_MS]); продержались
     * [PROBE_OK_MS] - ступень остается.
     * Первые [GRACE_MS] после старта, перемотки или смены скорости сбросы не считаются: там они бывают
     * и на легких файлах. После смены ступени - [SETTLE_MS]: декодер еще дорабатывает старую очередь,
     * и без паузы ступени проскакивались бы.
     */
    class DropDetector {
        private var speed = 1f
        private var level = 0
        private var windowStartMs = -1L
        private var windowStartDrops = 0
        private var graceUntilMs = -1L
        private var probeDelayMs = PROBE_MIN_MS
        private var nextProbeMs = Long.MAX_VALUE
        private var probeStartMs = -1L

        /** Старт или перемотка: ступень сохраняется, сбросы снова не считаются [GRACE_MS]. */
        fun onPositionReset(nowMs: Long) {
            windowStartMs = -1
            graceUntilMs = nowMs + GRACE_MS
        }

        /** @return предел к/с на экране, 0 - без ограничения */
        fun capFps(speed: Float, nowMs: Long, droppedTotal: Int): Float {
            if (speed != this.speed) {
                this.speed = speed
                level = 0
                probeDelayMs = PROBE_MIN_MS
                nextProbeMs = Long.MAX_VALUE
                probeStartMs = -1
                onPositionReset(nowMs)
            }
            if (speed <= 1f) return 0f
            if (nowMs < graceUntilMs) return currentCap()
            if (windowStartMs < 0 || nowMs - windowStartMs > WINDOW_MS) startWindow(nowMs, droppedTotal)

            if (droppedTotal - windowStartDrops >= DROPS) {
                if (probeStartMs >= 0) {
                    // Проба не удалась
                    probeStartMs = -1
                    probeDelayMs = minOf(probeDelayMs * 2, PROBE_MAX_MS)
                }
                if (level < CAP_LEVELS.size - 1) level++
                nextProbeMs = nowMs + probeDelayMs
                // Новая ступень оценивается с чистого окна после паузы
                windowStartMs = -1
                graceUntilMs = nowMs + SETTLE_MS
            } else if (probeStartMs >= 0 && nowMs - probeStartMs >= PROBE_OK_MS) {
                probeStartMs = -1
                probeDelayMs = PROBE_MIN_MS
                nextProbeMs = if (level == 0) Long.MAX_VALUE else nowMs + probeDelayMs
            } else if (level > 0 && probeStartMs < 0 && nowMs >= nextProbeMs) {
                level--
                probeStartMs = nowMs
                startWindow(nowMs, droppedTotal)
            }
            return currentCap()
        }

        private fun startWindow(nowMs: Long, droppedTotal: Int) {
            windowStartMs = nowMs
            windowStartDrops = droppedTotal
        }

        private fun currentCap(): Float = CAP_LEVELS[level]

        private companion object {
            const val GRACE_MS = 5000L
            const val SETTLE_MS = 2000L
            const val WINDOW_MS = 2000L
            const val DROPS = 10
            const val PROBE_MIN_MS = 30_000L
            const val PROBE_MAX_MS = 120_000L
            const val PROBE_OK_MS = 10_000L
        }
    }

    /**
     * Частота кадров по меткам входных буферов, когда контейнер ее не указал (MKV без DefaultDuration).
     * Метки идут в порядке декодирования (B-кадры), поэтому считаем по размаху пачки из [BATCH] кадров.
     */
    class FrameRateEstimator {
        var fps = 0f
            private set
        private var count = 0
        private var minUs = Long.MAX_VALUE
        private var maxUs = Long.MIN_VALUE

        fun onInput(timeUs: Long) {
            count++
            minUs = minOf(minUs, timeUs)
            maxUs = maxOf(maxUs, timeUs)
            if (count < BATCH) return
            val spanUs = maxUs - minUs
            // Пачка с перемоткой внутри дает чушь - пропускаем
            if (spanUs in 1..(BATCH * 100_000L)) fps = (count - 1) * 1_000_000f / spanUs
            count = 0
            minUs = Long.MAX_VALUE
            maxUs = Long.MIN_VALUE
        }

        private companion object {
            const val BATCH = 60
        }
    }

    /** Данные сэмпла в Annex-B (стартовые коды, экстракторы Media3 переводят в него). Смотрим первый слайс (тип 1 или 5). */
    fun isNonReferenceAvcFrame(data: ByteBuffer, end: Int): Boolean {
        val i = firstNal(data, end) { val type = it and 0x1F; type == 1 || type == 5 }
        return i >= 0 && (data.get(i).toInt() and 0x60) == 0
    }

    /** Первый слайс HEVC (VCL, тип до 31): (тип NAL shl 8) or TemporalId, -1 - не найден. */
    fun hevcSliceHeader(data: ByteBuffer, end: Int): Int {
        val i = firstNal(data, end) { (it shr 1) and 0x3F < 32 }
        if (i < 0 || i + 1 >= end) return -1
        val type = (data.get(i).toInt() shr 1) and 0x3F
        val temporalId = (data.get(i + 1).toInt() and 0x07) - 1
        return (type shl 8) or (temporalId and 0xFF)
    }

    /**
     * Неопорный кадр HEVC (как NalUnitUtil в Media3): тип "_N" (TRAIL_N, TSA_N, RADL_N, RASL_N... - четные до 14)
     * на верхнем временном слое. Такие кадры x265 дает для "листовых" B-кадров.
     */
    fun isNonReferenceHevc(header: Int, maxTemporalId: Int): Boolean {
        val type = header shr 8
        return type <= 14 && type % 2 == 0 && (header and 0xFF) == maxTemporalId
    }

    /** Индекс заголовка первого NAL после стартового кода, для которого [match] истинно; -1 - нет. */
    private inline fun firstNal(data: ByteBuffer, end: Int, match: (Int) -> Boolean): Int {
        var zeros = 0
        for (i in 0 until end) {
            val b = data.get(i).toInt() and 0xFF
            if (b == 0) {
                zeros++
                continue
            }
            if (b == 1 && zeros >= 2 && i + 1 < end && match(data.get(i + 1).toInt() and 0xFF)) return i + 1
            zeros = 0
        }
        return -1
    }
}
