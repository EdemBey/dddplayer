package top.rootu.dddplayer.logic

import android.view.KeyEvent

/**
 * Кнопки пульта для переходов: какие варианты предлагаются в настройках и какая кнопка что делает.
 * В настройках хранится стабильный id варианта, а не позиция в списке.
 */
object RemoteKeyLogic {

    /** Действие плеера и его настройка; порядок задаёт приоритет, если одну кнопку назначили дважды. */
    enum class Slot(val prefKey: String, val defaultId: String) {
        NEXT_SEGMENT("next_segment_key", "page_up"),
        PREV_SEGMENT("prev_segment_key", "page_down"),
        NEXT_MEDIA("next_media_key", "media_next"),
        PREV_MEDIA("prev_media_key", "media_previous")
    }

    const val NONE = "none"

    /** Вариант выбора: пара кнопок (Page Up + CH+) считается одним вариантом. */
    class Option(val id: String, val keys: Set<Int>)

    // Внимание: Menu и Info тоже назначаются, назначение перекрывает их прежнее действие в плеере
    val options: List<Option> = listOf(
        Option(NONE, emptySet()),
        Option("page_up", setOf(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP)),
        Option("page_down", setOf(KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN)),
        Option("media_next", setOf(KeyEvent.KEYCODE_MEDIA_NEXT)),
        Option("media_previous", setOf(KeyEvent.KEYCODE_MEDIA_PREVIOUS)),
        Option("fast_forward", setOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)),
        Option("rewind", setOf(KeyEvent.KEYCODE_MEDIA_REWIND)),
        Option("skip_forward", setOf(KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD)),
        Option("skip_backward", setOf(KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD)),
        Option("step_forward", setOf(KeyEvent.KEYCODE_MEDIA_STEP_FORWARD)),
        Option("step_backward", setOf(KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD)),
        Option("red", setOf(KeyEvent.KEYCODE_PROG_RED)),
        Option("green", setOf(KeyEvent.KEYCODE_PROG_GREEN)),
        Option("yellow", setOf(KeyEvent.KEYCODE_PROG_YELLOW)),
        Option("blue", setOf(KeyEvent.KEYCODE_PROG_BLUE)),
        Option("info", setOf(KeyEvent.KEYCODE_INFO)),
        Option("guide", setOf(KeyEvent.KEYCODE_GUIDE)),
        Option("bookmark", setOf(KeyEvent.KEYCODE_BOOKMARK)),
        Option("captions", setOf(KeyEvent.KEYCODE_CAPTIONS)),
        Option("last_channel", setOf(KeyEvent.KEYCODE_LAST_CHANNEL)),
        Option("tv", setOf(KeyEvent.KEYCODE_TV)),
        Option("menu", setOf(KeyEvent.KEYCODE_MENU))
    )

    /** Неизвестный id (например из будущей версии) читается как «Нет». */
    fun option(id: String): Option = options.firstOrNull { it.id == id } ?: options[0]

    /** Какое действие вызывает кнопка при текущих назначениях; null - ни одно, кнопка идёт дальше как обычно. */
    fun slotFor(keyCode: Int, idOf: (Slot) -> String): Slot? =
        Slot.entries.firstOrNull { keyCode in option(idOf(it)).keys }

    /** Старое действие Page Up/Down (page_*_action): остался только переход по главам, остальное снято. */
    fun migratedId(oldAction: Int, chapterAction: Int, keyId: String): String =
        if (oldAction == chapterAction) keyId else NONE
}
