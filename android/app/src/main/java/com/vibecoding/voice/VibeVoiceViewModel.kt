package com.vibecoding.voice

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.vibecoding.voice.audio.NativeAudioStreamer
import com.vibecoding.voice.model.CenterDeckMode
import com.vibecoding.voice.model.ConnectionState
import com.vibecoding.voice.model.KeyAction
import com.vibecoding.voice.model.MacTarget
import com.vibecoding.voice.model.MouseButtonAction
import com.vibecoding.voice.model.ParsedPairingInput
import com.vibecoding.voice.model.TalkMode
import com.vibecoding.voice.net.StatusOutcome
import com.vibecoding.voice.net.VibeBridgeClient
import com.vibecoding.voice.util.GyroAirMouseController
import com.vibecoding.voice.util.Haptics
import com.vibecoding.voice.util.SecurePrefs
import com.vibecoding.voice.util.VolumeGestureEvent
import com.vibecoding.voice.util.VolumeKeyController
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class VibeUiState(
    val targets: List<MacTarget> = MacTarget.DEFAULTS,
    val currentTargetUrl: String = MacTarget.DEFAULTS.first().url,
    val hasToken: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.UNPAIRED,
    val connectedDeviceName: String = "MacBook Pro",
    val audioDeviceName: String = "",
    val accessibilityTrusted: Boolean = true,
    val wsReady: Boolean = false,
    val udpFastPath: Boolean = false,
    val rttMs: Long? = null,
    val talkMode: TalkMode = TalkMode.TAP,
    val deckMode: CenterDeckMode = CenterDeckMode.TOUCHPAD,
    val gyroAvailable: Boolean = true,
    val gyroTiltX: Float = 0f,
    val gyroTiltY: Float = 0f,
    val keepScreenAwake: Boolean = true,
    val volumeKeyPtt: Boolean = true,
    val volUpSingleDeleteWord: Boolean = false,
    val terminalMode: Boolean = false,
    val recording: Boolean = false,
    val startingRecording: Boolean = false,
    val stoppingRecording: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val voiceLevel: Float = 0f,
    val waveformHistory: List<Float> = List(28) { 0.05f },
    val bannerMessage: String? = null,
    val toastFeedback: String? = null,
    val showSettingsSheet: Boolean = false
)

class VibeVoiceViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = SecurePrefs(app)
    val haptics = Haptics(app)
    private val audioStreamer = NativeAudioStreamer()
    @Volatile private var lastGyroUiUpdateMs = 0L
    private val gyroController = GyroAirMouseController(app) { dx, dy, tx, ty ->
        if (dx != 0f || dy != 0f) {
            client.sendMouseMove(dx, dy)
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastGyroUiUpdateMs >= 32L) {
            lastGyroUiUpdateMs = now
            _uiState.update { it.copy(gyroTiltX = tx, gyroTiltY = ty) }
        }
    }

    private val client: VibeBridgeClient = VibeBridgeClient(
        onWsStateChanged = { ready, wsRtt ->
            updateTransportTelemetry(ready, wsRtt)
        },
        onRemoteSessionError = { sid, msg ->
            if (sid.isEmpty() || sid == activeSessionId) {
                stopLocalAudioCaptureOnly()
                _uiState.update { it.copy(bannerMessage = msg) }
            }
        }
    )

    private val _uiState = MutableStateFlow(VibeUiState())
    val uiState: StateFlow<VibeUiState> = _uiState.asStateFlow()

    private var statusPollJob: Job? = null
    private var recordingTimerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var toastClearJob: Job? = null
    private var httpFlushJob: Job? = null

    @Volatile private var activeSessionId: String? = null
    private var recStartedAtMs: Long = 0L

    // Local t=0ms pre-capture buffer for zero-syllable-loss single-click vs double-click disambiguation
    private val preCaptureLock = Any()
    private val preCaptureFrames = ArrayDeque<ByteArray>()
    @Volatile private var localPreCapturing = false
    @Volatile private var streamingCommitted = false

    val volumeController = VolumeKeyController(
        scope = viewModelScope,
        rttMsProvider = { _uiState.value.rttMs ?: 60L },
        isRecording = { _uiState.value.recording || _uiState.value.startingRecording },
        onEvent = ::handleVolumeGesture
    )

    init {
        reloadFromPrefsAndConnect()
    }

    private fun updateTransportTelemetry(ready: Boolean, wsRtt: Long?) {
        val fast = client.isUdpFastPath
        _uiState.update { st ->
            st.copy(
                wsReady = ready,
                udpFastPath = fast,
                rttMs = wsRtt ?: st.rttMs
            )
        }
    }

    private fun handleVolumeGesture(ev: VolumeGestureEvent) {
        when (ev) {
            VolumeGestureEvent.TapFeedback -> haptics.keyTap()
            VolumeGestureEvent.PreparePreCapture -> beginLocalPreCaptureAtZeroMs()
            VolumeGestureEvent.CommitStartTalk -> startRecording()
            VolumeGestureEvent.AbortPreCaptureAndSendEnter -> {
                abortLocalPreCaptureQuietly()
                triggerEditAction(KeyAction.ENTER, 1, false, 1)
            }
            VolumeGestureEvent.StopTalk -> stopRecording()
            VolumeGestureEvent.CancelTalk -> cancelOrEscape()
            is VolumeGestureEvent.Backspace -> {
                if (!ev.isRepeat && ev.cumulative == 1 && _uiState.value.volUpSingleDeleteWord) {
                    triggerEditAction(KeyAction.DELETE_WORD, 1, false, 1)
                } else {
                    triggerEditAction(KeyAction.BACKSPACE, ev.count, ev.isRepeat, ev.cumulative)
                }
            }
            VolumeGestureEvent.DeleteLine -> {
                haptics.heavyAction()
                triggerEditAction(KeyAction.DELETE_LINE, 1, false, 1)
            }
            VolumeGestureEvent.Undo -> {
                haptics.confirmSend()
                triggerEditAction(KeyAction.UNDO, 1, false, 1)
            }
        }
    }

    fun reloadFromPrefsAndConnect() {
        prefs.loadSavedHostHints()
        prefs.importPendingPairFileIfPresent()
        val token = prefs.getAuthToken()
        val targets = prefs.getSavedTargets()
        val targetUrl = prefs.getCurrentTargetUrl()

        _uiState.update { st ->
            st.copy(
                targets = targets,
                currentTargetUrl = targetUrl,
                hasToken = token.length >= 32,
                talkMode = prefs.getTalkMode(),
                deckMode = prefs.getDeckMode(),
                gyroAvailable = gyroController.isHardwareAvailable,
                keepScreenAwake = prefs.getKeepScreenAwake(),
                volumeKeyPtt = prefs.getVolumeKeyPtt(),
                volUpSingleDeleteWord = prefs.getVolUpSingleDeleteWord(),
                terminalMode = prefs.getTerminalMode(),
                connectionState = if (token.length >= 32) ConnectionState.CONNECTING else ConnectionState.UNPAIRED,
                bannerMessage = if (token.length >= 32) null else "首次使用请点右上角 ⚙ 粘贴访问密钥或配对链接"
            )
        }

        client.configure(targetUrl, token)
        restartStatusPolling()
    }

    private fun restartStatusPolling() {
        statusPollJob?.cancel()
        val token = prefs.getAuthToken()
        if (token.length < 32) return

        statusPollJob = viewModelScope.launch {
            while (isActive) {
                pollServerOnce()
                val interval = when {
                    _uiState.value.recording -> 8000L
                    _uiState.value.connectionState == ConnectionState.CONNECTED -> 4500L
                    else -> 2800L
                }
                delay(interval)
            }
        }
    }

    private suspend fun pollServerOnce() {
        when (val res = client.fetchStatus()) {
            is StatusOutcome.Success -> {
                val s = res.status
                client.ensureWebSocket(activeSessionId)
                val updatedTargets = if (s.targets.isNotEmpty()) {
                    prefs.saveTargets(s.targets)
                    s.targets
                } else {
                    _uiState.value.targets
                }
                val warnMsg = if (!s.accessibilityTrusted) {
                    "请在 ${s.deviceName}「系统设置 → 隐私与安全性 → 辅助功能」勾选 VibeVoiceBridge 并重启服务"
                } else null

                _uiState.update { st ->
                    st.copy(
                        connectionState = ConnectionState.CONNECTED,
                        connectedDeviceName = s.deviceName.ifBlank { "Mac" },
                        audioDeviceName = s.audioDevice,
                        accessibilityTrusted = s.accessibilityTrusted,
                        rttMs = if (client.isUdpFastPath && st.rttMs != null) minOf(s.rttMs, st.rttMs) else s.rttMs,
                        wsReady = client.isWsReady,
                        udpFastPath = client.isUdpFastPath,
                        targets = updatedTargets,
                        bannerMessage = warnMsg
                    )
                }
            }
            StatusOutcome.Unauthorized -> {
                client.closeWebSocket()
                client.clearFastPointerTarget()
                _uiState.update { st ->
                    st.copy(
                        connectionState = ConnectionState.AUTH_ERROR,
                        wsReady = false,
                        udpFastPath = false,
                        bannerMessage = "访问密钥无效 (401)，请点右上角 ⚙ 重新粘贴密钥"
                    )
                }
            }
            StatusOutcome.ForbiddenIp -> {
                client.closeWebSocket()
                client.clearFastPointerTarget()
                _uiState.update { st ->
                    st.copy(
                        connectionState = ConnectionState.FORBIDDEN_IP,
                        wsReady = false,
                        udpFastPath = false,
                        bannerMessage = "当前设备 IP 未在服务端白名单中，请确认手机已开启 Tailscale"
                    )
                }
            }
            is StatusOutcome.NetworkError -> {
                client.closeWebSocket()
                client.clearFastPointerTarget()
                if (_uiState.value.recording || localPreCapturing) {
                    stopLocalAudioCaptureOnly()
                }
                _uiState.update { st ->
                    st.copy(
                        connectionState = ConnectionState.OFFLINE,
                        wsReady = false,
                        udpFastPath = false,
                        bannerMessage = "无法连接目标 Mac，正在自动重连（请确认 Tailscale 在线）"
                    )
                }
            }
        }
    }

    fun selectTarget(target: MacTarget) {
        if (target.url == _uiState.value.currentTargetUrl) return
        haptics.keyTap()
        viewModelScope.launch {
            if (_uiState.value.recording || localPreCapturing) {
                cancelRecordingInternal(onlyIfRecording = true)
            }
            prefs.setCurrentTargetUrl(target.url)
            val token = prefs.getAuthToken()
            client.configure(target.url, token)
            _uiState.update { st ->
                st.copy(
                    currentTargetUrl = target.url,
                    connectedDeviceName = target.name,
                    connectionState = if (token.length >= 32) ConnectionState.CONNECTING else ConnectionState.UNPAIRED,
                    wsReady = false,
                    udpFastPath = false,
                    rttMs = null,
                    bannerMessage = null
                )
            }
            restartStatusPolling()
        }
    }

    fun setTalkMode(mode: TalkMode) {
        if (_uiState.value.recording || _uiState.value.talkMode == mode) return
        haptics.keyTap()
        prefs.setTalkMode(mode)
        _uiState.update { it.copy(talkMode = mode) }
    }

    fun setDeckMode(mode: CenterDeckMode) {
        if (_uiState.value.deckMode == mode) return
        haptics.keyTap()
        if (mode != CenterDeckMode.AIR_MOUSE) {
            gyroController.setActive(false)
        }
        prefs.setDeckMode(mode)
        _uiState.update { it.copy(deckMode = mode) }
    }

    fun setGyroClutchActive(active: Boolean) {
        if (_uiState.value.connectionState != ConnectionState.CONNECTED) {
            gyroController.setActive(false)
            return
        }
        gyroController.setActive(active)
    }

    fun sendPointerMove(dx: Float, dy: Float) {
        if (_uiState.value.connectionState != ConnectionState.CONNECTED) return
        client.sendMouseMove(dx, dy)
    }

    fun sendPointerScroll(dx: Int, dy: Int) {
        if (_uiState.value.connectionState != ConnectionState.CONNECTED) return
        client.sendMouseScroll(dx, dy)
    }

    fun sendPointerButton(btn: MouseButtonAction) {
        if (_uiState.value.connectionState != ConnectionState.CONNECTED) return
        client.sendMouseButton(btn)
    }

    fun toggleKeepScreenAwake() {
        val next = !_uiState.value.keepScreenAwake
        haptics.keyTap()
        prefs.setKeepScreenAwake(next)
        _uiState.update { it.copy(keepScreenAwake = next) }
        showFeedback(if (next) "已开启屏幕常亮" else "已关闭屏幕常亮")
    }

    fun toggleVolumeKeyPtt() {
        val next = !_uiState.value.volumeKeyPtt
        if (!next) volumeController.reset()
        haptics.keyTap()
        prefs.setVolumeKeyPtt(next)
        _uiState.update { it.copy(volumeKeyPtt = next) }
        showFeedback(if (next) "已启用双音量键盲操" else "已关闭音量键接管")
    }

    fun setVolUpSingleDeleteWord(enabled: Boolean) {
        haptics.keyTap()
        prefs.setVolUpSingleDeleteWord(enabled)
        _uiState.update { it.copy(volUpSingleDeleteWord = enabled) }
        showFeedback(if (enabled) "音量+ 单击改为删词 (⌥⌫)" else "音量+ 单击改为退格 (⌫)")
    }

    fun setTerminalMode(enabled: Boolean) {
        haptics.keyTap()
        prefs.setTerminalMode(enabled)
        _uiState.update { it.copy(terminalMode = enabled) }
        showFeedback(if (enabled) "已开启终端快捷键 (⌃W / ⌃U)" else "已切回标准快捷键 (⌥⌫ / ⌘⌫)")
    }

    fun setShowSettings(show: Boolean) {
        _uiState.update { it.copy(showSettingsSheet = show) }
    }

    fun savePairingAndTargets(rawTokenOrUrl: String, proUrl: String, airUrl: String): Boolean {
        val updatedTargets = listOf(
            MacTarget("pro", "MacBook Pro", proUrl.trim().trimEnd('/').ifEmpty { MacTarget.DEFAULTS[0].url }),
            MacTarget("air", "MacBook Air", airUrl.trim().trimEnd('/').ifEmpty { MacTarget.DEFAULTS[1].url })
        )
        prefs.saveTargets(updatedTargets)

        if (rawTokenOrUrl.isNotBlank()) {
            val parsed = ParsedPairingInput.parse(rawTokenOrUrl) ?: return false
            prefs.setAuthToken(parsed.token)
            if (!parsed.targetUrl.isNullOrBlank()) {
                prefs.setCurrentTargetUrl(parsed.targetUrl)
            }
        } else if (prefs.getAuthToken().length < 32) {
            return false
        }

        haptics.confirmSend()
        _uiState.update { it.copy(showSettingsSheet = false) }
        reloadFromPrefsAndConnect()
        showFeedback("配对配置已保存")
        return true
    }

    /**
     * Opens local AudioRecord immediately at t=0ms into an in-memory pre-roll buffer without
     * sending any network command yet, so:
     *  - Single-click Vol- captures the very first syllable spoken at t=0ms!
     *  - Double-click Vol- cleanly discards the buffer and sends Enter without blinking Chatterfly!
     */
    private fun beginLocalPreCaptureAtZeroMs() {
        val st = _uiState.value
        if (st.recording || st.startingRecording || st.stoppingRecording || localPreCapturing) return
        if (st.connectionState != ConnectionState.CONNECTED || !st.accessibilityTrusted) return

        synchronized(preCaptureLock) {
            preCaptureFrames.clear()
            localPreCapturing = true
            streamingCommitted = false
        }
        haptics.talkStart()
        ensureHardwareMicRunning()
    }

    private fun abortLocalPreCaptureQuietly() {
        synchronized(preCaptureLock) {
            localPreCapturing = false
            streamingCommitted = false
            preCaptureFrames.clear()
        }
        audioStreamer.stop()
        _uiState.update {
            it.copy(
                voiceLevel = 0f,
                waveformHistory = List(28) { 0.05f }
            )
        }
    }

    private fun ensureHardwareMicRunning(): Result<Unit> {
        return audioStreamer.start { pcmBytes, level ->
            var pushDirectly = false
            var currentSid: String? = null
            synchronized(preCaptureLock) {
                if (streamingCommitted) {
                    pushDirectly = true
                    currentSid = activeSessionId
                } else if (localPreCapturing) {
                    // Cap local pre-roll at ~4s (64 frames * 2048B = 128KB)
                    if (preCaptureFrames.size >= 64) {
                        preCaptureFrames.removeFirst()
                    }
                    preCaptureFrames.addLast(pcmBytes)
                } else {
                    return@start
                }
            }

            if (pushDirectly && currentSid != null) {
                val viaWs = client.pushPcmFrame(pcmBytes)
                if (!viaWs && httpFlushJob?.isActive != true) {
                    val sidSnap = currentSid!!
                    httpFlushJob = viewModelScope.launch {
                        client.flushPendingHttpAudio(sidSnap)
                    }
                }
            }

            if (pushDirectly || localPreCapturing) {
                _uiState.update { cur ->
                    val nextWave = (cur.waveformHistory.drop(1) + level.coerceIn(0.05f, 1f))
                    cur.copy(
                        voiceLevel = level,
                        waveformHistory = nextWave
                    )
                }
            }
        }
    }

    /**
     * Zero-wait recording start:
     * 1. Turns on local AudioRecord immediately at t=0ms (if not already pre-capturing from Vol-).
     * 2. Updates UI to "正在聆听" immediately at t=0ms (no blocking on HTTP RTT!).
     * 3. Fires WebSocket `start` + flushes pre-captured frames right behind it into Mac's preRoll queue.
     */
    fun startRecording() {
        val st = _uiState.value
        if (st.recording || st.startingRecording) return
        if (st.connectionState != ConnectionState.CONNECTED || !st.accessibilityTrusted) {
            abortLocalPreCaptureQuietly()
            return
        }

        val wasAlreadyPreCapturing = localPreCapturing
        if (!wasAlreadyPreCapturing) {
            synchronized(preCaptureLock) {
                preCaptureFrames.clear()
                localPreCapturing = true
                streamingCommitted = false
            }
            haptics.talkStart()
            val micRes = ensureHardwareMicRunning()
            if (micRes.isFailure) {
                abortLocalPreCaptureQuietly()
                _uiState.update {
                    it.copy(bannerMessage = micRes.exceptionOrNull()?.message ?: "无法启动手机麦克风")
                }
                return
            }
        }

        val sid = "${System.currentTimeMillis()}-${(100000..999999).random()}"
        activeSessionId = sid
        recStartedAtMs = System.currentTimeMillis()

        // Flip UI immediately at t=0ms so user sees instant "正在聆听" and can speak right away!
        _uiState.update {
            it.copy(
                startingRecording = false,
                stoppingRecording = false,
                recording = true,
                recordingElapsedMs = 0L,
                bannerMessage = null
            )
        }

        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            while (isActive && _uiState.value.recording) {
                _uiState.update {
                    it.copy(recordingElapsedMs = System.currentTimeMillis() - recStartedAtMs)
                }
                delay(80)
            }
        }

        viewModelScope.launch {
            val startRes = client.startSession(sid)
            if (activeSessionId != sid) return@launch // Stopped or cancelled in the meantime

            if (!startRes.ok) {
                stopLocalAudioCaptureOnly()
                _uiState.update {
                    it.copy(bannerMessage = startRes.message ?: "启动远端语音失败，请检查 Mac 状态")
                }
                return@launch
            }

            // Flush all t=0ms pre-captured PCM frames in order, then switch to live direct streaming
            val drained: List<ByteArray>
            synchronized(preCaptureLock) {
                drained = preCaptureFrames.toList()
                preCaptureFrames.clear()
                localPreCapturing = false
                streamingCommitted = true
            }
            var needHttpFlush = false
            for (frame in drained) {
                if (!client.pushPcmFrame(frame)) {
                    needHttpFlush = true
                }
            }
            if (needHttpFlush && httpFlushJob?.isActive != true) {
                httpFlushJob = viewModelScope.launch {
                    client.flushPendingHttpAudio(sid)
                }
            }

            heartbeatJob?.cancel()
            heartbeatJob = viewModelScope.launch {
                while (isActive && _uiState.value.recording && activeSessionId == sid) {
                    delay(2400)
                    if (!client.sendWsHeartbeat()) {
                        client.sendHeartbeatHttp(sid)
                    }
                }
            }
        }
    }

    fun stopRecording() {
        if (!_uiState.value.recording && !_uiState.value.startingRecording) return
        val sid = activeSessionId
        haptics.talkStop()

        // If user spoke a very short burst (<300ms) while startSession was still in flight,
        // flush any remaining preCaptureFrames before stopping!
        val leftover: List<ByteArray>
        synchronized(preCaptureLock) {
            leftover = preCaptureFrames.toList()
            preCaptureFrames.clear()
            localPreCapturing = false
            streamingCommitted = false
        }
        stopLocalAudioCaptureOnly()
        _uiState.update { it.copy(stoppingRecording = true) }

        viewModelScope.launch {
            if (sid != null) {
                for (f in leftover) client.pushPcmFrame(f)
                client.stopSession(sid)
            }
            _uiState.update { it.copy(stoppingRecording = false) }
            showFeedback("已上屏")
        }
    }

    fun cancelOrEscape() {
        val wasRec = _uiState.value.recording || _uiState.value.startingRecording || localPreCapturing
        haptics.heavyAction()
        viewModelScope.launch {
            cancelRecordingInternal(onlyIfRecording = false)
            showFeedback(if (wasRec) "✕ 已取消本次语音" else "已发送 Esc")
        }
    }

    fun onAppBackgrounded() {
        volumeController.reset()
        gyroController.setActive(false)
        if (_uiState.value.recording || _uiState.value.startingRecording || localPreCapturing) {
            val sid = activeSessionId
            stopLocalAudioCaptureOnly()
            if (sid != null) {
                viewModelScope.launch {
                    client.cancelSession(sid, onlyIfRecording = true)
                }
            }
        }
    }

    private suspend fun cancelRecordingInternal(onlyIfRecording: Boolean) {
        val sid = activeSessionId
        stopLocalAudioCaptureOnly()
        client.cancelSession(sid, onlyIfRecording = onlyIfRecording)
    }

    private fun stopLocalAudioCaptureOnly() {
        synchronized(preCaptureLock) {
            localPreCapturing = false
            streamingCommitted = false
            preCaptureFrames.clear()
        }
        activeSessionId = null
        recordingTimerJob?.cancel()
        heartbeatJob?.cancel()
        audioStreamer.stop()
        _uiState.update {
            it.copy(
                recording = false,
                startingRecording = false,
                voiceLevel = 0f,
                waveformHistory = List(28) { 0.05f }
            )
        }
    }

    fun triggerEditAction(
        rawAction: KeyAction,
        count: Int = 1,
        isRepeat: Boolean = false,
        cumulativeCount: Int = count
    ) {
        val st = _uiState.value
        if (st.connectionState != ConnectionState.CONNECTED || st.recording) return

        val resolved = rawAction.resolveForTerminalMode(st.terminalMode)
        when {
            resolved == KeyAction.ENTER -> haptics.confirmSend()
            resolved == KeyAction.CLEAR_ALL -> haptics.heavyAction()
            isRepeat -> haptics.keyRepeatTick()
            else -> haptics.keyTap()
        }

        val feedbackText = when (resolved) {
            KeyAction.BACKSPACE -> if (cumulativeCount > 1) "⌫ 连删 ×$cumulativeCount" else "⌫ 退格"
            KeyAction.DELETE_WORD -> if (cumulativeCount > 1) "⌥⌫ 删词 ×$cumulativeCount" else "⌥⌫ 已删词"
            KeyAction.CTRL_W -> if (cumulativeCount > 1) "⌃W 删词 ×$cumulativeCount" else "⌃W 已删词"
            KeyAction.DELETE_LINE -> "⌘⌫ 已删当前行"
            KeyAction.CTRL_U -> "⌃U 已清当前行"
            KeyAction.CLEAR_ALL -> "⌘A⌫ 已清空输入框"
            KeyAction.UNDO -> "⌘Z 已撤销"
            KeyAction.ENTER -> "⏎ 已确认发送"
            else -> resolved.label
        }
        showFeedback(feedbackText)

        viewModelScope.launch {
            val res = client.sendKeyAction(resolved, count)
            if (!res.ok && res.message != null) {
                _uiState.update { it.copy(bannerMessage = res.message) }
            }
        }
    }

    private fun showFeedback(msg: String) {
        toastClearJob?.cancel()
        _uiState.update { it.copy(toastFeedback = msg) }
        toastClearJob = viewModelScope.launch {
            delay(1300)
            _uiState.update { it.copy(toastFeedback = null) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        gyroController.setActive(false)
        audioStreamer.stop()
        client.shutdown()
    }
}
