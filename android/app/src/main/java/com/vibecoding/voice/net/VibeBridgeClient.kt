package com.vibecoding.voice.net

import com.vibecoding.voice.audio.NativeAudioStreamer
import com.vibecoding.voice.model.KeyAction
import com.vibecoding.voice.model.MacTarget
import com.vibecoding.voice.model.MouseButtonAction
import com.vibecoding.voice.model.ServerStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory

sealed class StatusOutcome {
    data class Success(val status: ServerStatus) : StatusOutcome()
    data object Unauthorized : StatusOutcome()
    data object ForbiddenIp : StatusOutcome()
    data class NetworkError(val message: String) : StatusOutcome()
}

data class ApiCallResult(
    val ok: Boolean,
    val statusCode: Int = 200,
    val message: String? = null
)

private object TcpNoDelaySocketFactory : SocketFactory() {
    private val delegate: SocketFactory = getDefault()

    private fun tune(socket: Socket): Socket = socket.apply {
        try { tcpNoDelay = true } catch (_: Exception) {}
        try { trafficClass = 0x10 } catch (_: Exception) {} // IPTOS_LOWDELAY
    }

    override fun createSocket(): Socket = tune(delegate.createSocket())
    override fun createSocket(host: String?, port: Int): Socket = tune(delegate.createSocket(host, port))
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        tune(delegate.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress?, port: Int): Socket = tune(delegate.createSocket(host, port))
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        tune(delegate.createSocket(address, port, localAddress, localPort))
}

