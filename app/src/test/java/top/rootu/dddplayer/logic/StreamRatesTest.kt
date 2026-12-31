package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamRatesTest {

    @Test
    fun `shows only what is known`() {
        assertEquals("18.5 / ↓64.2", StreamRates(18_500_000, 64_200_000).format())
        assertEquals("18.5", StreamRates(18_500_000, null).format())
        assertEquals("↓0.0", StreamRates(null, 0).format())
        assertEquals("", StreamRates(null, null).format())
    }

    @Test
    fun `average bitrate needs a size and a duration`() {
        // 9 GB in 2 hours
        assertEquals(10_000_000L, StreamRates.averageBitrate(9_000_000_000, 7_200_000))
        assertNull(StreamRates.averageBitrate(null, 1000))
        assertNull(StreamRates.averageBitrate(1000, Long.MIN_VALUE + 1)) // C.TIME_UNSET
    }

    @Test
    fun `speed is measured once a second and not over a pause`() {
        val meter = SpeedMeter()
        meter.update(5_000_000, 100_000)
        assertEquals(0L, meter.bitsPerSecond)
        meter.update(6_000_000, 100_500)
        assertEquals(0L, meter.bitsPerSecond)
        meter.update(7_000_000, 101_000)
        assertEquals(16_000_000L, meter.bitsPerSecond)
        meter.update(8_000_000, 160_000)
        assertEquals(16_000_000L, meter.bitsPerSecond)
        meter.stop()
        assertEquals(0L, meter.bitsPerSecond)
    }
}
