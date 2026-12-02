package com.vibecoding.voice.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed class VolumeGestureEvent {
    data object TapFeedback : VolumeGestureEvent()
    /** Fired at t=0ms on first Vol- press while idle so local mic starts buffering with zero lost syllables. */
    data object PreparePreCapture : VolumeGestureEvent()
    /** Fired once single-click on Vol- is confirmed (flushes pre-captured audio + starts remote Mac session). */
    data object CommitStartTalk : VolumeGestureEvent()
    /** Fired if 2nd Vol- click arrives within double-click window: discards local pre-capture and sends Enter! */
    data object AbortPreCaptureAndSendEnter : VolumeGestureEvent()
    data object StopTalk : VolumeGestureEvent()
    data object CancelTalk : VolumeGestureEvent()
    data class Backspace(val count: Int, val isRepeat: Boolean, val cumulative: Int) : VolumeGestureEvent()
    data object DeleteLine : VolumeGestureEvent()
    data object Undo : VolumeGestureEvent()
}

/**
 * Effortless Click-to-Toggle + Double-Click-Send two-button hardware rocker controller:
 *
 *  - Vol- Single Click (idle)      -> Starts local mic at 0ms + toggles recording ON (no need to hold!)
 *  - Vol- Single Click (recording) -> Stops recording & commits text immediately at 0ms
 *  - Vol- Double Click (idle)      -> Discards local pre-buffer & sends Enter (⏎)
 *  - Vol+ Single Click (recording) -> Cancels current speech immediately (Escape, nothing typed)
 *  - Vol+ Single Click (idle)      -> Backspace 1 char (⌫) [or ⌥⌫ word delete]
 *  - Vol+ Hold (>=230ms, idle)     -> Accelerating continuous Backspace repeat (⌫×N)
 *  - Vol+ Double Click (idle)      -> Delete current line (⌘⌫ / ⌃U)
 *  - Vol+ Triple Click (idle)      -> Undo (⌘Z) without emitting stray intermediate deletes
 */
