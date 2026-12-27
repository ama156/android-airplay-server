package io.github.jqssun.airplay.net

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log

// stops Wi-Fi power saving, which otherwise makes frames arrive in bursts, while a sender is connected
class WifiStreamLock(context: Context) {

    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var lock: WifiManager.WifiLock? = null

    @Synchronized
    fun acquire() {
        if (lock != null) return
        // not WIFI_MODE_FULL_LOW_LATENCY: it also turns on vendor modes, and a Galaxy Tab A (2019) stopped
        // passing any data 45 s into one. This one only turns power saving off
        @Suppress("DEPRECATION")
        val mode = WifiManager.WIFI_MODE_FULL_HIGH_PERF
        lock = try {
            wifi?.createWifiLock(mode, "airplay:stream")?.apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) {
            Log.w(TAG, "wifi lock refused", e)
            null
        }
    }

    @Synchronized
    fun release() {
        runCatching { lock?.release() }
        lock = null
    }

    private companion object { const val TAG = "WifiStreamLock" }
}
