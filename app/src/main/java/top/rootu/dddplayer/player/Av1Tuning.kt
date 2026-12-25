package top.rootu.dddplayer.player

import android.util.Log
import androidx.media3.decoder.av1.Dav1dLibrary

/**
 * Управление работающим dav1d из Kotlin (libdav1dJNI): облегчение при отставании ([Av1LightRenderer])
 * и сведения для журнала воспроизведения ([PlaybackDebugLog]).
 */
object Av1Tuning {
    /** Облегчение: зерно не накладывается на кадры к показу (в опорные кадры оно не входит). */
    fun setLight(light: Boolean) {
        runCatching { nativeSetLight(light) }.onFailure { Log.e(TAG, "nativeSetLight", it) }
    }

    /** Урезание фильтров сразу в работающем декодере: 0 - все, 1 - только deblock, 2 - без фильтров. */
    fun setFilterCut(cut: Int) {
        runCatching { nativeSetFilterCut(cut) }.onFailure { Log.e(TAG, "nativeSetFilterCut", it) }
    }

    /** Для журнала: [кадров с зерном, потоков dav1d (0 - по ядрам), кадров в работе, фильтры, бит последнего кадра]
     *  или null, если dav1d не загружен. */
    fun info(): IntArray? = runCatching { nativeInfo() }.getOrNull()

    /** Для журнала: [где сейчас выполняется поток tid своего процесса, откуда вызвано] или null. */
    fun sampleThread(tid: Int): Array<String>? = runCatching {
        // isAvailable() загружает libdav1dJNI, если видео было не AV1
        if (Dav1dLibrary.isAvailable()) nativeSampleThread(tid) else null
    }.getOrNull()

    private const val TAG = "Av1Tuning"

    @JvmStatic
    private external fun nativeSetLight(light: Boolean)

    @JvmStatic
    private external fun nativeSetFilterCut(cut: Int)

    @JvmStatic
    private external fun nativeInfo(): IntArray

    @JvmStatic
    private external fun nativeSampleThread(tid: Int): Array<String>?
}
