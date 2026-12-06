package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class DelayLogicTest {
    private val ms = "%s ms"
    private val sec = "%s s"
    private val min = "%1\$s min %2\$s s"
    private val hr = "%1\$s h %2\$s min %3\$s s"
    private val notSet = Long.MIN_VALUE

    private fun f(v: Int) = DelayLogic.format(v, ms, sec, min, hr)

    @Test
    fun `step moves by 50 ms without a limit and does not overflow`() {
        assertEquals(50, DelayLogic.step(0, 1))
        assertEquals(-50, DelayLogic.step(0, -1))
        assertEquals(10_050, DelayLogic.step(10_000, 1))
        assertEquals(-60_050, DelayLogic.step(-60_000, -1))
        assertEquals(Int.MAX_VALUE, DelayLogic.step(Int.MAX_VALUE - 10, 1))
        assertEquals(Int.MIN_VALUE, DelayLogic.step(Int.MIN_VALUE, -1))
    }

    @Test
    fun `slider scale is fixed at minus to plus 10 s with 0 in the middle`() {
        assertEquals(200, DelayLogic.progressFor(0))
        assertEquals(0, DelayLogic.progressFor(-10_000))
        assertEquals(400, DelayLogic.progressFor(10_000))
        // дальше края ползунок стоит на краю
        assertEquals(400, DelayLogic.progressFor(25_000))
        assertEquals(0, DelayLogic.progressFor(-3_600_000))
        assertEquals(0, DelayLogic.valueFor(200))
        assertEquals(-10_000, DelayLogic.valueFor(0))
        assertEquals(10_000, DelayLogic.valueFor(400))
    }

    @Test
    fun `typed milliseconds are parsed with any sign and clamped to Int`() {
        assertEquals(1500, DelayLogic.parseMs(" 1500 "))
        assertEquals(1500, DelayLogic.parseMs("+1500"))
        assertEquals(-250, DelayLogic.parseMs("-250"))
        assertEquals(-250, DelayLogic.parseMs("−250"))
        assertEquals(Int.MAX_VALUE, DelayLogic.parseMs("99999999999999"))
        assertEquals(null, DelayLogic.parseMs(""))
        assertEquals(null, DelayLogic.parseMs("1.5"))
        assertEquals(Int.MAX_VALUE, DelayLogic.shift(Int.MAX_VALUE - 10, 1000))
    }

    @Test
    fun `holding at the edge speeds up to 1 s per tick`() {
        assertEquals(50, DelayLogic.holdStepMs(0))
        assertEquals(100, DelayLogic.holdStepMs(2))
        assertEquals(1000, DelayLogic.holdStepMs(100))
    }

    @Test
    fun `format picks ms, s, min or h`() {
        assertEquals("0 ms", f(0))
        assertEquals("+150 ms", f(150))
        assertEquals("−950 ms", f(-950))
        assertEquals("−1.20 s", f(-1200))
        assertEquals("+12.35 s", f(12_350))
        assertEquals("+59.99 s", f(59_990))
        assertEquals("+2 min 05.50 s", f(125_500))
        assertEquals("+1 min 00.00 s", f(59_999))
        assertEquals("−1 h 02 min 05.50 s", f(-3_725_500))
        assertEquals("+1 h 00 min 00.00 s", f(3_600_000))
    }

    @Test
    fun `shiftPosition keeps NOT_SET and never goes below zero`() {
        assertEquals(1_150_000L, DelayLogic.shiftPosition(1_000_000, 150_000, notSet))
        assertEquals(0L, DelayLogic.shiftPosition(100_000, -500_000, notSet))
        assertEquals(notSet, DelayLogic.shiftPosition(notSet, 150_000, notSet))
    }
}
