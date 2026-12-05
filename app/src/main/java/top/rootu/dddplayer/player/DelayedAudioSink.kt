package top.rootu.dddplayer.player

import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import top.rootu.dddplayer.logic.DelayLogic

/**
 * Задержка звука. Часы плеера ведет аудио: видео показывает кадр с меткой, равной позиции sink.
 * Если сообщить позицию P + delay, видео уйдет вперед на delay относительно того, что слышно,
 * то есть звук будет звучать позже картинки на delay. Положительная задержка - звук позже (как в VLC).
 */
class DelayedAudioSink(sink: AudioSink) : ForwardingAudioSink(sink) {
    @Volatile var delayUs: Long = 0L

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long =
        DelayLogic.shiftPosition(super.getCurrentPositionUs(sourceEnded), delayUs, AudioSink.CURRENT_POSITION_NOT_SET)
}
