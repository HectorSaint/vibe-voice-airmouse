package com.vibecoding.voice

import com.vibecoding.voice.model.KeyAction
import com.vibecoding.voice.model.MouseButtonAction
import com.vibecoding.voice.model.ParsedPairingInput
import com.vibecoding.voice.net.StatusOutcome
import com.vibecoding.voice.net.TailnetSmartDns
import com.vibecoding.voice.net.VibeBridgeClient
import com.vibecoding.voice.util.PointerAcceleration
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class VibeBridgeClientTest {

    private val testToken = "a".repeat(64)

    @Test
    fun `ParsedPairingInput extracts token and origin from hash URL or raw token`() {
        val urlInput = "https://my-mac.example.ts.net:8444/#token=$testToken"
        val parsedFromUrl = ParsedPairingInput.parse(urlInput)
        assertNotNull(parsedFromUrl)
        assertEquals(testToken, parsedFromUrl?.token)
        assertEquals("https://my-mac.example.ts.net:8444", parsedFromUrl?.targetUrl)

        val parsedRaw = ParsedPairingInput.parse("  $testToken  ")
        assertNotNull(parsedRaw)
        assertEquals(testToken, parsedRaw?.token)
    }

    @Test
    fun `KeyAction resolves terminal mode shortcuts cleanly`() {
        assertEquals(KeyAction.DELETE_WORD, KeyAction.DELETE_WORD.resolveForTerminalMode(false))
        assertEquals(KeyAction.CTRL_W, KeyAction.DELETE_WORD.resolveForTerminalMode(true))
        assertEquals(KeyAction.CTRL_U, KeyAction.DELETE_LINE.resolveForTerminalMode(true))
        assertEquals(KeyAction.BACKSPACE, KeyAction.BACKSPACE.resolveForTerminalMode(true))
    }

    @Test
    fun `TailnetSmartDns identifies 100_64_slash_10 CGNAT and dynamic host hints`() {
        assertTrue(TailnetSmartDns.isTailscaleCgnat(InetAddress.getByName("100.100.1.2")))
        assertTrue(!TailnetSmartDns.isTailscaleCgnat(InetAddress.getByName("185.40.234.55")))
        TailnetSmartDns.registerHostHint("demo-mac.example.ts.net", "100.99.88.77")
        val resolved = TailnetSmartDns.lookup("demo-mac.example.ts.net")
        assertTrue(resolved.isNotEmpty())
        assertTrue(TailnetSmartDns.isTailscaleCgnat(resolved.first()))
    }

    @Test
    fun `PointerAcceleration scales slow micro-moves gently and fast flicks aggressively`() {
        val (slowX, _) = PointerAcceleration.accelerateTouchDelta(dxDp = 1f, dyDp = 0f, dtMs = 16L)
        val (fastX, _) = PointerAcceleration.accelerateTouchDelta(dxDp = 32f, dyDp = 0f, dtMs = 8L)
        // Fast flick per-dp gain must be substantially higher than slow micro-movement per-dp gain
        assertTrue(fastX / 32f > slowX * 2.2f)

        // Gyro tremor deadband filters tiny noise to 0, while deliberate wrist yaw moves cursor
        val (tremorX, tremorY) = PointerAcceleration.gyroToCursorDelta(0.01f, -0.01f, 0.01f)
        assertEquals(0f, tremorX, 1e-5f)
        assertEquals(0f, tremorY, 1e-5f)

        val (yawDx, _) = PointerAcceleration.gyroToCursorDelta(0f, -0.8f, 0.01f)
        assertTrue(abs(yawDx) > 4f)
    }

    @Test
    fun `VibeBridgeClient authenticates WS, streams PCM, and sends WS key and pointer frames`() = runBlocking {
        val server = MockWebServer()
        val receivedKeyFrame = AtomicReference<JSONObject>()
        val receivedMouseFrame = AtomicReference<JSONObject>()
        val receivedBinaryBytes = AtomicReference<Int>(0)
        val wsReadyLatch = CountDownLatch(1)
        val framesLatch = CountDownLatch(2)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"ok":true,"version":"1.4.0","capabilities":["ws_audio","ws_key","ws_mouse","ws_session","preroll_v1","delete_v1"],"deviceId":"pro","deviceName":"MacBook Pro","accessibilityTrusted":true,"targets":[]}"""
                )
        )

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val obj = JSONObject(text)
                    when {
                        obj.optString("type") == "auth" -> {
                            if (obj.optString("token") == testToken) {
                                webSocket.send("""{"type":"ready","sampleRate":16000}""")
                            }
                        }
                        obj.optString("type") == "key" -> {
                            receivedKeyFrame.set(obj)
                            framesLatch.countDown()
                        }
                        obj.optString("t") == "c" -> {
                            receivedMouseFrame.set(obj)
                            framesLatch.countDown()
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    receivedBinaryBytes.set(bytes.size)
                }

                override fun onOpen(webSocket: WebSocket, response: Response) {}

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            })
        )

        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = VibeBridgeClient(onWsStateChanged = { ready, _ ->
                if (ready) wsReadyLatch.countDown()
            })
            client.configure(baseUrl, testToken)

            val st = client.fetchStatus()
            assertTrue(st is StatusOutcome.Success)

            client.ensureWebSocket("s1")
            assertTrue("WebSocket should become ready", wsReadyLatch.await(3, TimeUnit.SECONDS))

            assertTrue(client.pushPcmFrame(ByteArray(2048)))
            assertTrue(client.sendKeyAction(KeyAction.BACKSPACE, count = 4).ok)
            client.sendMouseButton(MouseButtonAction.LEFT_CLICK)

            assertTrue("Server should receive WS key & mouse frames", framesLatch.await(3, TimeUnit.SECONDS))
            assertEquals("backspace", receivedKeyFrame.get()?.optString("action"))
            assertEquals("click", receivedMouseFrame.get()?.optString("b"))
            assertEquals(2048, receivedBinaryBytes.get())

            client.shutdown()
        } finally {
            server.shutdown()
        }
    }
}
