package top.rootu.dddplayer.logic

import java.util.Locale

/** Задержка звука и субтитров в мс: шаг, шкала ползунка, подпись и сдвиг позиции. Положительная - позже картинки (как в VLC). */
object DelayLogic {
    const val STEP_MS = 50

    /**
     * The earliest audio. With a negative delay audio reads the buffer ahead of the position, and loading (Auto and local files) resumes
     * only below 15 s of buffer: at about -15 s audio runs out first and the player buffers forever.
     * High bitrates with a small buffer get there sooner, hence the margin.
     */
    const val MIN_AUDIO_MS = -5_000

    /** Шаг без ограничения значения; только не выходим за Int. */
    fun step(currentMs: Int, direction: Int): Int = shift(currentMs, direction * STEP_MS)

    fun shift(currentMs: Int, deltaMs: Int): Int = clampToInt(currentMs.toLong() + deltaMs)

    /** Введенные руками мс: "1500", "+1500", "-250", "−250"; мусор - null. */
    fun parseMs(text: String): Int? =
        text.trim().replace('−', '-').removePrefix("+").toBigIntegerOrNull()
            ?.coerceIn(Int.MIN_VALUE.toBigInteger(), Int.MAX_VALUE.toBigInteger())?.toInt()

    private fun clampToInt(v: Long): Int = v.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    /** Шкала ползунка всегда −10…+10 с, 0 посередине; дальше значение уходит, а ползунок стоит у края. */
    const val SCALE_MS = 10_000
    const val SCALE_STEPS = 2 * SCALE_MS / STEP_MS

    fun progressFor(valueMs: Int): Int = ((valueMs.toLong().coerceIn(-SCALE_MS.toLong(), SCALE_MS.toLong()) + SCALE_MS) / STEP_MS).toInt()

    fun valueFor(progress: Int): Int = progress.coerceIn(0, SCALE_STEPS) * STEP_MS - SCALE_MS

    /** Палец держат на краю шкалы: сколько добавить за тик (100 мс). Разгон от 50 мс до 1 с за тик за ~2 с удержания. */
    fun holdStepMs(tick: Int): Int = STEP_MS * (1 + tick / 2).coerceAtMost(20)

    /**
     * "0 мс", "+150 мс", "+12.35 с", "+2 мин 05.50 с", "−1 ч 02 мин 05.50 с": знак один раз впереди, минус Unicode.
     * Шаблоны из ресурсов: ms и s с одним %s, min с двумя, h с тремя аргументами.
     */
    fun format(ms: Int, msT: String, sT: String, minT: String, hT: String): String {
        val sign = if (ms > 0) "+" else if (ms < 0) "−" else ""
        val abs = Math.abs(ms.toLong())
        if (abs < 1000) return String.format(msT, sign + abs)
        val cs = (abs + 5) / 10 // сотые доли секунды с округлением
        val sec = String.format(Locale.ROOT, "%05.2f", (cs % 6000) / 100.0)
        val totalMin = cs / 6000
        return when {
            totalMin == 0L -> String.format(sT, sign + String.format(Locale.ROOT, "%.2f", cs / 100.0))
            totalMin < 60 -> String.format(minT, sign + totalMin, sec)
            else -> String.format(hT, sign + totalMin / 60, String.format(Locale.ROOT, "%02d", totalMin % 60), sec)
        }
    }

    /** Позиция для часов/рендерера: NOT_SET (Long.MIN_VALUE+1 у AudioSink) и отрицательный итог не пропускаем. */
    fun shiftPosition(positionUs: Long, delayUs: Long, notSet: Long): Long =
        if (positionUs == notSet) positionUs else (positionUs + delayUs).coerceAtLeast(0L)
}
