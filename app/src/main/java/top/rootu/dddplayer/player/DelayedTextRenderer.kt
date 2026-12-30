package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.text.TextRenderer

/**
 * Subtitle delay: the renderer sees a position that is delay behind, so a cue appears later.
 * A negative delay shows it earlier.
 *
 * ExoPlayer reports the stream end only to a [TextRenderer] itself (an instanceof check), not to a wrapper.
 * Without it a cue longer than the video keeps the player from ending, so the end is computed here.
 */
class DelayedTextRenderer(private val renderer: TextRenderer) : ForwardingRenderer(renderer) {
    @Volatile var delayUs: Long = 0L

    private val period = Timeline.Period()
    private var timeline: Timeline = Timeline.EMPTY
    private var periodUid: Any? = null
    private var streamOffsetUs = 0L

    override fun setTimeline(timeline: Timeline) {
        this.timeline = timeline
        super.setTimeline(timeline)
    }

    override fun enable(
        configuration: RendererConfiguration,
        formats: Array<Format>,
        stream: SampleStream,
        positionUs: Long,
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId
    ) {
        periodUid = mediaPeriodId.periodUid
        streamOffsetUs = offsetUs
        super.enable(
            configuration, formats, stream, positionUs, joining, mayRenderStartOfStream,
            startPositionUs, offsetUs, mediaPeriodId
        )
    }

    override fun replaceStream(
        formats: Array<Format>,
        stream: SampleStream,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId
    ) {
        periodUid = mediaPeriodId.periodUid
        streamOffsetUs = offsetUs
        super.replaceStream(formats, stream, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val delay = delayUs
        if (renderer.isCurrentStreamFinal) {
            val endUs = streamEndUs()
            // The end is shifted too, so subtitles end with the video at any delay
            renderer.setFinalStreamEndPositionUs(if (endUs == C.TIME_UNSET) endUs else endUs - delay)
        }
        super.render(positionUs - delay, elapsedRealtimeUs)
    }

    private fun streamEndUs(): Long {
        val index = periodUid?.let { timeline.getIndexOfPeriod(it) } ?: C.INDEX_UNSET
        if (index == C.INDEX_UNSET) return C.TIME_UNSET
        val durationUs = timeline.getPeriod(index, period).durationUs
        return if (durationUs == C.TIME_UNSET) C.TIME_UNSET else streamOffsetUs + durationUs
    }
}
