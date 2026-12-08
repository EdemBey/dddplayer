package top.rootu.dddplayer.logic

/**
 * Решает, когда облегчать программный AV1 (dav1d) на слабом процессоре: пропуск неопорных кадров и зерна.
 * Входит в облегчение после нескольких опоздавших кадров за секунду, держит его [hold] и выходит, если опозданий
 * не было. Повторный вход вскоре после выхода удваивает выдержку (до [MAX_HOLD_MS]), чтобы не качаться
 * между полной и облегченной картинкой каждые несколько секунд.
 * Если и в облегчении кадры опаздывают так же часто, включается вторая ступень [deep]: dav1d оставляет из
 * фильтров только deblock (CDEF и restoration - до трети времени декодирования). Она держится, пока держится
 * облегчение: ошибка без фильтров копится до ключевого кадра, качать ее туда-сюда хуже.
 * Третья ступень [bare] по тому же правилу выключает и deblock: на тяжелых сценах не хватает и второй.
 */
class Av1LoadGovernor {
    /** 0 - полная картинка, 1 - облегчение, 2 - [deep], 3 - [bare]. */
    var stage = 0
        private set
    val light get() = stage >= 1
    val deep get() = stage >= 2
    val bare get() = stage >= 3
    private var stageSinceMs = 0L
    private var graceUntilMs = Long.MIN_VALUE
    private var windowStartMs = 0L
    private var lateInWindow = 0
    private var lightUntilMs = 0L
    private var lastExitMs = Long.MIN_VALUE / 2
    private var holdMs = MIN_HOLD_MS

    /** Старт, перемотка: первые кадры после них опаздывают у всех, их не считаем. Облегчение сохраняется. */
    fun onReset(nowMs: Long) {
        graceUntilMs = nowMs + GRACE_MS
        lateInWindow = 0
        windowStartMs = nowMs
        if (light) lightUntilMs = maxOf(lightUntilMs, nowMs + holdMs)
    }

    /** Кадр к показу: [earlyUs] < 0 - опаздывает. Возвращает true, если режим сменился. */
    fun onFrame(earlyUs: Long, nowMs: Long): Boolean {
        if (nowMs < graceUntilMs) return false
        val late = earlyUs < -LATE_US
        if (nowMs - windowStartMs >= WINDOW_MS) {
            windowStartMs = nowMs
            lateInWindow = 0
        }
        if (light) {
            if (late) {
                lightUntilMs = nowMs + holdMs
                // Ступень действует через конвейер декодера, поэтому сначала даем ей [SETTLE_MS]
                if (stage < MAX_STAGE && nowMs - stageSinceMs >= SETTLE_MS && ++lateInWindow >= LATE_FRAMES) {
                    stage++
                    stageSinceMs = nowMs
                    lateInWindow = 0
                    return true
                }
            }
            if (nowMs < lightUntilMs) return false
            stage = 0
            lastExitMs = nowMs
            return true
        }
        if (!late || ++lateInWindow < LATE_FRAMES) return false
        holdMs = if (nowMs - lastExitMs < REENTER_MS) minOf(holdMs * 2, MAX_HOLD_MS) else MIN_HOLD_MS
        stage = 1
        stageSinceMs = nowMs
        lightUntilMs = nowMs + holdMs
        lateInWindow = 0
        return true
    }

    companion object {
        const val MAX_STAGE = 3
        const val LATE_US = 40_000L
        const val LATE_FRAMES = 3
        const val WINDOW_MS = 1_000L
        const val GRACE_MS = 1_500L
        const val SETTLE_MS = 2_000L
        const val MIN_HOLD_MS = 5_000L
        const val MAX_HOLD_MS = 60_000L
        const val REENTER_MS = 10_000L
    }
}
