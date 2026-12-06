package top.rootu.dddplayer.logic

import android.content.pm.ActivityInfo

/**
 * Кнопка поворота экрана (только сенсорные устройства). Работает на уровне сессии: Activity закрылась - режим сброшен.
 * Режим "авто" - [ActivityInfo.SCREEN_ORIENTATION_FULL_USER], как в манифесте (уважает системную блокировку поворота).
 * Нажатие из авто фиксирует ПРОТИВОПОЛОЖНУЮ текущей ориентацию (портрет -> альбом и наоборот), нажатие из фиксации возвращает авто.
 */
object OrientationLogic {
    const val AUTO = ActivityInfo.SCREEN_ORIENTATION_FULL_USER

    fun isLocked(requested: Int): Boolean = requested != AUTO

    fun next(requested: Int, isPortrait: Boolean): Int = when {
        isLocked(requested) -> AUTO
        isPortrait -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    }
}
