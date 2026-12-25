package top.rootu.dddplayer.player

import android.content.Context

// DDD Legacy (Android 4.4): no built-in torrents (libtorrent4j needs Android 7) and no dav1d (its AAR needs 5).
// What the rest of the player reads from them answers "not there".
object TorrentEngine {
    data class Stats(
        val downloadRate: Long, val peers: Int, val fileDone: Long, val fileSize: Long, val readyAhead: Long
    )
    fun stats(hash: String, fileIndex: Int, positionMs: Long, durationMs: Long): Stats? = null
    fun setPreload(bytes: Long) {}
    fun close(hash: String) {}
}

class Av1LightRenderer {
    val queueFrames = 0
    val stage = 0
    val isLight = false
    fun takeLateness(): Pair<Int, Int> = 0 to 0
}

internal object Av1Tuning {
    fun info(): IntArray? = null
    fun sampleThread(tid: Int): Array<String>? = null
}
