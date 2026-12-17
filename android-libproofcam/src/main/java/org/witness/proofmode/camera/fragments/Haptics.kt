package org.witness.proofmode.camera.fragments

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView

/**
 * Lightweight haptics for the camera UI.
 *
 * Uses the platform [View] feedback API rather than a [android.os.Vibrator], so it
 * needs no `VIBRATE` permission and automatically honours the user's system haptic
 * setting. [HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING] keeps our custom
 * Compose controls feeling alive regardless of the host view's own flag, while the
 * global "touch feedback" preference is still respected.
 */
class CameraHaptics(private val view: View) {
    /**
     * Mutable rather than a constructor argument: gesture handlers hold on to this
     * instance for their whole lifetime, so a change has to reach them in place.
     */
    var enabled: Boolean = true

    /** Crisp confirming tick for primary actions: shutter release, record start/stop. */
    fun capture() = enabled && view.performHapticFeedback(
        HapticFeedbackConstants.VIRTUAL_KEY,
        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
    )

    /** Subtle tick for discrete selection changes: the camera/video mode toggle. */
    fun tick() = enabled && view.performHapticFeedback(
        HapticFeedbackConstants.CLOCK_TICK,
        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
    )
}

/**
 * Whether [rememberCameraHaptics] may vibrate. The video screen turns it off around its
 * manual controls while recording: the vibration motor is loud enough to be picked up
 * by the mic.
 */
val LocalCameraHapticsEnabled = staticCompositionLocalOf { true }

/** Remembers a [CameraHaptics] bound to the current Compose host view. */
@Composable
fun rememberCameraHaptics(): CameraHaptics {
    val view = LocalView.current
    val enabled = LocalCameraHapticsEnabled.current
    val haptics = remember(view) { CameraHaptics(view) }
    SideEffect { haptics.enabled = enabled }
    return haptics
}
