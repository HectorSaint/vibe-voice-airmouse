package com.vibecoding.voice.util

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.withSign

/**
 * KDE Connect inspired non-linear touchpad pointer acceleration & deadband-filtered gyro air-mouse math.
 */
object PointerAcceleration {

    /**
     * Maps finger delta (in dp) and frame dt (in ms) to Mac display pixel delta.
     * - Slow movement (< 0.15 dp/ms): sub-pixel precision (~0.9x) for hitting small buttons/text.
     * - Fast flick (> 1.5 dp/ms): smoothly ramps up to ~4.2x so one thumb flick crosses a Retina display.
     */
    fun accelerateTouchDelta(
        dxDp: Float,
        dyDp: Float,
        dtMs: Long,
        sensitivity: Float = 1.15f
    ): Pair<Float, Float> {
        val dist = hypot(dxDp, dyDp)
        if (dist < 0.02f) return 0f to 0f

        val safeDt = dtMs.coerceIn(4L, 48L).toFloat()
        val speedDpPerMs = dist / safeDt // typical slow=0.08, medium=0.5, fast flick=2.0+

        val accelFactor = (0.85f + (speedDpPerMs * 1.65f).pow(1.12f)).coerceIn(0.85f, 4.3f)
        val scale = accelFactor * sensitivity
        return (dxDp * scale) to (dyDp * scale)
    }

    /**
     * Converts gyroscope angular velocity (rad/s) into Mac cursor delta (px).
     * Android Phone Portrait Axes:
     *  - omegaZ (yaw left/right rotation around phone's Y/Z plane): positive = counter-clockwise (left) -> -dx
     *  - omegaX (pitch up/down tilt): positive = tilting top toward user (up) -> -dy
     */
    fun gyroToCursorDelta(
        omegaXRadSec: Float,
        omegaZRadSec: Float,
        dtSec: Float,
        sensitivity: Float = 1.0f
    ): Pair<Float, Float> {
        if (dtSec <= 0f || dtSec > 0.2f) return 0f to 0f
        val deadband = 0.020f // rad/s tremor filter (~1.1 deg/s)

        val cleanYaw = applyDeadband(omegaZRadSec, deadband)
        val cleanPitch = applyDeadband(omegaXRadSec, deadband)
        if (cleanYaw == 0f && cleanPitch == 0f) return 0f to 0f

        val mag = hypot(cleanYaw, cleanPitch)
        // Base 920 px/rad with gentle dynamic boost on brisk wrist turns
        val gain = (920f + min(680f, mag * 260f)) * sensitivity
        val dx = -cleanYaw * gain * dtSec
        val dy = -cleanPitch * gain * dtSec
        return dx to dy
    }

    private fun applyDeadband(value: Float, threshold: Float): Float {
        val a = abs(value)
        if (a <= threshold) return 0f
        return (a - threshold).withSign(value)
    }
}
