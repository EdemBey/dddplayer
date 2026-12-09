package top.rootu.dddplayer.logic

/**
 * Запас готовых кадров у программного AV1 (dav1d): с ним декодер забегает вперед в легких сценах и переживает
 * короткие тяжелые. Кадры лежат в куче (direct ByteBuffer), поэтому запас считается от размера кадра и кучи:
 * под кадры берется не больше четверти кучи. Меньше [MIN] (как было всегда) не бывает, больше [MAX] не нужно.
 */
object Av1OutputBuffers {
    const val MIN = 6
    const val MAX = 16
    private const val HEAP_SHARE = 4

    /** Бит high_bitdepth из записи av1C (больше 8 бит на отсчет); null - записи нет или она не av1C. */
    fun highBitDepth(av1c: ByteArray?): Boolean? {
        if (av1c == null || av1c.size < 4 || (av1c[0].toInt() and 0x80) == 0) return null
        return (av1c[2].toInt() and 0x40) != 0
    }

    /** Буферов для кадра [width]x[height]; битность неизвестна - считаем по 2 байта на отсчет (10 бит). */
    fun count(width: Int, height: Int, highBitDepth: Boolean?, heapBytes: Long): Int {
        if (width <= 0 || height <= 0 || heapBytes <= 0) return MIN
        val bytesPerSample = if (highBitDepth == false) 1 else 2
        val frameBytes = width.toLong() * height * 3 / 2 * bytesPerSample
        return (heapBytes / HEAP_SHARE / frameBytes).coerceIn(MIN.toLong(), MAX.toLong()).toInt()
    }
}
