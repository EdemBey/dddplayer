package top.rootu.dddplayer.ui.controller

import android.os.SystemClock
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PlayerTouchHandlerTest {
    private val calls = mutableListOf<String>()
    private val handler = PlayerTouchHandler(
        context = RuntimeEnvironment.getApplication(),
        viewWidth = { 1000 },
        viewHeight = { 600 },
        homeGestureEdges = { 40 to 50 },
        onSingleTap = { calls += "tap" },
        onDoubleTapSeek = { calls += "seek" },
        onVolumeChange = { calls += "volume" },
        onBrightnessChange = { calls += "brightness" },
        onHorizontalScroll = { calls += "scroll" },
        onGestureEnd = { calls += "gestureEnd" },
        onHoldStart = { calls += "start" },
        onHoldEnd = { calls += "end" }
    )

    private fun down(): MotionEvent {
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 500f, 300f, 0).also { handler.onDown(it) }
    }

    @Test
    fun `long press starts the hold and the release only ends it`() {
        handler.onLongPress(down())
        handler.onActionUp()
        assertEquals(listOf("start", "end"), calls)
    }

    @Test
    fun `cancel ends the hold`() {
        handler.onLongPress(down())
        handler.onActionCancel()
        assertEquals(listOf("start", "end"), calls)
    }

    @Test
    fun `second finger ends the hold and no new one starts`() {
        val down = down()
        handler.onLongPress(down)
        handler.onMultiTouch()
        handler.onLongPress(down)
        assertEquals(listOf("start", "end"), calls)
    }

    private fun swipeUp(fromY: Float): List<String> {
        calls.clear()
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 800f, fromY, 0).also { handler.onDown(it) }
        val move = MotionEvent.obtain(now, now, MotionEvent.ACTION_MOVE, 800f, fromY - 100f, 0)
        handler.onScroll(down, move, 0f, 100f)
        return calls.toList()
    }

    @Test
    fun `a swipe from the top or bottom edge belongs to the system`() {
        assertEquals(emptyList<String>(), swipeUp(580f))
        assertEquals(emptyList<String>(), swipeUp(20f))
        assertEquals(listOf("volume"), swipeUp(540f))
    }
}
