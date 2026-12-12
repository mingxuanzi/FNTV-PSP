package com.qiaokes.fntv.spatial.ui.player

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Shared tap bridge for the immersive Stage and the locked planar player.
 *
 * PICO delivers hand pinch / controller trigger as a tap on the focused Stage
 * window. The Stage content itself is a transparent full-space layer, so a tap
 * outside the HUD panel can otherwise be swallowed by the system compositor.
 * The launch Activity mirrors every global tap here; the Stage uses it to bring
 * the auto-hidden playback bar back without requiring the user to aim at a
 * specific panel. Planar video clicks also publish here while locked. Repeated
 * notifications from the same gesture only refresh the unlock button's timeout.
 */
object PlayerInputBus {
    private val _taps = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    val taps: SharedFlow<Unit> = _taps

    fun notifyTap() {
        _taps.tryEmit(Unit)
    }
}
