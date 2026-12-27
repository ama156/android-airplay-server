package io.github.jqssun.airplay.renderer

/**
 * when to show each picture so that uneven arrival does not show: a fixed time after the quickest
 * recent trip from the sender. a picture later than that is due at once
 */
class PlayoutClock(private val bufferNs: Long) {

    private var quickestNs = Long.MIN_VALUE

    fun dueNs(capturedNs: Long, nowNs: Long): Long {
        val trip = nowNs - capturedNs
        quickestNs = when {
            // first picture, or the sender's clock was set
            quickestNs == Long.MIN_VALUE || trip - quickestNs > RESET_NS -> trip
            trip < quickestNs -> trip
            // forget slowly, as the two clocks drift apart
            else -> quickestNs + (trip - quickestNs) / FORGET
        }
        return (capturedNs + quickestNs + bufferNs).coerceAtLeast(nowNs)
    }

    private companion object {
        const val RESET_NS = 1_000_000_000L
        const val FORGET = 512
    }
}
