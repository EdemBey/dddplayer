package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class TorrentPeerTunerTest {

    private val tuner = TorrentPeerTuner()
    private var now = 0L
    private var position = 0L

    /** Plays for [seconds] with the speed the torrent has with each limit, in percent of what the film needs. */
    private fun play(seconds: Int, isResting: (second: Int) -> Boolean = { false }, isFull: Boolean = true, speed: (limit: Int) -> Int): Int {
        repeat(seconds) {
            now += 1_000
            position += 1_000
            val limit = tuner.limit
            tuner.update(now, position, speed(limit) * 1_000L, 100_000, isResting(it), if (isFull) limit else limit / 2)
        }
        return tuner.limit
    }

    @Test
    fun `more peers while they help and the film needs them`() {
        assertEquals(60, play(19) { it })
        // 1% of the film per peer: enough (125%) with 140
        assertEquals(140, play(300) { it })
        assertEquals(140, play(300) { it })
    }

    @Test
    fun `back when more peers do not help`() {
        assertEquals(80, play(25) { 50 })
        assertEquals(60, play(20) { 50 })
        assertEquals(60, play(100) { 50 })
    }

    @Test
    fun `never above the greatest option`() {
        assertEquals(200, play(1_000) { it / 4 })
    }

    @Test
    fun `not touched when the speed is enough, much is downloaded or there are no more peers`() {
        assertEquals(60, play(100) { 200 })
        assertEquals(60, play(100, isResting = { it % 4 == 0 }) { 90 })
        assertEquals(60, play(100, isFull = false) { 10 })
    }

    @Test
    fun `trials that do not help become rare`() {
        var raises = 0
        repeat(3_600) {
            val before = tuner.limit
            if (play(1) { 50 } > before) raises++
        }
        // At first after 2 minutes, then 4, 8 and so on
        assertEquals(5, raises)
    }

    @Test
    fun `starts anew after a long pause`() {
        assertEquals(60, play(15) { 10 })
        now += 60_000
        assertEquals(60, play(15) { 10 })
        assertEquals(80, play(10) { 10 })
    }

    @Test
    fun `not touched right after a seek`() {
        repeat(20) {
            position += 60_000
            assertEquals(60, play(15) { 10 })
        }
    }
}
