package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Av1LoadGovernorTest {

    private fun Av1LoadGovernor.frames(fromMs: Long, toMs: Long, earlyUs: Long, stepMs: Long = 40) {
        var t = fromMs
        while (t < toMs) { onFrame(earlyUs, t); t += stepMs }
    }

    @Test
    fun `on time frames stay full`() {
        val g = Av1LoadGovernor()
        g.onReset(0)
        g.frames(0, 10_000, earlyUs = 5_000)
        assertFalse(g.light)
    }

    @Test
    fun `late frames during start grace are ignored`() {
        val g = Av1LoadGovernor()
        g.onReset(0)
        g.frames(0, 1_400, earlyUs = -200_000)
        assertFalse(g.light)
    }

    @Test
    fun `three late frames in a second turn light on, it holds and then ends`() {
        val g = Av1LoadGovernor()
        g.onReset(0)
        g.onFrame(-50_000, 2_000)
        g.onFrame(-50_000, 2_040)
        assertFalse(g.light)
        assertTrue(g.onFrame(-50_000, 2_080))
        assertTrue(g.light)
        g.frames(2_100, 7_000, earlyUs = 5_000)
        assertTrue(g.light)
        g.frames(7_100, 7_200, earlyUs = 5_000)
        assertFalse(g.light)
    }

    @Test
    fun `scattered late frames do not turn light on`() {
        val g = Av1LoadGovernor()
        g.onReset(0)
        for (t in 2_000L until 20_000L step 600) g.onFrame(-50_000, t)
        assertFalse(g.light)
    }

    @Test
    fun `quick re-entry doubles the hold`() {
        val g = Av1LoadGovernor()
        g.onReset(0)
        repeat(3) { g.onFrame(-50_000, 2_000L + it) }
        g.frames(2_010, 7_100, earlyUs = 5_000)
        assertFalse(g.light) // вышли около 7 с после 5 с выдержки
        repeat(3) { g.onFrame(-50_000, 8_000L + it) }
        assertTrue(g.light)
        g.frames(8_010, 17_900, earlyUs = 5_000)
        assertTrue(g.light) // теперь 10 с
        g.frames(18_010, 18_100, earlyUs = 5_000)
        assertFalse(g.light)
        assertEquals(60_000L, Av1LoadGovernor.MAX_HOLD_MS)
    }

    @Test
    fun `still late in light turns deep on after settling, it ends with light`() {
        val g = Av1LoadGovernor()
        g.onReset(0)
        repeat(3) { g.onFrame(-50_000, 2_000L + it) }
        assertTrue(g.light)
        g.frames(2_010, 3_900, earlyUs = -50_000) // конвейер еще не отработал облегчение
        assertFalse(g.deep)
        g.frames(4_000, 4_200, earlyUs = -50_000)
        assertTrue(g.deep)
        g.frames(4_200, 9_100, earlyUs = 5_000)
        assertTrue(g.deep)
        g.frames(9_200, 9_300, earlyUs = 5_000)
        assertFalse(g.light)
        assertFalse(g.deep)
    }

    @Test
    fun `still late in deep turns bare on after settling again, it ends with light`() {
        val g = Av1LoadGovernor()
        g.onReset(0)
        repeat(3) { g.onFrame(-50_000, 2_000L + it) }
        g.frames(4_000, 4_200, earlyUs = -50_000)
        assertTrue(g.deep)
        assertFalse(g.bare)
        g.frames(4_200, 6_000, earlyUs = -50_000) // вторая ступень еще не отработала
        assertFalse(g.bare)
        g.frames(6_100, 6_300, earlyUs = -50_000)
        assertTrue(g.bare)
        assertEquals(3, g.stage)
        g.frames(6_300, 20_000, earlyUs = -50_000) // выше третьей ступени ничего нет
        assertEquals(Av1LoadGovernor.MAX_STAGE, g.stage)
        g.frames(20_000, 30_000, earlyUs = 5_000)
        assertEquals(0, g.stage)
    }

    @Test
    fun `light that keeps up stays shallow`() {
        val g = Av1LoadGovernor()
        g.onReset(0)
        repeat(3) { g.onFrame(-50_000, 2_000L + it) }
        for (t in 4_000L until 7_000L step 600) g.onFrame(-50_000, t)
        assertTrue(g.light)
        assertFalse(g.deep)
    }
}
