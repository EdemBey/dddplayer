package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Test
import top.rootu.dddplayer.logic.TorrentQueueTuner.Companion.LONG
import top.rootu.dddplayer.logic.TorrentQueueTuner.Companion.SHORT

class TorrentQueueTunerTest {

    private val tuner = TorrentQueueTuner()
    private var now = 0L
    private var position = 0L

    /** Plays for [seconds] a film that needs [needed] with the speed the torrent has with each queue. */
    private fun play(seconds: Int, needed: Long = 100, isResting: Boolean = false, peers: (second: Int) -> Int = { 4 }, speed: (queue: Int, second: Int) -> Int): Int {
        repeat(seconds) {
            now += 1_000
            position += 1_000
            tuner.update(now, position, speed(tuner.seconds, it).toLong(), needed, isResting, peers(it))
        }
        return tuner.seconds
    }

    @Test
    fun `the longer queue stays when the peers answer late`() {
        assertEquals(LONG, play(30) { queue, _ -> if (queue == LONG) 80 else 10 })
        assertEquals(LONG, play(300) { _, _ -> 10 })
    }

    @Test
    fun `stuck before the header is read`() {
        assertEquals(LONG, play(60, needed = 0) { queue, _ -> if (queue == LONG) 50 else 10 })
    }

    @Test
    fun `no data yet is not a sign of late answers`() {
        for (silence in 1..40) {
            val fresh = TorrentQueueTuner()
            repeat(120) { fresh.update(it * 1_000L, 0, if (it < silence) 0 else 200, 100, false, 4) }
            assertEquals("silent for $silence s", SHORT, fresh.seconds)
        }
    }

    @Test
    fun `a seek ends the trial, another one follows soon`() {
        val speed = { queue: Int, _: Int -> if (queue == LONG) 80 else 10 }
        assertEquals(LONG, play(15, speed = speed))
        position += 600_000
        assertEquals(SHORT, play(1, speed = speed))
        assertEquals(LONG, play(60, speed = speed))
    }

    @Test
    fun `a trial is not judged while there is nothing to load`() {
        assertEquals(LONG, play(15) { _, _ -> 10 })
        assertEquals(LONG, play(20, isResting = true) { _, _ -> 0 })
        assertEquals(LONG, play(300) { queue, _ -> if (queue == LONG) 80 else 10 })
    }

    @Test
    fun `back when it does not help, and trials become rare`() {
        assertEquals(LONG, play(15) { _, _ -> 50 })
        assertEquals(SHORT, play(20) { _, _ -> 50 })
        var trials = 0
        repeat(3_600) {
            val before = tuner.seconds
            if (play(1) { _, _ -> 50 } > before) trials++
        }
        assertEquals(5, trials)
    }

    @Test
    fun `not touched when the speed is enough or there is nothing to load`() {
        assertEquals(SHORT, play(100) { _, _ -> 130 })
        assertEquals(SHORT, play(100, isResting = true) { _, _ -> 10 })
    }

    @Test
    fun `not touched while the speed still grows`() {
        assertEquals(SHORT, play(24) { _, second -> 1 shl second / 4 })
    }

    @Test
    fun `a seek starts the measuring anew`() {
        repeat(20) {
            position += 600_000
            assertEquals(SHORT, play(8) { _, _ -> 10 })
        }
    }

    @Test
    fun `more speed from more peers is not the merit of the queue`() {
        val peers = { second: Int -> if (second < 14) 2 else 5 }
        play(60, needed = 1_000, peers = peers) { _, second -> 10 * peers(second) }
        assertEquals(SHORT, tuner.seconds)
    }
}
