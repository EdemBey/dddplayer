package top.rootu.dddplayer.logic

import kotlin.math.abs

/**
 * How many seconds of requests wait at each peer. Few make seeks fast: the peers first send what was asked for the old place.
 * But when the peers answer later than that, their queues run dry and the speed gets stuck near zero. Such peers cannot be told
 * from slow ones, so the longer queue is tried when the torrent is slower than the film, and stays only if it helps.
 * Asked about once a second with what the torrent does now.
 */
class TorrentQueueTuner {

    var seconds = SHORT
        private set
    private var windowStart = -1L
    private var lastTime = 0L
    private var lastPosition = 0L
    private var rateSum = 0L
    private var samples = 0
    private var restingSamples = 0
    private var isSettling = true
    // The speed in the window before, -1 - there was none
    private var previous = -1L
    // The speed before the queue was made longer, -1 - no trial is going on
    private var rateBefore = -1L
    private var peersBefore = 1
    private var trialStart = 0L
    private var restUntil = 0L
    private var restMs = FIRST_REST_MS

    /**
     * [needed] - bytes per second the film takes, 0 - not known yet: the player still waits for the header.
     * [isResting] - all that is wanted now is downloaded, [peers] - connections now.
     * Returns the seconds to use from now on.
     */
    fun update(now: Long, positionMs: Long, rate: Long, needed: Long, isResting: Boolean, peers: Int): Int {
        // It has helped: the peers of this torrent are like that
        if (seconds == LONG && rateBefore < 0) return seconds
        // At the start, after a seek and after a pause the speed grows from zero
        val isJump = abs(positionMs - lastPosition) > now - lastTime + MAX_GAP_MS
        if (windowStart < 0 || isJump || now - lastTime > MAX_GAP_MS) {
            // The speeds before and after a seek say nothing about the queue
            if (rateBefore >= 0) seconds = SHORT
            rateBefore = -1
            startWindow(now, isSettling = true)
        }
        lastTime = now
        lastPosition = positionMs
        rateSum += rate
        samples++
        if (isResting) restingSamples++
        if (now - windowStart < WINDOW_MS) return seconds
        val average = rateSum / samples
        // The speed of a torrent that has nothing to load says nothing
        val isBusy = restingSamples == 0
        val isSlow = isBusy && (needed == 0L || average < needed * SPARE_PERCENT / 100)
        val before = previous
        val wasSettling = isSettling
        startWindow(now, isSettling = false)
        if (wasSettling) return seconds
        previous = average

        if (rateBefore >= 0) {
            if (!isBusy) return seconds
            // More speed from more peers is not the merit of the queue
            val expected = rateBefore * maxOf(peers, peersBefore) / peersBefore
            if (average > expected * GAIN_PERCENT / 100) {
                rateBefore = -1
            } else if (now - trialStart >= TRIAL_MS) {
                rateBefore = -1
                seconds = SHORT
                restUntil = now + restMs
                restMs *= 2
            }
        } else if (isSlow && average > 0 && now >= restUntil && before >= 0 && average <= before * GROWING_PERCENT / 100) {
            rateBefore = average
            peersBefore = maxOf(peers, 1)
            seconds = LONG
            trialStart = now
            startWindow(now, isSettling = true)
        }
        return seconds
    }

    private fun startWindow(now: Long, isSettling: Boolean) {
        windowStart = now
        rateSum = 0
        samples = 0
        restingSamples = 0
        this.isSettling = isSettling
        if (isSettling) previous = -1
    }

    companion object {
        const val SHORT = 1
        const val LONG = 3
        private const val WINDOW_MS = 4_000L
        // The queues grow with the speed, so slowly at first
        private const val TRIAL_MS = 16_000L
        private const val MAX_GAP_MS = 5_000L
        private const val SPARE_PERCENT = 125
        private const val GAIN_PERCENT = 150
        private const val GROWING_PERCENT = 120
        // After a trial that did not help
        private const val FIRST_REST_MS = 60_000L
    }
}