class VibeBridgeClient(
    clientOverride: OkHttpClient? = null,
    private val onWsStateChanged: (ready: Boolean, rttMs: Long?) -> Unit = { _, _ -> },
    private val onRemoteSessionError: (sessionId: String, message: String) -> Unit = { _, _ -> }
) {
    private val http: OkHttpClient = clientOverride ?: OkHttpClient.Builder()
        .socketFactory(TcpNoDelaySocketFactory)
        .dns(TailnetSmartDns)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .writeTimeout(7, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val udpPointer = UdpPointerChannel(
        wsFallbackMove = ::sendWsMouseMoveRaw,
        wsFallbackScroll = ::sendWsMouseScrollRaw,
        wsFallbackButton = ::sendWsMouseButtonRaw,
        onUdpRttUpdated = { udpRtt ->
            val effectiveRtt = if (udpRtt > 0L) {
                lastWsRttMs.set(udpRtt)
                udpRtt
            } else {
                lastWsRttMs.get().takeIf { it >= 0L }
            }
            onWsStateChanged(wsReady.get(), effectiveRtt)
        }
    )

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val pcmMedia = "application/octet-stream".toMediaType()

    @Volatile private var currentBaseUrl: String = ""
    @Volatile private var currentToken: String = ""
    @Volatile private var activeWs: WebSocket? = null
    @Volatile private var activeWsUrl: String = ""
    private val wsReady = AtomicBoolean(false)
    private val wsSupportsSession = AtomicBoolean(false)
    private val lastWsRttMs = AtomicLong(-1L)
    private val keySeq = AtomicLong(0L)

    // Coalescing HTTP fallback buffer when WS is still connecting/reconnecting
    private val httpFallbackLock = Any()
    private val httpFallbackBuffer = ByteArrayOutputStream()
    private val httpFlushMutex = Mutex()
    private val maxPendingHttpBytes = 256 * 1024

    val isWsReady: Boolean get() = wsReady.get()
    val isUdpFastPath: Boolean get() = udpPointer.isUdpVerified

    fun configure(baseUrl: String, token: String) {
        val cleanUrl = baseUrl.trim().trimEnd('/')
        val cleanToken = token.trim()
        val changed = cleanUrl != currentBaseUrl || cleanToken != currentToken
        currentBaseUrl = cleanUrl
        currentToken = cleanToken
        if (changed) {
            closeWebSocket()
            udpPointer.clearTarget()
        }
    }

    fun ensureWebSocket(activeSessionId: String? = null) {
        val base = currentBaseUrl
        val token = currentToken
        if (base.isEmpty() || token.length < 32) return

        val wsUrl = toWsUrl(base)
        synchronized(this) {
            if (activeWs != null && activeWsUrl == wsUrl) return
            closeWebSocket()
            activeWsUrl = wsUrl

            val req = Request.Builder()
                .url(wsUrl)
                .build()

            val socketRef = arrayOfNulls<WebSocket>(1)
            val ws = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (activeWs !== webSocket) return
                    val authPayload = JSONObject()
                        .put("type", "auth")
                        .put("token", token)
                        .put("sessionId", activeSessionId ?: "")
                        .put("sampleRate", NativeAudioStreamer.SAMPLE_RATE)
                        .toString()
                    webSocket.send(authPayload)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (activeWs !== webSocket) return
                    try {
                        val msg = JSONObject(text)
                        when (msg.optString("type")) {
                            "ready" -> {
                                wsReady.set(true)
                                val rtt = lastWsRttMs.get().takeIf { it >= 0L }
                                onWsStateChanged(true, rtt)
                            }
                            "pong" -> {
                                val sentTs = msg.optLong("ts", 0L)
                                if (sentTs > 0L) {
                                    val rtt = (System.currentTimeMillis() - sentTs).coerceAtLeast(1L)
                                    lastWsRttMs.set(rtt)
                                    onWsStateChanged(wsReady.get(), rtt)
                                }
                            }
                            "started" -> {
                                if (!msg.optBoolean("ok", true)) {
                                    val sid = msg.optString("sessionId", "")
                                    val err = msg.optString("message", "远端启动语音失败")
                                    onRemoteSessionError(sid, err)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    handleDisconnect(webSocket)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    handleDisconnect(webSocket)
                }

                private fun handleDisconnect(webSocket: WebSocket) {
                    synchronized(this@VibeBridgeClient) {
                        if (activeWs === webSocket) {
                            activeWs = null
                            activeWsUrl = ""
                            wsReady.set(false)
                            onWsStateChanged(false, null)
                        }
                    }
                }
            })
            socketRef[0] = ws
            activeWs = ws
        }
    }

    fun closeWebSocket() {
        synchronized(this) {
            val old = activeWs
            activeWs = null
            activeWsUrl = ""
            wsReady.set(false)
            if (old != null) {
                try { old.close(1000, "switch") } catch (_: Exception) {}
            }
        }
    }

    fun sendWsHeartbeat(): Boolean {
        val ws = activeWs
        if (ws != null && wsReady.get()) {
            val msg = JSONObject()
                .put("type", "ping")
                .put("ts", System.currentTimeMillis())
                .toString()
            if (ws.send(msg)) return true
        }
        return false
    }

    suspend fun fetchStatus(): StatusOutcome = withContext(Dispatchers.IO) {
        val base = currentBaseUrl
        val token = currentToken
        if (base.isEmpty() || token.isEmpty()) return@withContext StatusOutcome.Unauthorized

        val req = Request.Builder()
            .url("$base/api/status")
            .header("Authorization", "Bearer $token")
            .get()
            .build()

        val t0 = System.nanoTime()
        try {
            http.newCall(req).execute().use { res ->
                val rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                when (res.code) {
                    401 -> return@withContext StatusOutcome.Unauthorized
                    403 -> return@withContext StatusOutcome.ForbiddenIp
                }
                if (!res.isSuccessful) {
                    return@withContext StatusOutcome.NetworkError("HTTP ${res.code}")
                }
                val body = res.body?.string() ?: "{}"
                val obj = JSONObject(body)
                val caps = mutableSetOf<String>()
                val capArr = obj.optJSONArray("capabilities")
                if (capArr != null) {
                    for (i in 0 until capArr.length()) {
                        caps.add(capArr.optString(i))
                    }
                }
                val targets = mutableListOf<MacTarget>()
                val tgtArr = obj.optJSONArray("targets")
                if (tgtArr != null) {
                    for (i in 0 until tgtArr.length()) {
                        val item = tgtArr.optJSONObject(i) ?: continue
                        val url = item.optString("url").trimEnd('/')
                        if (url.isNotEmpty()) {
                            targets.add(
                                MacTarget(
                                    id = item.optString("id", "mac_$i"),
                                    name = item.optString("name", "Mac"),
                                    url = url
                                )
                            )
                        }
                    }
                }
                wsSupportsSession.set(caps.contains("ws_session"))
                val udpPort = obj.optInt("udpPort", 0)
                val tailscaleIp = obj.optString("tailscaleIp", "").trim()
                    .takeIf { it.isNotEmpty() && it != "null" }
                val baseHost = try { URI(base).host } catch (_: Exception) { null }
                if (tailscaleIp != null && !baseHost.isNullOrBlank() && baseHost.endsWith(".ts.net")) {
                    TailnetSmartDns.registerHostHint(baseHost, tailscaleIp)
                }
                val udpTargetHost = tailscaleIp ?: baseHost
                if (caps.contains("udp_mouse_v1") && udpPort > 0 && !udpTargetHost.isNullOrBlank()) {
                    udpPointer.configureTarget(udpTargetHost, udpPort, token)
                } else {
                    udpPointer.clearTarget()
                }

                StatusOutcome.Success(
                    ServerStatus(
                        ok = obj.optBoolean("ok", true),
                        version = obj.optString("version", "1.0.0"),
                        capabilities = caps,
                        deviceId = obj.optString("deviceId", ""),
                        deviceName = obj.optString("deviceName", "Mac"),
                        recording = obj.optBoolean("recording", false),
                        audioDevice = obj.optString("audioDevice", ""),
                        accessibilityTrusted = obj.optBoolean("accessibilityTrusted", true),
                        udpPort = udpPort,
                        tailscaleIp = tailscaleIp,
                        targets = targets,
                        rttMs = rttMs
                    )
                )
            }
        } catch (e: Exception) {
            StatusOutcome.NetworkError(e.message ?: "网络不可达")
        }
    }

    suspend fun startSession(sessionId: String): ApiCallResult = withContext(Dispatchers.IO) {
        synchronized(httpFallbackLock) {
            httpFallbackBuffer.reset()
        }
        ensureWebSocket(sessionId)
        val ws = activeWs
        if (ws != null && wsReady.get()) {
            if (wsSupportsSession.get()) {
                val sent = ws.send(
                    JSONObject()
                        .put("type", "start")
                        .put("sessionId", sessionId)
                        .put("sampleRate", NativeAudioStreamer.SAMPLE_RATE)
                        .toString()
                )
                if (sent) {
                    return@withContext ApiCallResult(ok = true, statusCode = 200)
                }
            } else {
                ws.send(
                    JSONObject()
                        .put("type", "session")
                        .put("sessionId", sessionId)
                        .put("sampleRate", NativeAudioStreamer.SAMPLE_RATE)
                        .toString()
                )
            }
        }
        val req = Request.Builder()
            .url("$currentBaseUrl/key/start")
            .header("Authorization", "Bearer $currentToken")
            .header("X-Session-Id", sessionId)
            .header("X-Sample-Rate", NativeAudioStreamer.SAMPLE_RATE.toString())
            .post(ByteArray(0).toRequestBody(null))
            .build()

        executeControlRequest(req)
    }

    /**
     * Streams PCM frame over warm WebSocket; falls back to lossless coalesced buffer if WS is reconnecting.
     * Returns true if sent directly over WebSocket, false if queued for HTTP coalescing.
     */
    fun pushPcmFrame(pcmBytes: ByteArray): Boolean {
        val ws = activeWs
        if (ws != null && wsReady.get() && ws.queueSize() < 512 * 1024L) {
            if (ws.send(pcmBytes.toByteString())) {
                return true
            }
        }
        synchronized(httpFallbackLock) {
            if (httpFallbackBuffer.size() + pcmBytes.size > maxPendingHttpBytes) {
                val existing = httpFallbackBuffer.toByteArray()
                httpFallbackBuffer.reset()
                val keepFrom = (existing.size + pcmBytes.size - maxPendingHttpBytes)
                    .coerceIn(0, existing.size)
                // Keep 2-byte PCM sample alignment
                val alignedOffset = keepFrom + (keepFrom and 1)
                if (alignedOffset < existing.size) {
                    httpFallbackBuffer.write(existing, alignedOffset, existing.size - alignedOffset)
                }
            }
            httpFallbackBuffer.write(pcmBytes)
        }
        return false
    }

    suspend fun flushPendingHttpAudio(sessionId: String) = withContext(Dispatchers.IO) {
        httpFlushMutex.withLock {
            while (true) {
                val chunk: ByteArray = synchronized(httpFallbackLock) {
                    if (httpFallbackBuffer.size() == 0) ByteArray(0)
                    else {
                        val b = httpFallbackBuffer.toByteArray()
                        httpFallbackBuffer.reset()
                        b
                    }
                }
                if (chunk.isEmpty()) break
                val req = Request.Builder()
                    .url("$currentBaseUrl/audio")
                    .header("Authorization", "Bearer $currentToken")
                    .header("X-Session-Id", sessionId)
                    .header("X-Sample-Rate", NativeAudioStreamer.SAMPLE_RATE.toString())
                    .post(chunk.toRequestBody(pcmMedia))
                    .build()
                try {
                    http.newCall(req).execute().close()
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    suspend fun stopSession(sessionId: String): ApiCallResult = withContext(Dispatchers.IO) {
        val ws = activeWs
        if (ws != null) {
            val deadline = System.currentTimeMillis() + 1200L
            while (ws.queueSize() > 0L && System.currentTimeMillis() < deadline) {
                delay(30)
            }
        }
        flushPendingHttpAudio(sessionId)

        if (ws != null && wsReady.get() && wsSupportsSession.get()) {
            val sent = ws.send(
                JSONObject()
                    .put("type", "stop")
                    .put("sessionId", sessionId)
                    .toString()
            )
            if (sent) {
                return@withContext ApiCallResult(ok = true, statusCode = 200)
            }
        }

        val req = Request.Builder()
            .url("$currentBaseUrl/key/stop")
            .header("Authorization", "Bearer $currentToken")
            .header("X-Session-Id", sessionId)
            .post(ByteArray(0).toRequestBody(null))
            .build()

        executeControlRequest(req)
    }

    suspend fun cancelSession(sessionId: String?, onlyIfRecording: Boolean): ApiCallResult =
        withContext(Dispatchers.IO) {
            synchronized(httpFallbackLock) {
                httpFallbackBuffer.reset()
            }
            val ws = activeWs
            if (ws != null && wsReady.get() && wsSupportsSession.get()) {
                val sent = ws.send(
                    JSONObject()
                        .put("type", "cancel")
                        .put("onlyIfRecording", onlyIfRecording)
                        .toString()
                )
                if (sent) {
                    return@withContext ApiCallResult(ok = true, statusCode = 200)
                }
            }
            val suffix = if (onlyIfRecording) "?onlyIfRecording=1" else ""
            val req = Request.Builder()
                .url("$currentBaseUrl/key/cancel$suffix")
                .header("Authorization", "Bearer $currentToken")
                .header("X-Session-Id", sessionId ?: "")
                .post(ByteArray(0).toRequestBody(null))
                .build()

            executeControlRequest(req)
        }

    suspend fun sendHeartbeatHttp(sessionId: String) = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$currentBaseUrl/session/heartbeat")
            .header("Authorization", "Bearer $currentToken")
            .header("X-Session-Id", sessionId)
            .post(ByteArray(0).toRequestBody(null))
            .build()
        try {
            http.newCall(req).execute().close()
        } catch (_: Exception) {}
    }

    /**
     * Dispatches pointer deltas/buttons through UdpPointerChannel (~83Hz leading-edge coalescer +
     * verified 32B HMAC-UDP fast-path with automatic zero-downtime fallback to TCP_NODELAY WebSocket).
     */
    fun sendMouseMove(dx: Float, dy: Float) {
        udpPointer.enqueueMove(dx, dy)
    }

    fun sendMouseScroll(dx: Int, dy: Int) {
        udpPointer.enqueueScroll(dx, dy)
    }

    fun sendMouseButton(button: MouseButtonAction) {
        udpPointer.sendButton(button)
    }

    private fun sendWsMouseMoveRaw(dx: Float, dy: Float) {
        val ws = activeWs ?: return
        if (!wsReady.get() || ws.queueSize() > 16 * 1024L) return
        if (dx == 0f && dy == 0f) return
        ws.send("""{"t":"m","x":$dx,"y":$dy}""")
    }

    private fun sendWsMouseScrollRaw(dx: Int, dy: Int) {
        val ws = activeWs ?: return
        if (!wsReady.get() || ws.queueSize() > 16 * 1024L) return
        if (dx == 0 && dy == 0) return
        ws.send("""{"t":"s","x":$dx,"y":$dy}""")
    }

    private fun sendWsMouseButtonRaw(button: MouseButtonAction) {
        val ws = activeWs ?: return
        if (!wsReady.get()) return
        ws.send("""{"t":"c","b":"${button.wireCode}"}""")
    }

    fun clearFastPointerTarget() {
        udpPointer.clearTarget()
    }

    fun shutdown() {
        closeWebSocket()
        udpPointer.close()
    }

    /**
     * Dispatches an edit/control key action (backspace, delete_word, delete_line, clear_all, undo, enter, etc.).
     * Uses the warm TCP_NODELAY WebSocket when ready for instant repeat responsiveness; falls back to HTTP POST.
     */
    suspend fun sendKeyAction(action: KeyAction, count: Int = 1): ApiCallResult {
        if (action == KeyAction.ESCAPE) {
            return cancelSession(sessionId = null, onlyIfRecording = false)
        }
        val ws = activeWs
        if (ws != null && wsReady.get() && ws.queueSize() < 64 * 1024L) {
            val id = "k${keySeq.incrementAndGet()}-${UUID.randomUUID().toString().take(4)}"
            val payload = JSONObject()
                .put("type", "key")
                .put("id", id)
                .put("action", action.wireName)
                .put("count", count)
                .toString()
            if (ws.send(payload)) {
                return ApiCallResult(ok = true, statusCode = 200)
            }
        }
        return withContext(Dispatchers.IO) {
            val bodyJson = JSONObject()
                .put("action", action.wireName)
                .put("count", count)
                .toString()
            val req = Request.Builder()
                .url("$currentBaseUrl/key/action")
                .header("Authorization", "Bearer $currentToken")
                .post(bodyJson.toRequestBody(jsonMedia))
                .build()
            executeControlRequest(req)
        }
    }

    private fun executeControlRequest(req: Request): ApiCallResult {
        return try {
            http.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                val msg = try {
                    JSONObject(raw).optString("message").takeIf { it.isNotBlank() }
                } catch (_: Exception) {
                    null
                }
                ApiCallResult(ok = res.isSuccessful, statusCode = res.code, message = msg)
            }
        } catch (e: Exception) {
            ApiCallResult(ok = false, statusCode = 0, message = e.message ?: "网络请求失败")
        }
    }

    private fun toWsUrl(httpUrl: String): String {
        val wsBase = when {
            httpUrl.startsWith("https://") -> "wss://" + httpUrl.removePrefix("https://")
            httpUrl.startsWith("http://") -> "ws://" + httpUrl.removePrefix("http://")
            else -> "wss://$httpUrl"
        }
        return "$wsBase/ws/audio"
    }
}
