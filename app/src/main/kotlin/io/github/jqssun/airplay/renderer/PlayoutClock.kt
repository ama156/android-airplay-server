package io.github.jqssun.airplay.renderer

/**
 * when to show each picture so that uneven arrival does not show: a fixed time after the quickest
 * recent trip from the sender, so never more than [bufferNs] after it arrived
 */
class PlayoutClock(private val bufferNs: Long) {

    private var quickestNs = Long.MIN_VALUE

    /**
     * [arrivedNs] has to be when the picture came in from the network. taken any later it includes time
     * spent waiting here, which then counts as a longer trip, and the delay grows without end
     */
    fun dueNs(capturedNs: Long, arrivedNs: Long): Long {
        val trip = arrivedNs - capturedNs
        quickestNs = when {
            // first picture, or the sender's clock was set
            quickestNs == Long.MIN_VALUE || trip - quickestNs > RESET_NS -> trip
            trip < quickestNs -> trip
            // forget slowly, as the two clocks drift apart
            else -> quickestNs + (trip - quickestNs) / FORGET
        }
        return capturedNs + quickestNs + bufferNs
    }

    private companion object {
        const val RESET_NS = 1_000_000_000L
        const val FORGET = 512
    }
}
