package top.rootu.dddplayer.logic

import java.util.Locale

/** Average bitrate of the video and the current download speed, bits per second; null - not known or not from the network. */
data class StreamRates(val bitrate: Long?, val downloadSpeed: Long?) {

    /** "18.5 / ↓64.2", empty when nothing is known. The unit (Mbit/s) comes from the resources. */
    fun format(): String = listOfNotNull(bitrate?.let(::megabits), downloadSpeed?.let { "↓" + megabits(it) }).joinToString(" / ")

    companion object {
        fun megabits(bits: Long): String = String.format(Locale.US, "%.1f", bits / 1_000_000.0)

        fun averageBitrate(sizeBytes: Long?, durationMs: Long): Long? =
            if (sizeBytes == null || sizeBytes <= 0 || durationMs <= 0) null else (sizeBytes * 8000.0 / durationMs).toLong()
    }
}

/** Speed from a growing byte counter, once a second. */
class SpeedMeter {
    var bitsPerSecond = 0L
        private set
    private var lastBytes = 0L
    private var lastMs = 0L

    fun update(totalBytes: Long, nowMs: Long) {
        val elapsed = nowMs - lastMs
        if (elapsed < 1000) return
        // After a break in the updates (pause) the average over the break means nothing
        if (elapsed < 3000) bitsPerSecond = (totalBytes - lastBytes) * 8000 / elapsed
        lastBytes = totalBytes
        lastMs = nowMs
    }

    /** Nothing is loading any more. */
    fun stop() {
        bitsPerSecond = 0
        lastMs = 0
    }
}
