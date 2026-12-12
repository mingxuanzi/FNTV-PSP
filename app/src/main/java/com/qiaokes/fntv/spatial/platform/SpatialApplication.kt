package com.qiaokes.fntv.spatial.platform

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.launch
import com.qiaokes.fntv.spatial.mainApp

class SpatialApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
        launch(::mainApp)
    }

    override fun onTerminate() {
        if (AppGraph.isInitialized()) {
            AppGraph.playerController.stop()
            AppGraph.playbackProxy.stop()
        }
        super.onTerminate()
    }
}
