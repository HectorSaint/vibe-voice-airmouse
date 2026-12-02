package com.vibecoding.voice

import com.vibecoding.voice.util.VolumeGestureEvent
import com.vibecoding.voice.util.VolumeKeyController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VolumeKeyControllerTest {

    private fun createHarness(
        isRecordingProvider: () -> Boolean = { false }
    ): Triple<TestScope, VolumeKeyController, MutableList<VolumeGestureEvent>> {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val events = mutableListOf<VolumeGestureEvent>()
        val controller = VolumeKeyController(
            scope = scope,
            isRecording = isRecordingProvider,
            onEvent = { events.add(it) }
        )
        return Triple(scope, controller, events)
    }

    @Test
    fun `VolDown single click pre-captures at 0ms, commits toggle talk, and next single click stops at 0ms`() {
        var recording = false
        val (scope, ctrl, events) = createHarness { recording }

        // 1st click: immediate PreparePreCapture at 0ms, then CommitStartTalk after 210ms
        ctrl.onVolumeDownPressed()
        scope.runCurrent()
        assertEquals(listOf(VolumeGestureEvent.PreparePreCapture), events)

        scope.advanceTimeBy(55)
        ctrl.onVolumeDownReleased()
        scope.advanceTimeBy(220)
        scope.runCurrent()
        assertEquals(
            listOf(VolumeGestureEvent.PreparePreCapture, VolumeGestureEvent.CommitStartTalk),
            events
        )
        recording = true

        // 2nd click while recording: stops IMMEDIATELY on press without waiting 210ms!
        ctrl.onVolumeDownPressed()
        scope.runCurrent()
        recording = false
        ctrl.onVolumeDownReleased()
        scope.advanceTimeBy(300)
        scope.runCurrent()
        assertEquals(
            listOf(
                VolumeGestureEvent.PreparePreCapture,
                VolumeGestureEvent.CommitStartTalk,
                VolumeGestureEvent.StopTalk
            ),
            events
        )
    }

    @Test
    fun `VolDown double click aborts local pre-capture and sends Enter cleanly`() {
        val (scope, ctrl, events) = createHarness()

        // Click 1
        ctrl.onVolumeDownPressed()
        scope.advanceTimeBy(45)
        ctrl.onVolumeDownReleased()

        // Click 2 within window
        scope.advanceTimeBy(85)
        ctrl.onVolumeDownPressed()
        scope.advanceTimeBy(45)
        ctrl.onVolumeDownReleased()

        scope.advanceTimeBy(250)
        scope.runCurrent()
        assertEquals(
            listOf(
                VolumeGestureEvent.PreparePreCapture,
                VolumeGestureEvent.AbortPreCaptureAndSendEnter
            ),
            events
        )
    }

    @Test
    fun `While recording, single click VolUp cancels talk immediately`() {
        var recording = true
        val (scope, ctrl, events) = createHarness { recording }

        ctrl.onVolumeUpPressed()
        scope.runCurrent()
        recording = false
        ctrl.onVolumeUpReleased()
        scope.advanceTimeBy(300)
        scope.runCurrent()

        assertEquals(listOf(VolumeGestureEvent.CancelTalk), events)
    }

    @Test
    fun `VolUp single click backspaces, double click deletes line, triple click undoes without stray deletes`() {
        val (scope, ctrl, events) = createHarness()

        // 1. Single click -> Backspace(1)
        ctrl.onVolumeUpPressed()
        scope.advanceTimeBy(50)
        ctrl.onVolumeUpReleased()
        scope.advanceTimeBy(240)
        scope.runCurrent()
        assertEquals(listOf(VolumeGestureEvent.TapFeedback, VolumeGestureEvent.Backspace(1, false, 1)), events)
        events.clear()

        // 2. Double click -> DeleteLine
        repeat(2) {
            ctrl.onVolumeUpPressed()
            scope.advanceTimeBy(45)
            ctrl.onVolumeUpReleased()
            scope.advanceTimeBy(80)
        }
        scope.advanceTimeBy(240)
        scope.runCurrent()
        assertEquals(
            listOf(
                VolumeGestureEvent.TapFeedback,
                VolumeGestureEvent.TapFeedback,
                VolumeGestureEvent.DeleteLine
            ),
            events
        )
        events.clear()

        // 3. Triple click -> Undo ONLY
        repeat(3) {
            ctrl.onVolumeUpPressed()
            scope.advanceTimeBy(45)
            ctrl.onVolumeUpReleased()
            scope.advanceTimeBy(75)
        }
        scope.advanceTimeBy(240)
        scope.runCurrent()
        assertEquals(
            listOf(
                VolumeGestureEvent.TapFeedback,
                VolumeGestureEvent.TapFeedback,
                VolumeGestureEvent.TapFeedback,
                VolumeGestureEvent.Undo
            ),
            events
        )
    }

    @Test
    fun `VolUp hold triggers accelerating continuous backspace repeat`() {
        val (scope, ctrl, events) = createHarness()

        ctrl.onVolumeUpPressed()
        scope.advanceTimeBy(450)
        scope.runCurrent()
        ctrl.onVolumeUpReleased()
        scope.advanceTimeBy(300)
        scope.runCurrent()

        val backspaces = events.filterIsInstance<VolumeGestureEvent.Backspace>()
        assert(backspaces.size >= 3) { "Expected >= 3 repeat backspaces, got ${backspaces.size}" }
        assertEquals(1, backspaces[0].cumulative)
        assertEquals(2, backspaces[1].cumulative)
    }
}
