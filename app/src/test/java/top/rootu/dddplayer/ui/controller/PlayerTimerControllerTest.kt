package top.rootu.dddplayer.ui.controller

import android.content.Intent
import android.os.BatteryManager
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PlayerTimerControllerTest {

    @Test
    fun `battery stands next to the clock only while the option is on`() {
        val context = RuntimeEnvironment.getApplication()
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_PRESENT, true)
                .putExtra(BatteryManager.EXTRA_LEVEL, 17)
                .putExtra(BatteryManager.EXTRA_SCALE, 20)
        )
        val clock = TextView(context)
        val controller = PlayerTimerController(CoroutineScope(Dispatchers.Unconfined), {}, {}, listOf(clock))
        controller.startClock()

        controller.showBattery = true
        assertEquals("85%", clock.text.toString().substringAfter(" • "))
        assertNotNull(clock.compoundDrawablesRelative[2])

        controller.showBattery = false
        assertEquals(-1, clock.text.indexOf('%'))
        assertNull(clock.compoundDrawablesRelative[2])
        controller.cleanup()
    }
}
