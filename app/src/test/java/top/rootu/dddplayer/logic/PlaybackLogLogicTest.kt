package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackLogLogicTest {

    @Test
    fun `proc stat cpu line`() {
        // user nice system idle iowait irq softirq
        assertEquals(60L to 160L, PlaybackLogLogic.parseProcStatCpu("cpu  40 0 20 90 10 0 0 0 0 0"))
        assertNull(PlaybackLogLogic.parseProcStatCpu("cpu0 1 2 3 4"))
    }

    @Test
    fun `task stat with spaces and pool number in the name`() {
        val stat = "1234 (dav1d-worker-3) S 1 2 3 4 5 6 7 8 9 10 250 50 0 0 20 0"
        assertEquals(PlaybackLogLogic.TaskStat("dav1d-worker", 'S', 250, 50), PlaybackLogLogic.parseTaskStat(stat))
        val spaced = "77 (ExoPlayer:Playback) R 1 2 3 4 5 6 7 8 9 10 11 4 0 0"
        val t = PlaybackLogLogic.parseTaskStat(spaced)!!
        assertEquals("ExoPlayer:Playback", t.name)
        assertEquals('R', t.state)
        assertEquals(15L, t.total)
        assertNull(PlaybackLogLogic.parseTaskStat("garbage"))
    }

    @Test
    fun `context switches from task status`() {
        val status = "Name:\tAudioTrack\nState:\tR (running)\nvoluntary_ctxt_switches:\t45210\nnonvoluntary_ctxt_switches:\t312\n"
        assertEquals(45210L to 312L, PlaybackLogLogic.parseCtxtSwitches(status))
        assertNull(PlaybackLogLogic.parseCtxtSwitches("Name:\tx\n"))
    }

    private fun totals(
        shown: Long = 250, rebuf: Int = 0, avgCpu: Int = 50, thread: Int = 40, minFreq: Int = 1600
    ) = PlaybackLogLogic.Totals(
        seconds = 10, contentFps = 25f, shown = shown, dropped = 0, skipped = 0,
        rebufferings = rebuf, rebufferSeconds = rebuf * 2, audioUnderruns = 0,
        maxCpuBusyPercent = avgCpu, avgCpuBusyPercent = avgCpu, busiestThread = "ExoPlayer:Playback",
        busiestThreadPercent = thread, cores = 4, maxFreqMhz = 1600, minSeenFreqMhz = minFreq, maxTempC = 60
    )

    @Test
    fun `smooth playback says so`() {
        val h = PlaybackLogLogic.hints(totals())
        assertTrue(h.any { it.contains("полной частотой") })
    }

    @Test
    fun `each bottleneck gets its hint`() {
        assertTrue(PlaybackLogLogic.hints(totals(rebuf = 2)).any { it.contains("сети") })
        assertTrue(PlaybackLogLogic.hints(totals(shown = 150, avgCpu = 95)).any { it.contains("не хватает процессора") })
        assertTrue(PlaybackLogLogic.hints(totals(shown = 150, thread = 98)).any { it.contains("один поток") })
        assertTrue(PlaybackLogLogic.hints(totals(minFreq = 800)).any { it.contains("перегрев") })
    }
}
