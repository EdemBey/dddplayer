package top.rootu.dddplayer.logic

import java.util.Locale

/** Задержка звука и субтитров в мс: шаг, диапазон, подпись и сдвиг позиции. Положительная - позже картинки (как в VLC). */
object DelayLogic {
    const val STEP_MS = 50
    const val MAX_MS = 10_000

    fun step(currentMs: Int, direction: Int): Int =
        (currentMs + direction * STEP_MS).coerceIn(-MAX_MS, MAX_MS)

    /** "+150 мс", "0 мс", "−1.20 с": до секунды в мс, дальше в секундах; шаблоны с одним %s берутся из ресурсов. */
    fun format(ms: Int, msTemplate: String, secTemplate: String): String {
        val sign = if (ms > 0) "+" else if (ms < 0) "−" else ""
        val abs = Math.abs(ms)
        return if (abs < 1000) String.format(msTemplate, sign + abs)
        else String.format(secTemplate, sign + String.format(Locale.ROOT, "%.2f", abs / 1000.0))
    }

    /** Позиция для часов/рендерера: NOT_SET (Long.MIN_VALUE+1 у AudioSink) и отрицательный итог не пропускаем. */
    fun shiftPosition(positionUs: Long, delayUs: Long, notSet: Long): Long =
        if (positionUs == notSet) positionUs else (positionUs + delayUs).coerceAtLeast(0L)
}
