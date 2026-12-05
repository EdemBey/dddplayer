package top.rootu.dddplayer.logic

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.rootu.dddplayer.logic.RemoteKeyLogic.Slot

class RemoteKeyLogicTest {

    private fun defaults(slot: Slot) = slot.defaultId

    @Test
    fun `defaults keep the old key behaviour`() {
        assertEquals(Slot.NEXT_SEGMENT, RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_PAGE_UP, ::defaults))
        assertEquals(Slot.NEXT_SEGMENT, RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_CHANNEL_UP, ::defaults))
        assertEquals(Slot.PREV_SEGMENT, RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_PAGE_DOWN, ::defaults))
        assertEquals(Slot.PREV_SEGMENT, RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_CHANNEL_DOWN, ::defaults))
        assertEquals(Slot.NEXT_MEDIA, RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_MEDIA_NEXT, ::defaults))
        assertEquals(Slot.PREV_MEDIA, RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_MEDIA_PREVIOUS, ::defaults))
        assertNull(RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, ::defaults))
    }

    @Test
    fun `none and unknown ids match nothing`() {
        assertNull(RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_PAGE_UP) { RemoteKeyLogic.NONE })
        assertNull(RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_PAGE_UP) { "bogus" })
    }

    @Test
    fun `a key assigned twice goes to the first slot`() {
        val ids = mapOf(Slot.NEXT_SEGMENT to "red", Slot.NEXT_MEDIA to "red",
            Slot.PREV_SEGMENT to "none", Slot.PREV_MEDIA to "none")
        assertEquals(Slot.NEXT_SEGMENT, RemoteKeyLogic.slotFor(KeyEvent.KEYCODE_PROG_RED) { ids.getValue(it) })
    }

    @Test
    fun `ids and keycodes are unique, forbidden keys absent`() {
        val ids = RemoteKeyLogic.options.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val keys = RemoteKeyLogic.options.flatMap { it.keys }
        assertEquals(keys.size, keys.toSet().size)
        listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_VOLUME_UP).forEach { assertTrue(it !in keys) }
    }

    @Test
    fun `migration keeps only the chapter action`() {
        assertEquals("page_up", RemoteKeyLogic.migratedId(1, 1, "page_up"))
        assertEquals("none", RemoteKeyLogic.migratedId(0, 1, "page_up"))
        assertEquals("none", RemoteKeyLogic.migratedId(5, 1, "page_up"))
    }
}
