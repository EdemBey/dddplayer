package top.rootu.dddplayer.player

import android.util.Log
import androidx.media3.decoder.av1.Dav1dLibrary
import top.rootu.dddplayer.data.SettingsRepository

/**
 * Временные переключатели dav1d для слабых процессоров (ветка av1-weak-cpu, тестовая сборка).
 * Первый вариант каждого пункта - как в обычной сборке.
 */
object Av1Tuning {
    class Option(val key: String, val title: String, val labels: List<String>, val values: List<Int>)

    val GRAIN = Option("grain", "AV1: зерно плёнки", listOf("Вкл", "Выкл"), listOf(-1, 0))
    // DAV1D_INLOOPFILTER_*: ALL=7, DEBLOCK|CDEF=3, DEBLOCK=1, NONE=0
    val FILTERS = Option(
        "filters", "AV1: фильтры", listOf("Все", "Без restoration", "Только deblock", "Выкл"), listOf(-1, 3, 1, 0)
    )
    // 0 - число потоков по умолчанию (по ядрам)
    val THREADS = Option("threads", "AV1: потоки", listOf("Авто", "2", "3", "4", "6", "8"), listOf(0, 2, 3, 4, 6, 8))
    val DELAY = Option("delay", "AV1: кадров в работе", listOf("4", "1", "2", "3", "6", "8"), listOf(4, 1, 2, 3, 6, 8))
    // DAV1D_DECODEFRAMETYPE_*: ALL=0, REFERENCE=1 (неопорные кадры не декодируются)
    val FRAMES = Option("frames", "AV1: кадры", listOf("Все", "Только опорные"), listOf(-1, 1))

    val ALL = listOf(GRAIN, FILTERS, THREADS, DELAY, FRAMES)

    fun index(repo: SettingsRepository, o: Option): Int = repo.getAv1Tuning(o.key).coerceIn(0, o.values.lastIndex)
    fun value(repo: SettingsRepository, o: Option): Int = o.values[index(repo, o)]
    fun label(repo: SettingsRepository, o: Option): String = o.labels[index(repo, o)]

    /** Передает настройки в libdav1dJNI до создания декодера. */
    fun apply(repo: SettingsRepository) {
        Log.i("Av1Tuning", ALL.joinToString { "${it.key}=${label(repo, it)}" })
        // isAvailable() загружает libdav1dJNI
        if (!runCatching { Dav1dLibrary.isAvailable() }.getOrDefault(false)) return
        runCatching { nativeSet(value(repo, GRAIN), value(repo, FILTERS), value(repo, FRAMES)) }
            .onFailure { Log.e("Av1Tuning", "nativeSet", it) }
    }

    @JvmStatic
    private external fun nativeSet(applyGrain: Int, inloopFilters: Int, frameType: Int)
}
