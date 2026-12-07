package top.rootu.dddplayer.logic

/**
 * Правый блок кнопок под полосой перемотки. На узком телефоне в альбоме он не помещался справа от центральных
 * кнопок и наезжал на них; теперь крайние слева кнопки блока прячутся (все они есть в меню ⚙).
 */
object ControlsRowLogic {
    /** Сколько кнопок с конца ряда (ширины [widths] слева направо) помещается в [available]. */
    fun keptFromEnd(widths: List<Int>, available: Int): Int {
        var used = 0
        var kept = 0
        for (w in widths.asReversed()) {
            if (used + w > available) break
            used += w
            kept++
        }
        return kept
    }

    /** Порядок кнопок: сохраненный ([saved], неизвестные ключи отбрасываются), затем новые кнопки в порядке [all]. */
    fun ordered(saved: List<String>, all: List<String>): List<String> {
        val known = saved.filter { it in all }.distinct()
        return known + all.filter { it !in known }
    }

    /** [list] с элементом с места [from] на место [to]. */
    fun <T> moved(list: List<T>, from: Int, to: Int): List<T> {
        if (from == to || from !in list.indices || to !in list.indices) return list
        return list.toMutableList().apply { add(to, removeAt(from)) }
    }
}
