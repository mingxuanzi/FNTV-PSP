package com.qiaokes.fntv.spatial.platform

import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import com.qiaokes.fntv.spatial.ui.player.PlayerInputBus

class LaunchActivity : SpatialLaunchActivity() {
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            Log.i("FntvInput", "global tap at ${ev.x.toInt()},${ev.y.toInt()}")
            PlayerInputBus.notifyTap()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_BUTTON_A ||
            keyCode == KeyEvent.KEYCODE_BUTTON_R1 ||
            keyCode == KeyEvent.KEYCODE_BUTTON_R2 ||
            keyCode == KeyEvent.KEYCODE_BUTTON_L1 ||
            keyCode == KeyEvent.KEYCODE_BUTTON_L2
        ) {
            Log.i("FntvInput", "global key tap=$keyCode")
            PlayerInputBus.notifyTap()
        }
        return super.onKeyDown(keyCode, event)
    }
}
