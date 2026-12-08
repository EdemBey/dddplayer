package top.rootu.dddplayer.player

import android.util.Log
import androidx.media3.decoder.av1.Dav1dLibrary
import top.rootu.dddplayer.data.SettingsRepository

/**
 * Настройки dav1d для слабых процессоров (ветка av1-weak-cpu, тестовая сборка).
 * Первый вариант каждого пункта - по умолчанию.
 */
object Av1Tuning {
    class Option(val key: String, val title: String, val labels: List<String>, val values: List<Int>)

    // Облегчение при отставании: пропуск неопорных кадров и зерна, см. Av1LightRenderer
    val AUTO = Option("auto", "AV1: облегчать, если не успевает", listOf("Вкл", "Выкл"), listOf(1, 0))
    // DAV1D_INLOOPFILTER_*: ALL=7, DEBLOCK|CDEF=3, DEBLOCK=1, NONE=0. Фильтры внутри цикла декодирования:
    // без них ошибка копится до ключевого кадра, поэтому только вручную, как крайняя мера
    val FILTERS = Option(
        "filters", "AV1: фильтры", listOf("Все", "Без restoration", "Только deblock", "Выкл"), listOf(7, 3, 1, 0)
    )

    // Журнал воспроизведения в файл (PlaybackDebugLog): в тестовой сборке по умолчанию включен
    val LOG = Option("log", "Журнал для разработчика (Download/DDD-logs)", listOf("Вкл", "Выкл"), listOf(1, 0))

    val ALL = listOf(AUTO, FILTERS, LOG)

    fun index(repo: SettingsRepository, o: Option): Int = repo.getAv1Tuning(o.key).coerceIn(0, o.values.lastIndex)
    fun value(repo: SettingsRepository, o: Option): Int = o.values[index(repo, o)]
    fun label(repo: SettingsRepository, o: Option): String = o.labels[index(repo, o)]

    /** Передает фильтры в libdav1dJNI до создания декодера. */
    fun apply(repo: SettingsRepository) {
        Log.i(TAG, ALL.joinToString { "${it.key}=${label(repo, it)}" })
        // isAvailable() загружает libdav1dJNI
        if (!runCatching { Dav1dLibrary.isAvailable() }.getOrDefault(false)) return
        runCatching { nativeSet(value(repo, FILTERS)) }.onFailure { Log.e(TAG, "nativeSet", it) }
    }

    /** Облегчение: зерно не накладывается на кадры к показу (в опорные кадры оно не входит). */
    fun setLight(light: Boolean) {
        runCatching { nativeSetLight(light) }.onFailure { Log.e(TAG, "nativeSetLight", it) }
    }

    /** Урезание фильтров сразу в работающем декодере: 0 - как в настройках, 1 - только deblock, 2 - без фильтров. */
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
    private external fun nativeSet(inloopFilters: Int)

    @JvmStatic
    private external fun nativeSetLight(light: Boolean)

    @JvmStatic
    private external fun nativeSetFilterCut(cut: Int)

    @JvmStatic
    private external fun nativeInfo(): IntArray

    @JvmStatic
    private external fun nativeSampleThread(tid: Int): Array<String>?
}
