package io.github.jqssun.airplay

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import io.github.jqssun.airplay.diag.DiagLog

@HiltAndroidApp
class AirPlayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
    }
}
