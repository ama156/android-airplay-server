package io.github.jqssun.airplay.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import io.github.jqssun.airplay.diag.DiagLog
import java.net.Inet4Address
import java.net.InetAddress

/**
 * watches a running server: ends sessions whose sender has vanished, asks for a restart if the server
 * died, and records what a later "why did it disconnect" needs
 */
class SessionMonitor(context: Context, private val host: Host) {

    interface Host {
        val connections: Int
        /** ms since the sender was last heard from, [UNKNOWN] or [SERVER_DEAD] */
        fun silenceMs(): Long
        fun videoStats(): String
        fun dropSender(reason: String)
        fun serverDied()
        fun networkBack()
        fun trouble(trouble: Trouble)
    }

    /** why the picture stands still */
    enum class Trouble { NONE, SENDER, WIFI }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var worker: HandlerThread? = null
    private var handler: Handler? = null

    // monitor thread only
    private var sessionStart = 0L
    private var lastReport = 0L
    private var warned = false
    private var dropped = false
    private var streamLostAt = 0L
    @Volatile private var mainSeenAt = 0L
    private var mainStuck = false
    private var networkLost = false
    private var trouble = Trouble.NONE
    // some routers never answer, which says nothing about the Wi-Fi
    private var routerAnswers = false
    @Volatile private var wifi: Network? = null

    fun start() {
        if (worker != null) return
        val t = HandlerThread("SessionMonitor").apply { start() }
        worker = t
        mainSeenAt = SystemClock.elapsedRealtime()
        handler = Handler(t.looper).also { it.postDelayed(tick, TICK_MS) }
        runCatching {
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            connectivity?.registerNetworkCallback(request, networkCallback)
        }.onFailure { DiagLog.log("Network changes not watched: $it") }
    }

    fun stop() {
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
        handler?.removeCallbacksAndMessages(null)
        handler = null
        worker?.quitSafely()
        worker = null
    }

    /** the video connection broke: the sender either ends or restarts it soon, or is gone */
    fun streamLost() {
        handler?.post { streamLostAt = SystemClock.elapsedRealtime() }
    }

    private val tick = object : Runnable {
        override fun run() {
            runCatching { _check() }.onFailure { DiagLog.error("Session monitor", it) }
            // on this thread's own queue: after a restart, handler belongs to the next one
            Looper.myLooper()?.let { Handler(it).postDelayed(this, TICK_MS) }
        }
    }

    private fun _check() {
        val now = SystemClock.elapsedRealtime()
        _checkMain(now)
        val silence = host.silenceMs()
        if (silence == SERVER_DEAD) {
            DiagLog.log("Server thread has died, restarting the server")
            main.post { host.serverDied() }
            return
        }
        if (host.connections == 0) {
            sessionStart = 0
            streamLostAt = 0
            warned = false
            dropped = false
            // the session is over, but nobody can connect until this is fixed
            if (trouble != Trouble.WIFI || _routerReachable()) _setTrouble(Trouble.NONE)
            return
        }
        if (sessionStart == 0L) {
            sessionStart = now
            lastReport = now
            routerAnswers = _routerReachable()
            DiagLog.log("Session: ${_conditions()}, router ${if (routerAnswers) "answers" else "does not answer"}")
        }
        val limit = if (streamLostAt > 0) LOST_LIMIT_MS else SILENCE_LIMIT_MS
        if (silence in 0 until WARN_MS) {
            if (warned) DiagLog.log("Sender is back")
            _setTrouble(Trouble.NONE)
            warned = false
            dropped = false
            if (now - streamLostAt > LOST_LIMIT_MS) streamLostAt = 0
        } else if (silence >= limit && !dropped) {
            dropped = true
            host.dropSender("nothing heard from the sender for ${silence / 1000} s")
            DiagLog.log("At that moment: ${_conditions()}")
        } else if (silence >= WARN_MS && !warned) {
            warned = true
            DiagLog.log("Nothing heard from the sender for ${silence / 1000} s: ${_conditions()}")
            val jammed = routerAnswers && !_routerReachable()
            if (jammed) DiagLog.log("The router does not answer either: this device's Wi-Fi is not passing data")
            _setTrouble(if (jammed) Trouble.WIFI else Trouble.SENDER)
        }
        if (now - lastReport >= REPORT_MS) {
            lastReport = now
            DiagLog.log("Session ${(now - sessionStart) / 1000} s: ${host.videoStats()}, ${_conditions()}")
        }
    }

    private fun _setTrouble(t: Trouble) {
        if (t == trouble) return
        trouble = t
        host.trouble(t)
    }

    private fun _routerReachable(): Boolean = runCatching {
        val gateway = connectivity?.getLinkProperties(wifi ?: return false)?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway ?: return false
        // over Wi-Fi even when a VPN or mobile data is the default
        val address = wifi?.getByName(gateway.hostAddress) ?: InetAddress.getByAddress(gateway.address)
        (1..PING_TRIES).any { address.isReachable(PING_MS) }
    }.getOrDefault(false)

    // a stuck main thread freezes the screen and ends in "app not responding"
    private fun _checkMain(now: Long) {
        val behind = now - mainSeenAt
        if (behind > MAIN_STUCK_MS && !mainStuck) {
            mainStuck = true
            val stack = Looper.getMainLooper().thread.stackTrace.take(25).joinToString("\n    at ")
            DiagLog.log("Main thread stuck for ${behind / 1000} s:\n    at $stack")
        } else if (behind <= MAIN_STUCK_MS) mainStuck = false
        // one at a time: while it is stuck, the queued one is still to come
        if (!mainStuck) main.post { mainSeenAt = SystemClock.elapsedRealtime() }
    }

    private fun _conditions(): String {
        val parts = mutableListOf<String>()
        runCatching {
            @Suppress("DEPRECATION")
            (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo?.let {
                parts += "Wi-Fi ${it.rssi} dBm ${it.linkSpeed} Mbps ${it.frequency} MHz"
            }
        }
        val rt = Runtime.getRuntime()
        parts += "memory ${(rt.totalMemory() - rt.freeMemory()) shr 20}+${android.os.Debug.getNativeHeapAllocatedSize() shr 20} MB"
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (Build.VERSION.SDK_INT >= 29) parts += "heat ${power?.currentThermalStatus ?: 0}/6"
        if (power?.isPowerSaveMode == true) parts += "battery saver on"
        return parts.joinToString(", ")
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            if (wifi == network) wifi = null
            handler?.post { networkLost = true }
            DiagLog.log("Wi-Fi lost")
        }

        override fun onAvailable(network: Network) {
            wifi = network
            DiagLog.log("Wi-Fi available")
            handler?.post {
                if (networkLost) main.post { host.networkBack() }
                networkLost = false
            }
        }
    }

    companion object {
        const val UNKNOWN = -1L
        const val SERVER_DEAD = -2L
        private const val TICK_MS = 2_000L
        // senders report in every 2 s
        private const val WARN_MS = 7_000L
        private const val SILENCE_LIMIT_MS = 30_000L
        private const val LOST_LIMIT_MS = 10_000L
        private const val REPORT_MS = 30_000L
        private const val MAIN_STUCK_MS = 6_000L
        private const val PING_TRIES = 3
        private const val PING_MS = 700
    }
}
