package top.rootu.dddplayer.player

/**
 * Small reads in a row are served from one big request: over Wi-Fi a request costs its round trip, and extractors
 * ask for a few KB at a time.
 *
 * @param fetch reads from a position into the array, returns how many bytes or -1 at the end
 */
internal class ReadAhead(
    private val blockSize: Int = 512 * 1024,
    private val fetch: (position: Long, buffer: ByteArray, offset: Int, length: Int) -> Int
) {
    private var block: ByteArray? = null
    private var start = 0L
    private var filled = 0
    /** Grows while the reads go in a row: a file with sound far from its picture jumps all the time. */
    private var ahead = 0

    /** @param remaining how many bytes there are from [position], nothing is asked for after them */
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int, remaining: Long): Int {
        if (position < start || position >= start + filled) {
            ahead = minOf(blockSize, if (ahead > 0 && position == start + filled) ahead * 2 else FIRST_SIZE)
            filled = 0
            start = position
            if (length >= ahead) {
                val read = fetch(position, buffer, offset, length)
                if (read > 0) start += read
                return read
            }
            val want = minOf(ahead.toLong(), remaining).toInt()
            val target = block?.takeIf { it.size >= want } ?: ByteArray(want).also { block = it }
            val read = fetch(position, target, 0, want)
            if (read <= 0) return read
            filled = read
        }
        val from = (position - start).toInt()
        val count = minOf(length, filled - from)
        block!!.copyInto(buffer, offset, from, from + count)
        return count
    }

    private companion object {
        const val FIRST_SIZE = 64 * 1024
    }
}
