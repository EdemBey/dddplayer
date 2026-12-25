package top.rootu.dddplayer.player

import androidx.media3.exoplayer.Renderer

/** Задержка субтитров: рендерер видит позицию на delay меньше, значит реплика появляется позже. Положительная - позже. */
class DelayedTextRenderer(private val renderer: Renderer) : Renderer by renderer {
    @Volatile var delayUs: Long = 0L

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) =
        renderer.render(positionUs - delayUs, elapsedRealtimeUs)
}
