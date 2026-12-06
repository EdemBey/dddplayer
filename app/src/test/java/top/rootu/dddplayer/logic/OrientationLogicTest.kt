package top.rootu.dddplayer.logic

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrientationLogicTest {
    @Test
    fun autoFromPortraitLocksLandscape() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            OrientationLogic.next(OrientationLogic.AUTO, isPortrait = true)
        )
    }

    @Test
    fun autoFromLandscapeLocksPortrait() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            OrientationLogic.next(OrientationLogic.AUTO, isPortrait = false)
        )
    }

    @Test
    fun lockedReturnsToAuto() {
        assertEquals(OrientationLogic.AUTO, OrientationLogic.next(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, false))
        assertEquals(OrientationLogic.AUTO, OrientationLogic.next(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, true))
    }

    @Test
    fun isLocked() {
        assertFalse(OrientationLogic.isLocked(OrientationLogic.AUTO))
        assertTrue(OrientationLogic.isLocked(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT))
    }
}