class VolumeKeyController(
    private val scope: CoroutineScope,
    private val rttMsProvider: () -> Long = { 60L },
    private val isRecording: () -> Boolean,
    private val onEvent: (VolumeGestureEvent) -> Unit
) {
    companion object {
        const val VOL_UP_HOLD_THRESHOLD_MS = 230L
        const val MULTI_CLICK_WINDOW_MS = 210L
    }

    private var volDownPhysicallyHeld = false
    private var volDownStopConsumed = false
    private var volDownClickCount = 0
    private var volDownPreCaptureArmed = false
    private var volDownResolveJob: Job? = null

    private var volUpPhysicallyHeld = false
    private var volUpHoldTriggered = false
    private var volUpSuppressedByCancel = false
    private var volUpClickCount = 0
    private var volUpHoldJob: Job? = null
    private var volUpClickResolveJob: Job? = null

    fun onVolumeDownPressed() {
        if (volDownPhysicallyHeld) return
        volDownPhysicallyHeld = true

        // If already recording: 1st press stops immediately at 0ms!
        if (isRecording()) {
            volDownResolveJob?.cancel()
            volDownClickCount = 0
            volDownPreCaptureArmed = false
            volDownStopConsumed = true
            onEvent(VolumeGestureEvent.StopTalk)
            return
        }

        volDownStopConsumed = false
        volDownResolveJob?.cancel()

        // On first press from idle, immediately warm up local AudioRecord pre-buffer at t=0ms!
        if (volDownClickCount == 0 && !volDownPreCaptureArmed) {
            volDownPreCaptureArmed = true
            onEvent(VolumeGestureEvent.PreparePreCapture)
        }
    }

    fun onVolumeDownReleased() {
        if (!volDownPhysicallyHeld) return
        volDownPhysicallyHeld = false

        if (volDownStopConsumed) {
            volDownStopConsumed = false
            return
        }

        volDownClickCount += 1
        val countSnapshot = volDownClickCount
        volDownResolveJob?.cancel()

        // If user already clicked twice, resolve Double-Click = Send Enter immediately on 2nd release!
        if (countSnapshot >= 2) {
            volDownClickCount = 0
            volDownPreCaptureArmed = false
            onEvent(VolumeGestureEvent.AbortPreCaptureAndSendEnter)
            return
        }

        volDownResolveJob = scope.launch {
            delay(MULTI_CLICK_WINDOW_MS)
            if (!isActive) return@launch
            volDownClickCount = 0
            volDownPreCaptureArmed = false
            onEvent(VolumeGestureEvent.CommitStartTalk)
        }
    }

    fun onVolumeUpPressed() {
        if (volUpPhysicallyHeld) return
        volUpPhysicallyHeld = true
        volUpHoldTriggered = false
        volUpSuppressedByCancel = false
        volUpClickResolveJob?.cancel()

        // If currently recording (or pre-capturing): Vol+ immediately aborts speech!
        if (isRecording() || volDownPreCaptureArmed) {
            volDownResolveJob?.cancel()
            volDownClickCount = 0
            volDownPreCaptureArmed = false
            volUpSuppressedByCancel = true
            volUpClickCount = 0
            onEvent(VolumeGestureEvent.CancelTalk)
            return
        }

        onEvent(VolumeGestureEvent.TapFeedback)

        volUpHoldJob?.cancel()
        volUpHoldJob = scope.launch {
            delay(VOL_UP_HOLD_THRESHOLD_MS)
            if (!isActive || !volUpPhysicallyHeld || volUpSuppressedByCancel) return@launch
            volUpHoldTriggered = true
            volUpClickCount = 0

            var step = 1
            onEvent(VolumeGestureEvent.Backspace(count = 1, isRepeat = false, cumulative = 1))
            while (isActive && volUpPhysicallyHeld) {
                val interval = when {
                    step < 10 -> 65L
                    step < 22 -> 48L
                    else -> 40L
                }
                delay(interval)
                if (!isActive || !volUpPhysicallyHeld) break
                step += 1
                val rtt = rttMsProvider()
                val batch = when {
                    step >= 24 -> 3
                    step >= 12 || rtt > 220L -> 2
                    else -> 1
                }
                onEvent(VolumeGestureEvent.Backspace(count = batch, isRepeat = true, cumulative = step))
            }
        }
    }

    fun onVolumeUpReleased() {
        if (!volUpPhysicallyHeld) return
        volUpPhysicallyHeld = false
        volUpHoldJob?.cancel()

        if (volUpSuppressedByCancel) {
            volUpSuppressedByCancel = false
            volUpHoldTriggered = false
            volUpClickCount = 0
            return
        }

        if (volUpHoldTriggered) {
            volUpHoldTriggered = false
            return
        }

        volUpClickCount += 1
        val countSnapshot = volUpClickCount
        volUpClickResolveJob?.cancel()
        volUpClickResolveJob = scope.launch {
            delay(MULTI_CLICK_WINDOW_MS)
            if (!isActive) return@launch
            volUpClickCount = 0
            when {
                countSnapshot >= 3 -> onEvent(VolumeGestureEvent.Undo)
                countSnapshot == 2 -> onEvent(VolumeGestureEvent.DeleteLine)
                countSnapshot == 1 -> onEvent(VolumeGestureEvent.Backspace(count = 1, isRepeat = false, cumulative = 1))
            }
        }
    }

    fun reset() {
        volDownPhysicallyHeld = false
        volDownStopConsumed = false
        volDownClickCount = 0
        volDownPreCaptureArmed = false
        volDownResolveJob?.cancel()

        volUpPhysicallyHeld = false
        volUpHoldTriggered = false
        volUpSuppressedByCancel = false
        volUpClickCount = 0
        volUpHoldJob?.cancel()
        volUpClickResolveJob?.cancel()
    }
}
