package top.rootu.dddplayer.logic

import kotlin.math.abs

/**
 * The "Auto" limit of peers: more of them only while the torrent is slower than the film and only if they help.
 * Asked about once a second with what the torrent does now; every decision takes [WINDOW_MS] of even playback.
 */
class TorrentPeerTuner {

    var limit = TorrentLogic.DEFAULT_MAX_PEERS
        private set
    private var windowStart = -1L
    private var lastTime = 0L
    private var lastPosition = 0L
    private var rateSum = 0L
    private var samples = 0
    private var restingSamples = 0
    private var isSettling = true
    // The speed before the limit was raised, 0 - no trial is going on
    private var rateBefore = 0L
    private var restUntil = 0L
    private var restMs = FIRST_REST_MS

    /**
     * [needed] - bytes per second the film takes, [isResting] - all that is wanted now is downloaded, [peers] - connections
     * including those being opened.
     * Returns the limit to use from now on.
     */
    fun update(now: Long, positionMs: Long, rate: Long, needed: Long, isResting: Boolean, peers: Int): Int {
        // At the start, after a seek and after a pause the speed grows from zero
        val isJump = abs(positionMs - lastPosition) > now - lastTime + MAX_GAP_MS
        if (windowStart < 0 || isJump || now - lastTime > MAX_GAP_MS) startWindow(now, isSettling = true)
        lastTime = now
        lastPosition = positionMs
        rateSum += rate
        samples++
        if (isResting) restingSamples++
        if (now - windowStart < WINDOW_MS) return limit
        val average = rateSum / samples
        // The speed of a torrent that has nothing to load says nothing
        val isSlow = restingSamples * 5 < samples && average < needed * SPARE_PERCENT / 100
        val wasSettling = isSettling
        startWindow(now, isSettling = false)
        if (wasSettling) return limit

        if (rateBefore > 0) {
            val helped = !isSlow || average >= rateBefore * GAIN_PERCENT / 100
            rateBefore = 0
            if (!helped) {
                limit -= STEP
                restUntil = now + restMs
                // The speed jumps by itself: repeated trials would creep up to the greatest limit
                restMs *= 2
                return limit
            }
        }
        if (isSlow && now >= restUntil && peers >= limit * FULL_PERCENT / 100 && limit + STEP <= TorrentLogic.MAX_PEERS_OPTIONS.max()) {
            rateBefore = maxOf(average, 1)
            limit += STEP
            // The new peers need time to connect and to gain speed
            startWindow(now, isSettling = true)
        }
        return limit
    }

    private fun startWindow(now: Long, isSettling: Boolean) {
        windowStart = now
        rateSum = 0
        samples = 0
        restingSamples = 0
        this.isSettling = isSettling
    }

    companion object {
        const val STEP = 20
        const val WINDOW_MS = 10_000L
        private const val MAX_GAP_MS = 5_000L
        private const val SPARE_PERCENT = 125
        private const val GAIN_PERCENT = 110
        private const val FULL_PERCENT = 90
        // After a trial that did not help
        private const val FIRST_REST_MS = 120_000L
    }
}
