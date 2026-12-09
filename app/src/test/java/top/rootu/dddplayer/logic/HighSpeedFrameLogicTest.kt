package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class HighSpeedFrameLogicTest {

    private fun avc(vararg bytes: Int): ByteBuffer = ByteBuffer.wrap(ByteArray(bytes.size) { bytes[it].toByte() })

    @Test
    fun `non reference slice after SEI`() {
        // SEI (0x06), затем слайс с nal_ref_idc = 0 (0x01)
        val data = avc(0, 0, 0, 1, 0x06, 0x05, 0x80, 0, 0, 1, 0x01, 0x9A)
        assertTrue(HighSpeedFrameLogic.isNonReferenceAvcFrame(data, data.limit()))
    }

    @Test
    fun `reference slice and IDR are kept`() {
        val ref = avc(0, 0, 0, 1, 0x41, 0x9A)
        val idr = avc(0, 0, 1, 0x65, 0x88)
        assertFalse(HighSpeedFrameLogic.isNonReferenceAvcFrame(ref, ref.limit()))
        assertFalse(HighSpeedFrameLogic.isNonReferenceAvcFrame(idr, idr.limit()))
    }

    @Test
    fun `output capped also at 1x`() {
        // 60 к/с на 2x: кадры через 16.7 мс, порог 40 мс - показываем каждый третий
        assertTrue(HighSpeedFrameLogic.shouldSkipOutput(2f, 45f, 0, 16_667))
        assertFalse(HighSpeedFrameLogic.shouldSkipOutput(2f, 45f, 0, 50_000))
        assertTrue(HighSpeedFrameLogic.shouldSkipOutput(1f, 45f, 0, 16_667))
        assertFalse(HighSpeedFrameLogic.shouldSkipOutput(1f, 60f, 0, 16_667))
        assertFalse(HighSpeedFrameLogic.shouldSkipOutput(2f, 45f, null, 16_667))
        // 25 к/с на 2x (50 на экране) не режем
        assertFalse(HighSpeedFrameLogic.shouldSkipOutput(2f, 45f, 0, 40_000))
    }

    @Test
    fun `decode budget keeps about 45 fps`() {
        val budget = HighSpeedFrameLogic.DecodeBudget()
        // 60 к/с на 2x, все кадры неопорные: декодируем 45 из 120
        val decoded = (0 until 1200).count { !budget.shouldSkip(2f, 60f, 45f, false) { true } }
        assertEquals(450f, decoded.toFloat(), 2f)
        // На 1x с пределом выше частоты видео ничего не выкидываем
        assertFalse(HighSpeedFrameLogic.DecodeBudget().shouldSkip(1f, 30f, 45f, false) { true })
    }

    @Test
    fun `show grid keeps evenly spaced frames`() {
        fun onGrid(fps: Float, speed: Float, cap: Float): List<Int> =
            (0 until 1200).filter { HighSpeedFrameLogic.isOnShowGrid((it * 1_000_000L / fps).toLong(), speed, cap, fps) }
        // 60 к/с на 2x, предел 60: каждый второй кадр
        val at60 = onGrid(60f, 2f, 60f)
        assertEquals(600, at60.size)
        assertTrue(at60.zipWithNext().all { (a, b) -> b - a == 2 })
        // Предел 45: около 45 из 120, шаг 2-3 кадра
        val at45 = onGrid(60f, 2f, 45f)
        assertEquals(450f, at45.size.toFloat(), 5f)
        assertTrue(at45.zipWithNext().all { (a, b) -> b - a in 2..3 })
        // 30 к/с на 2x (60 на экране) и 1x - не режем
        assertEquals(1200, onGrid(30f, 2f, 60f).size)
        // Частота неизвестна - не режем
        assertTrue(HighSpeedFrameLogic.isOnShowGrid(12_345, 2f, 60f, 0f))
    }

    @Test
    fun `show grid handles negative timestamps like floor mod`() {
        // слот 33333 мкс (30 к/с на 1x, предел 30), кадры 60 к/с: pts -16667 это фаза 16666, не на сетке
        assertEquals(
            HighSpeedFrameLogic.isOnShowGrid(33_333 * 3 - 16_667, 1f, 30f, 60f),
            HighSpeedFrameLogic.isOnShowGrid(-16_667, 1f, 30f, 60f)
        )
        assertTrue(HighSpeedFrameLogic.isOnShowGrid(-33_333, 1f, 30f, 60f))
    }

    @Test
    fun `Long mod matches Math floorMod`() {
        val r = java.util.Random(1)
        val edge = longArrayOf(0, 1, -1, 33_333, -33_333, Long.MAX_VALUE, Long.MIN_VALUE + 1)
        val values = edge.toList() + List(100_000) { r.nextLong() / (1L shl r.nextInt(60)) }
        val divisors = listOf(1L, 2L, 3L, 16_667L, 33_333L, 500_000L, Long.MAX_VALUE)
        for (d in divisors) for (v in values) assertEquals("$v mod $d", Math.floorMod(v, d), v.mod(d))
    }

    @Test
    fun `frame rate estimated from decode order timestamps`() {
        val estimator = HighSpeedFrameLogic.FrameRateEstimator()
        // 60 к/с, пары кадров переставлены как при B-кадрах
        (0 until 120).forEach { i -> estimator.onInput(((i xor 1) * 16_667).toLong()) }
        assertEquals(60f, estimator.fps, 1f)
        // Перемотка внутри пачки не портит оценку
        (0 until 60).forEach { i -> estimator.onInput(if (i == 30) 900_000_000L else (i * 16_667).toLong()) }
        assertEquals(60f, estimator.fps, 1f)
    }

    @Test
    fun `cap starts at 60 and steps down on drops`() {
        val detector = HighSpeedFrameLogic.DropDetector()
        // На 1x без ограничения
        assertEquals(0f, detector.capFps(1f, 0, 0))
        // На ускорении сразу 60; сбросы на старте (первые 5 с) не считаются
        assertEquals(60f, detector.capFps(2f, 0, 0))
        assertEquals(60f, detector.capFps(2f, 4000, 15))
        // Редкие сбросы (2 за окно) - остаемся на 60
        assertEquals(60f, detector.capFps(2f, 5000, 15))
        assertEquals(60f, detector.capFps(2f, 5500, 17))
        assertEquals(60f, detector.capFps(2f, 6000, 19))
        // 10 сбросов за окно - 45
        assertEquals(45f, detector.capFps(2f, 6500, 29))
        // 2 с после смены ступени сбросы (хвост старой очереди) не считаются
        assertEquals(45f, detector.capFps(2f, 7500, 60))
        // Дальше снова сбросы - 30, 24 и ниже не идем
        assertEquals(45f, detector.capFps(2f, 8600, 60))
        assertEquals(30f, detector.capFps(2f, 9000, 70))
        assertEquals(30f, detector.capFps(2f, 11_500, 80))
        assertEquals(24f, detector.capFps(2f, 12_000, 90))
        assertEquals(24f, detector.capFps(2f, 14_500, 90))
        assertEquals(24f, detector.capFps(2f, 15_000, 100))
        // Перемотка ступень не сбрасывает
        detector.onPositionReset(20_000)
        assertEquals(24f, detector.capFps(2f, 20_500, 200))
        // Смена скорости - снова 60
        assertEquals(60f, detector.capFps(1.5f, 21_000, 200))
        assertEquals(0f, detector.capFps(1f, 22_000, 300))
    }

    @Test
    fun `probe goes back up to 60 and backs off after failure`() {
        val detector = HighSpeedFrameLogic.DropDetector()
        var t = 0L
        var drops = 0
        fun step(newDrops: Int = 0): Float { t += 500; drops += newDrops; return detector.capFps(2f, t, drops) }
        detector.capFps(2f, t, drops)
        repeat(10) { assertEquals(60f, step()) } // пауза после старта
        assertEquals(45f, step(10))
        repeat(4) { assertEquals(45f, step()) } // пауза после смены ступени
        assertEquals(30f, step(10))
        // Через 30 с проба на 45; сбросы - назад на 30
        repeat(59) { assertEquals(30f, step()) }
        assertEquals(45f, step())
        assertEquals(30f, step(10))
        // Следующая проба только через 60 с; продержались 10 с - остаемся на 45
        repeat(119) { assertEquals(30f, step()) }
        assertEquals(45f, step())
        repeat(20) { assertEquals(45f, step()) }
        // Через 30 с проба на 60 и удачная; выше 60 не пробуем
        repeat(59) { assertEquals(45f, step()) }
        assertEquals(60f, step())
        repeat(300) { assertEquals(60f, step()) }
    }

    @Test
    fun `hevc non reference slice on top temporal layer`() {
        // AUD (35), затем TRAIL_N (0), TemporalId 0
        val trailN = avc(0, 0, 0, 1, 0x46, 0x01, 0x50, 0, 0, 1, 0x00, 0x01, 0xAF)
        val header = HighSpeedFrameLogic.hevcSliceHeader(trailN, trailN.limit())
        assertEquals(0 shl 8, header)
        assertTrue(HighSpeedFrameLogic.isNonReferenceHevc(header, 0))
        // Тот же кадр, но в потоке есть слой выше: на него могут ссылаться
        assertFalse(HighSpeedFrameLogic.isNonReferenceHevc(header, 1))
        // TRAIL_R (1) и IDR_W_RADL (19) - опорные
        val trailR = avc(0, 0, 1, 0x02, 0x01, 0xAF)
        val idr = avc(0, 0, 1, 0x26, 0x01, 0xAF)
        assertFalse(HighSpeedFrameLogic.isNonReferenceHevc(HighSpeedFrameLogic.hevcSliceHeader(trailR, trailR.limit()), 0))
        assertFalse(HighSpeedFrameLogic.isNonReferenceHevc(HighSpeedFrameLogic.hevcSliceHeader(idr, idr.limit()), 0))
        // TemporalId 1 (nuh_temporal_id_plus1 = 2)
        val tsaN = avc(0, 0, 1, 0x04, 0x02, 0xAF)
        val tsaHeader = HighSpeedFrameLogic.hevcSliceHeader(tsaN, tsaN.limit())
        assertEquals((2 shl 8) or 1, tsaHeader)
        assertTrue(HighSpeedFrameLogic.isNonReferenceHevc(tsaHeader, 1))
    }
}
