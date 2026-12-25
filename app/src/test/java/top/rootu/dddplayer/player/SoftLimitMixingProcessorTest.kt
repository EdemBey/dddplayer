package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.ChannelMixingMatrix
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SoftLimitMixingProcessorTest {

    private fun mix(left: Short, right: Short): Short {
        val processor = SoftLimitMixingProcessor(listOf(ChannelMixingMatrix(2, 1, floatArrayOf(1f, 1f))))
        processor.configure(AudioFormat(48000, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        val input = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).putShort(left).putShort(right)
        input.flip()
        processor.queueInput(input)
        return processor.output.order(ByteOrder.nativeOrder()).short
    }

    @Test
    fun `quiet sum is untouched`() = assertEquals(3000.toShort(), mix(1000, 2000))

    @Test
    fun `loud sum is limited, not wrapped or flattened`() {
        val one = mix(20000, 10000)
        val two = mix(20000, 14000)
        assertTrue(one > 26000)
        assertTrue(two > one)
    }
}
