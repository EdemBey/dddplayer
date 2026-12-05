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
    fun `output capped only above 1x`() {
        // 60 к/с на 2x: кадры через 16.7 мс, порог 40 мс - показываем каждый третий
        assertTrue(HighSpeedFrameLogic.shouldSkipOutput(2f, 45f, 0, 16_667))
        assertFalse(HighSpeedFrameLogic.shouldSkipOutput(2f, 45f, 0, 50_000))
        assertFalse(HighSpeedFrameLogic.shouldSkipOutput(1f, 45f, 0, 16_667))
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
        // На 1x ничего не выкидываем
        assertFalse(budget.shouldSkip(1f, 60f, 45f, false) { true })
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
    fun `cap steps down on drops and resets on speed change`() {
        val detector = HighSpeedFrameLogic.DropDetector()
        // Сбросы на старте (первые 3 с) не считаются
        assertEquals(0f, detector.capFps(2f, 0, 0))
        assertEquals(0f, detector.capFps(2f, 1000, 15))
        // Редкие сбросы (2 за окно) - без ограничения
        assertEquals(0f, detector.capFps(2f, 3000, 15))
        assertEquals(0f, detector.capFps(2f, 4500, 17))
        assertEquals(0f, detector.capFps(2f, 6000, 19))
        // 10 сбросов за окно - 60, дальше 45, 30, 24 и ниже не идем
        assertEquals(60f, detector.capFps(2f, 6500, 29))
        assertEquals(60f, detector.capFps(2f, 7000, 31))
        assertEquals(45f, detector.capFps(2f, 7500, 39))
        assertEquals(30f, detector.capFps(2f, 8000, 49))
        assertEquals(24f, detector.capFps(2f, 8500, 59))
        assertEquals(24f, detector.capFps(2f, 9000, 100))
        // Без сбросов держим ступень, перемотка ее не сбрасывает
        detector.onPositionReset(60_000)
        assertEquals(24f, detector.capFps(2f, 60_500, 200))
        // Смена скорости - заново ждем сбросов
        assertEquals(0f, detector.capFps(1.5f, 61_000, 200))
        assertEquals(0f, detector.capFps(1f, 62_000, 300))
    }

    @Test
    fun `probe goes back up and backs off after failure`() {
        val detector = HighSpeedFrameLogic.DropDetector()
        var t = 0L
        var drops = 0
        fun step(newDrops: Int = 0): Float { t += 500; drops += newDrops; return detector.capFps(2f, t, drops) }
        detector.capFps(2f, t, drops)
        repeat(6) { step() } // пауза после старта
        assertEquals(60f, step(10))
        assertEquals(45f, step(10))
        // Через 30 с проба на 60; сбросы - назад на 45
        repeat(59) { assertEquals(45f, step()) }
        assertEquals(60f, step())
        assertEquals(45f, step(10))
        // Следующая проба только через 60 с; продержались 10 с - остаемся на 60
        repeat(119) { assertEquals(45f, step()) }
        assertEquals(60f, step())
        repeat(20) { assertEquals(60f, step()) }
        // Задержка снова 30 с (от конца удачной пробы): проба без ограничения и удачная
        repeat(59) { assertEquals(60f, step()) }
        assertEquals(0f, step())
        repeat(100) { assertEquals(0f, step()) }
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
