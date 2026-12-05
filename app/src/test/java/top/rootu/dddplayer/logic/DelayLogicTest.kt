package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class DelayLogicTest {
    private val ms = "%s ms"
    private val sec = "%s s"
    private val notSet = Long.MIN_VALUE

    @Test
    fun `step moves by 50 ms and clamps to 10 s`() {
        assertEquals(50, DelayLogic.step(0, 1))
        assertEquals(-50, DelayLogic.step(0, -1))
        assertEquals(10_000, DelayLogic.step(10_000, 1))
        assertEquals(-10_000, DelayLogic.step(-10_000, -1))
    }

    @Test
    fun `format shows ms below a second and seconds above`() {
        assertEquals("0 ms", DelayLogic.format(0, ms, sec))
        assertEquals("+150 ms", DelayLogic.format(150, ms, sec))
        assertEquals("−950 ms", DelayLogic.format(-950, ms, sec))
        assertEquals("−1.20 s", DelayLogic.format(-1200, ms, sec))
        assertEquals("+10.00 s", DelayLogic.format(10_000, ms, sec))
    }

    @Test
    fun `shiftPosition keeps NOT_SET and never goes below zero`() {
        assertEquals(1_150_000L, DelayLogic.shiftPosition(1_000_000, 150_000, notSet))
        assertEquals(0L, DelayLogic.shiftPosition(100_000, -500_000, notSet))
        assertEquals(notSet, DelayLogic.shiftPosition(notSet, 150_000, notSet))
    }
}
