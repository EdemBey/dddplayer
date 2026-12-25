package top.rootu.dddplayer.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import top.rootu.dddplayer.logic.SoftLimiter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Микшер с мягким ограничителем. Микшер Media3 1.4.1 считает только в 16 битах и обрезает перегрузку,
 * поэтому здесь каналы складываются во float, ограничиваются ([SoftLimiter]) и возвращаются в 16 бит.
 */
@OptIn(UnstableApi::class)
internal class SoftLimitMixingProcessor(matrices: List<ChannelMixingMatrix>) : BaseAudioProcessor() {

    private val byInputChannels = matrices.associateBy { it.inputChannelCount }
    private var matrix: ChannelMixingMatrix? = null

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw UnhandledAudioFormatException(inputAudioFormat)
        val found = byInputChannels[inputAudioFormat.channelCount]
            ?: throw UnhandledAudioFormatException(inputAudioFormat)
        if (found.isIdentity) return AudioFormat.NOT_SET
        return AudioFormat(inputAudioFormat.sampleRate, found.outputChannelCount, C.ENCODING_PCM_16BIT)
    }

    override fun onFlush() {
        matrix = byInputChannels[inputAudioFormat.channelCount]
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val mix = matrix ?: return
        val input = inputBuffer.order(ByteOrder.nativeOrder())
        val inputs = mix.inputChannelCount
        val outputs = mix.outputChannelCount
        val frames = input.remaining() / (inputs * 2)
        val output = replaceOutputBuffer(frames * outputs * 2)
        val frame = FloatArray(inputs)
        repeat(frames) {
            for (i in 0 until inputs) frame[i] = input.short / 32768f
            for (o in 0 until outputs) {
                var sum = 0f
                for (i in 0 until inputs) sum += frame[i] * mix.getMixingCoefficient(i, o)
                output.putShort((SoftLimiter.apply(sum) * 32768f).coerceIn(-32768f, 32767f).toInt().toShort())
            }
        }
        input.position(input.limit())
        output.flip()
    }
}
