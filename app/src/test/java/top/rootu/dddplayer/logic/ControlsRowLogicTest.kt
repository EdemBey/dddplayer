package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class ControlsRowLogicTest {

    @Test
    fun `everything stays when the row fits`() {
        assertEquals(3, ControlsRowLogic.keptFromEnd(listOf(60, 48, 48), available = 200))
        assertEquals(3, ControlsRowLogic.keptFromEnd(listOf(60, 48, 48), available = 156))
    }

    @Test
    fun `leftmost buttons go first`() {
        // Скорость 60 + шесть кнопок по 48, места 300: скорость и одна кнопка не влезают
        assertEquals(6, ControlsRowLogic.keptFromEnd(listOf(60, 48, 48, 48, 48, 48, 48), available = 300))
        assertEquals(5, ControlsRowLogic.keptFromEnd(listOf(60, 48, 48, 48, 48, 48, 48), available = 287))
    }

    @Test
    fun `a wide button on the right does not let narrower ones before it back in`() {
        assertEquals(1, ControlsRowLogic.keptFromEnd(listOf(10, 100, 48), available = 100))
        assertEquals(0, ControlsRowLogic.keptFromEnd(listOf(48), available = 0))
    }

    @Test
    fun `saved order first, unknown dropped, new buttons appended`() {
        val all = listOf("speed", "resize", "pip", "rotate")
        assertEquals(all, ControlsRowLogic.ordered(emptyList(), all))
        assertEquals(listOf("rotate", "speed", "resize", "pip"), ControlsRowLogic.ordered(listOf("rotate", "gone", "speed", "speed"), all))
    }

    @Test
    fun `moved shifts the others`() {
        assertEquals(listOf("b", "c", "a"), ControlsRowLogic.moved(listOf("a", "b", "c"), 0, 2))
        assertEquals(listOf("c", "a", "b"), ControlsRowLogic.moved(listOf("a", "b", "c"), 2, 0))
        assertEquals(listOf("a", "b"), ControlsRowLogic.moved(listOf("a", "b"), 0, 5))
    }
}
