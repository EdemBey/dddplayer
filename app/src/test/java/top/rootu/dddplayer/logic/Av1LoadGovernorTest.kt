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
}
