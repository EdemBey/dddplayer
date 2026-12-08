package top.rootu.dddplayer.logic

/** Разбор /proc и итог журнала воспроизведения (тестовая сборка av1-weak-cpu). */
object PlaybackLogLogic {

    /** Строка "cpu  user nice system idle iowait irq softirq ..." из /proc/stat: (занято, всего) в тиках. */
    fun parseProcStatCpu(line: String): Pair<Long, Long>? {
        val f = line.trim().split(Regex("\\s+"))
        if (f.size < 5 || f[0] != "cpu") return null
        val v = f.drop(1).take(7).map { it.toLongOrNull() ?: return null }
        val idle = v[3] + v.getOrElse(4) { 0 }
        val total = v.sum()
        return (total - idle) to total
    }

    /** Поток из /proc/<pid>/task/<tid>/stat: состояние (R - работает, S - спит...) и время в тиках. */
    data class TaskStat(val name: String, val state: Char, val utime: Long, val stime: Long) {
        val total get() = utime + stime
    }

    /** /proc/<pid>/task/<tid>/stat. Имя может содержать пробелы и скобки. */
    fun parseTaskStat(text: String): TaskStat? {
        val open = text.indexOf('(')
        val close = text.lastIndexOf(')')
        if (open < 0 || close < open) return null
        val rest = text.substring(close + 2).trim().split(' ')
        // после имени: state(3) ... utime(14) stime(15) - в rest это индексы 11 и 12
        val utime = rest.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = rest.getOrNull(12)?.toLongOrNull() ?: return null
        // У пула потоков номера в имени разные (dav1d-worker-3): складываем их вместе
        val name = text.substring(open + 1, close).trimEnd { it.isDigit() || it == '-' || it == '#' }
        return TaskStat(name.ifEmpty { "?" }, rest[0].firstOrNull() ?: '?', utime, stime)
    }

    /** /proc/<pid>/task/<tid>/status: (добровольные, принудительные) переключения контекста. */
    fun parseCtxtSwitches(status: String): Pair<Long, Long>? {
        fun field(key: String) = status.lineSequence().firstOrNull { it.startsWith(key) }
            ?.substringAfter(':')?.trim()?.toLongOrNull()
        val voluntary = field("voluntary_ctxt_switches") ?: return null
        val involuntary = field("nonvoluntary_ctxt_switches") ?: return null
        return voluntary to involuntary
    }

    class Totals(
        val seconds: Int,
        val contentFps: Float,
        val shown: Long,
        val dropped: Long,
        val skipped: Long,
        val rebufferings: Int,
        val rebufferSeconds: Int,
        val audioUnderruns: Int,
        val maxCpuBusyPercent: Int,
        val avgCpuBusyPercent: Int,
        val busiestThread: String?,
        val busiestThreadPercent: Int,
        val cores: Int,
        val maxFreqMhz: Int,
        val minSeenFreqMhz: Int,
        val maxTempC: Int,
    )

    /** Подсказки, во что упирается воспроизведение. Пороги грубые: это ориентир, а не диагноз. */
    fun hints(t: Totals): List<String> {
        val out = mutableListOf<String>()
        if (t.seconds <= 0) return out
        val shownFps = t.shown.toFloat() / t.seconds
        if (t.contentFps > 0) {
            val share = shownFps / t.contentFps
            out += "Показано %.1f к/с из %.1f (%d%%)".format(shownFps, t.contentFps, (share * 100).toInt())
            if (share >= 0.95f) out += "Видео идет с полной частотой кадров"
        }
        if (t.rebufferings > 0) {
            out += "Подгрузка (буферизация) ${t.rebufferings} раз, ${t.rebufferSeconds} с: не хватает скорости сети или раздачи, процессор тут ни при чем"
        }
        if (t.audioUnderruns > 0) out += "Звук прерывался ${t.audioUnderruns} раз (опустел буфер звука)"
        if (t.maxCpuBusyPercent >= 0 && t.avgCpuBusyPercent >= 85) {
            out += "Процессор занят в среднем на ${t.avgCpuBusyPercent}%: не хватает процессора"
        }
        if (t.busiestThread != null && t.busiestThreadPercent >= 90) {
            out += "Поток ${t.busiestThread} занимает ${t.busiestThreadPercent}% одного ядра: упор в один поток, остальные ядра не помогут"
        }
        if (t.maxFreqMhz > 0 && t.minSeenFreqMhz in 1 until t.maxFreqMhz * 8 / 10) {
            out += "Частота процессора падала до ${t.minSeenFreqMhz} МГц из ${t.maxFreqMhz}: возможен перегрев или экономия"
        }
        if (t.maxTempC >= 80) out += "Температура доходила до ${t.maxTempC} °C"
        val lost = t.dropped + t.skipped
        if (lost > 0) {
            out += "Выброшено опоздавшими ${t.dropped}, не декодировано (облегчение) ${t.skipped}"
        }
        return out
    }
}
