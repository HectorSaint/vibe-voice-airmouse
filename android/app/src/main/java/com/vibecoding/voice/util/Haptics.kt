package com.vibecoding.voice.util

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

class Haptics(context: Context) {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vm?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    fun talkStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            playPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f)
        } else {
            playPredefined(VibrationEffect.EFFECT_CLICK)
        }
    }

    fun talkStop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            playPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.7f)
        } else {
            playPredefined(VibrationEffect.EFFECT_TICK)
        }
    }

    fun keyTap() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            playPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.65f)
        } else {
            playPredefined(VibrationEffect.EFFECT_TICK)
        }
    }

    fun keyRepeatTick() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            playPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.45f)
        } else {
            playPredefined(VibrationEffect.EFFECT_TICK)
        }
    }

    fun heavyAction() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            playPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.9f)
        } else {
            playPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
        }
    }

    fun confirmSend() {
        playPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
    }

    private fun playPrimitive(primitiveId: Int, scale: Float) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                v.areAllPrimitivesSupported(primitiveId)
            ) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(primitiveId, scale)
                    .compose()
                v.vibrate(effect)
                return
            }
        } catch (_: Exception) {}
        playPredefined(VibrationEffect.EFFECT_TICK)
    }

    private fun playPredefined(effectId: Int) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        try {
            v.vibrate(VibrationEffect.createPredefined(effectId))
        } catch (_: Exception) {}
    }
}
